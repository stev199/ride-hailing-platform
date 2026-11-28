package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.lengthInCodePoints
import com.ridehailing.backend.ledger.LedgerLeg
import com.ridehailing.backend.ledger.LedgerStore

/**
 * P8-2 ratings/tips/reports service (spec "rating, tip" + A-16 lost-and-found):
 * post-completion rating BOTH directions (rider->driver, driver->rider), the
 * optional rider->driver tip posted IMMEDIATELY to the double-entry ledger, and
 * the ride report workflow feeding the admin support queue.
 *
 * - rateRide: ride COMPLETED only (409 rating_not_allowed), rater must be the
 *   ride's rider or the ASSIGNED driver (403 not_your_ride - task-mandated 403,
 *   unlike the cancel flows' unassigned-404 leak guard, because a rating is only
 *   ever possible on a completed ride where the assignment always existed),
 *   stars 1..5 (400 invalid_stars), comment trimmed <= 200 CODE POINTS (400
 *   comment_too_long, round-37 rule - surrogate pairs count once), ONE rating per
 *   rater per ride (409 already_rated, DB-unique backstopped). Tip: RIDER->DRIVER
 *   only (a driver rating with tip > 0 = 400 invalid_tip), tipMinor >= 0 and
 *   <= the wallet 1e18 money cap (400 invalid_tip). tipMinor > 0 posts ONE
 *   atomic ledger transaction: rider wallet DEBIT with allowNegative=true (same
 *   cash-line semantics as the P8-1 cancel fee - the tip NEVER fails for
 *   insufficient funds), driver wallet CREDIT, refType 'ride.tip', refId ride id,
 *   reason "tip for ride", commission-free (2 legs, no platform cut). CASH and
 *   WALLET rides both tip in the quote currency: for WALLET rides the hold was
 *   already captured at completion - the tip is a SEPARATE movement (the P8-1
 *   cancel-fee honesty pattern). Event ride.rated {rideId, raterId, rateeId,
 *   stars, tipMinor}.
 * - reportRide: participant-only (403 not_your_ride), any NON-TERMINAL or
 *   COMPLETED ride is reportable (409 report_not_allowed otherwise - honest
 *   semantics: COMPLETED is terminal but still reportable; only the other
 *   terminal outcomes CANCELLED_* and EXPIRED refuse), category in the LOST_ITEM|
 *   ISSUE|OTHER enum (400 invalid_category), description 1..500 code points
 *   (400 description_required / description_too_long). Event ride.reported.
 * - ratingSummary: count + avg over ALL ratings of the ratee; avg is rounded
 *   half-up to 2 decimals and NULL when the user has no ratings (documented,
 *   openapi RatingSummary.avg [number, null]).
 * - resolveReport (REPORTS_WRITE, audited): 1..500 code-point resolution (400
 *   resolution_required / resolution_too_long), single-winner guarded store
 *   resolve (409 already_resolved), sets resolved_by/at, event report.resolved.
 */
class RatingsService(
    private val rides: RideStore,
    private val ratings: RatingsStore,
    private val reports: ReportsStore,
    /** The double-entry ledger (required - P8-2 is post-ledger; tips are real money). */
    private val ledger: LedgerStore,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
    private val eventRecorder: EventRecorder? = null,
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    sealed class RateResult {
        data class Rated(val rating: Rating) : RateResult()
        data class Error(val status: Int, val code: String) : RateResult()
    }

    sealed class ReportResult {
        data class Reported(val report: Report) : ReportResult()
        data class Error(val status: Int, val code: String) : ReportResult()
    }

    sealed class ResolveResult {
        data class Resolved(val report: Report) : ResolveResult()
        data class Error(val status: Int, val code: String) : ResolveResult()
    }

    /** Summary row for GET /v1/users/{id}/rating (avg null when no ratings exist). */
    data class Summary(val avg: Double?, val count: Int)

    /** RIDER when [userId] books the ride, DRIVER when assigned to it, null otherwise (403 not_your_ride). */
    private fun participantRoleOf(ride: Ride, userId: String): String? = when {
        ride.riderId == userId -> Role.RIDER.name
        ride.driverId != null && ride.driverId == userId -> Role.DRIVER.name
        else -> null
    }

    fun rateRide(rater: User, rideId: String, stars: Int, comment: String?, tipMinor: Long = 0): RateResult {
        val ride = rides.byId(rideId) ?: return RateResult.Error(404, "ride_not_found")
        val raterRole = participantRoleOf(ride, rater.id) ?: return RateResult.Error(403, "not_your_ride")
        if (ride.status != RideStatus.COMPLETED) return RateResult.Error(409, "rating_not_allowed")
        if (stars !in 1..5) return RateResult.Error(400, "invalid_stars")
        // Trim + fold-blank (create() note pattern); the bound counts CODE POINTS (round-37).
        val trimmedComment = comment?.trim()?.ifEmpty { null }
        if (trimmedComment != null && trimmedComment.lengthInCodePoints() > MAX_COMMENT_CHARS) {
            return RateResult.Error(400, "comment_too_long")
        }
        if (ratings.byRideAndRater(rideId, rater.id) != null) return RateResult.Error(409, "already_rated")
        // Tip rules: >= 0, <= the wallet money cap, RIDER->DRIVER only (a driver tip is 400).
        if (tipMinor < 0 || tipMinor > com.ridehailing.backend.wallet.MONEY_AMOUNT_CAP ||
            (raterRole == Role.DRIVER.name && tipMinor > 0)
        ) {
            return RateResult.Error(400, "invalid_tip")
        }
        // The ratee is the COUNTERPARTY (rider rates driver, driver rates rider). A
        // COMPLETED ride always carries an assigned driver (the state machine
        // guarantees it) - the null arm is unreachable-but-honest defense.
        val rateeId = if (raterRole == Role.RIDER.name) {
            ride.driverId ?: return RateResult.Error(409, "rating_not_allowed")
        } else {
            ride.riderId
        }
        val now = clock()
        val rating = ratings.insert(
            Rating(
                id = com.ridehailing.backend.auth.Ids.newId(),
                rideId = rideId,
                raterId = rater.id,
                raterRole = raterRole,
                rateeId = rateeId,
                stars = stars,
                comment = trimmedComment,
                tipMinor = tipMinor,
                createdAtEpochSec = now.epochSecond,
            ),
        )
        if (tipMinor > 0) {
            // IMMEDIATE commission-free transfer: rider DEBIT (allowNegative=true -
            // the tip never refuses for balance, matching the cancel-fee cash line)
            // -> driver CREDIT, one atomic transaction in the ride's quote currency.
            val riderWallet = ledger.ensureWallet(rater.id, currency = ride.quoteCurrency, allowNegative = true)
            val driverWallet = ledger.ensureWallet(rateeId, currency = ride.quoteCurrency)
            ledger.postTransaction(
                legs = listOf(
                    LedgerLeg(riderWallet.id, tipMinor, com.ridehailing.backend.ledger.Direction.DEBIT),
                    LedgerLeg(driverWallet.id, tipMinor, com.ridehailing.backend.ledger.Direction.CREDIT),
                ),
                refType = "ride.tip",
                refId = rideId,
                reason = "tip for ride",
            )
        }
        eventRecorder?.append(
            "ride.rated",
            mapOf(
                "rideId" to rideId,
                "raterId" to rater.id,
                "rateeId" to rateeId,
                "stars" to stars.toString(),
                "tipMinor" to tipMinor.toString(),
            ),
        )
        return RateResult.Rated(rating)
    }

    fun reportRide(reporter: User, rideId: String, category: String, description: String): ReportResult {
        val ride = rides.byId(rideId) ?: return ReportResult.Error(404, "ride_not_found")
        if (participantRoleOf(ride, reporter.id) == null) return ReportResult.Error(403, "not_your_ride")
        // Honest rule: any NON-TERMINAL ride OR a COMPLETED one (COMPLETED is terminal
        // but reports stay useful post-trip - lost items surface after the ride).
        val reportable = ride.status == RideStatus.COMPLETED || !ride.status.terminal
        if (!reportable) return ReportResult.Error(409, "report_not_allowed")
        if (category !in Report.CATEGORIES) return ReportResult.Error(400, "invalid_category")
        val trimmed = description.trim()
        if (trimmed.isEmpty()) return ReportResult.Error(400, "description_required")
        if (trimmed.lengthInCodePoints() > MAX_DESCRIPTION_CHARS) {
            return ReportResult.Error(400, "description_too_long")
        }
        val report = reports.insert(
            Report(
                id = com.ridehailing.backend.auth.Ids.newId(),
                rideId = rideId,
                reporterId = reporter.id,
                category = category,
                description = trimmed,
                status = Report.STATUS_OPEN,
                resolution = null,
                createdAtEpochSec = clock().epochSecond,
                resolvedBy = null,
                resolvedAtEpochSec = null,
            ),
        )
        eventRecorder?.append(
            "ride.reported",
            mapOf(
                "rideId" to rideId,
                "reporterId" to reporter.id,
                "reportId" to report.id,
                "category" to category,
            ),
        )
        return ReportResult.Reported(report)
    }

    /**
     * GET /v1/users/{id}/rating aggregate: avg rounded HALF-UP to 2 decimals over
     * every rating of [rateeId], null when no ratings exist (documented in the
     * RatingSummary component). Integer math avoids double drift: hundredths =
     * floor(sum*100/count + 1/2) = (2*sum*100 + count) / (2*count).
     */
    fun ratingSummary(rateeId: String): Summary {
        val agg = ratings.aggregateForRatee(rateeId)
        if (agg.count == 0L) return Summary(avg = null, count = 0)
        val hundredths = (2 * agg.sumStars * 100 + agg.count) / (2 * agg.count)
        return Summary(avg = hundredths / 100.0, count = agg.count.toInt())
    }

    /** The rater's own rating for one ride (the ride GET myRating field; null = not rated). */
    fun myRatingFor(rideId: String, raterId: String): Rating? = ratings.byRideAndRater(rideId, raterId)

    // ---------- P8-2 admin support queue (REPORTS_READ / REPORTS_WRITE) ----------

    fun listReports(status: String?, limit: Int, offset: Int): List<Report> =
        reports.list(status, limit.coerceIn(1, 500), offset.coerceAtLeast(0))

    fun reportById(id: String): Report? = reports.byId(id)

    /**
     * Admin resolve: sets status RESOLVED + resolved_by/at and appends the audited
     * report.resolved event. 404 unknown, 409 already_resolved (single-winner guard),
     * 400 resolution_required / resolution_too_long (1..500 code points).
     */
    fun resolveReport(adminId: String, reportId: String, resolution: String): ResolveResult {
        val report = reports.byId(reportId) ?: return ResolveResult.Error(404, "report_not_found")
        if (report.status != Report.STATUS_OPEN) return ResolveResult.Error(409, "already_resolved")
        val trimmed = resolution.trim()
        if (trimmed.isEmpty()) return ResolveResult.Error(400, "resolution_required")
        if (trimmed.lengthInCodePoints() > MAX_RESOLUTION_CHARS) {
            return ResolveResult.Error(400, "resolution_too_long")
        }
        val now = clock()
        val resolved = reports.resolve(reportId, adminId, trimmed, now.epochSecond)
            ?: return ResolveResult.Error(409, "already_resolved")
        eventRecorder?.append(
            "report.resolved",
            mapOf(
                "reportId" to reportId,
                "rideId" to report.rideId,
                "category" to report.category,
                "resolvedBy" to adminId,
            ),
        )
        return ResolveResult.Resolved(resolved)
    }

    companion object {
        /** Openapi RatingRequest.comment maxLength (code points, round-37). */
        const val MAX_COMMENT_CHARS = 200

        /** Openapi ReportRequest.description maxLength (code points, round-37). */
        const val MAX_DESCRIPTION_CHARS = 500

        /** Openapi AdminResolveReport.resolution maxLength (code points, round-37). */
        const val MAX_RESOLUTION_CHARS = 500
    }
}
