package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.config.SignedConfigBundle
import com.ridehailing.backend.fares.FareMath
import com.ridehailing.backend.fares.OsrmRouteSource
import com.ridehailing.backend.lengthInCodePoints
import com.ridehailing.backend.ledger.LedgerLeg
import com.ridehailing.backend.ledger.LedgerStore
import java.time.Instant

/**
 * P4-2 ride service: booking (server-SIGNED final quote per spec §pricing),
 * rider-owned reads with lazy quote-expiry transition, cancellation with the
 * configured cancel fee posted to the double-entry ledger (P8-1: free window,
 * reason catalogs, post-accept + driver cancels).
 *
 * Active v1 surface (Phase 4 = rider booking happy path):
 * - create: RIDER role only (drivers drive, admins administer; 403 booking_role_required).
 *   CASH and WALLET (P7-2: WALLET requires an upfront_locked quote; unknown methods 400
 *   payment_method_unavailable).
 * - get/list: rider-owned rows; a REQUESTED ride past its quote validity transitions
 *   to EXPIRED on read (deterministic, clock-injected; event ride.expired).
 * - cancel (P8-1): REQUESTED rides are fee-free INSIDE the configured
 *   freeCancelWindowSec (measured from booking time) and charged the ride type's
 *   cancelFee outside it; ACCEPTED/ARRIVED rides (driver en route) always pay the
 *   fee (no free window after accept) with the pending WALLET hold released first;
 *   IN_PROGRESS/terminal are 409 cancel_not_allowed (IN_PROGRESS only the platform
 *   may abort, adminCancel). Reason validation follows the P8-1 decision: catalog
 *   membership enforced ONLY when the published catalog is non-empty (empty =
 *   free-text accepted, 200-char cap either way).
 * - driverCancel (P8-1): assigned driver aborts an ACCEPTED/ARRIVED ride fee-free -
 *   the rider is NEVER charged (hold released); a reason is REQUIRED when the
 *   driver catalog is non-empty.
 */
class RideService(
    private val store: RideStore,
    private val fares: () -> com.ridehailing.backend.fares.FareConfig,
    private val bundle: SignedConfigBundle,
    private val ledger: LedgerStore?,
    /** P7-2 ride money: wallet provider (null in graphs without the wallet work). */
    private val walletProvider: (() -> com.ridehailing.backend.wallet.WalletService)? = null,
    /** P7-2 commission source: the live wallet config section (provider-lambda pattern). */
    private val walletConfigProvider: (() -> com.ridehailing.backend.config.WalletConfig?)? = null,
    /** P7-6 promo source: the live promo config section (provider-lambda pattern). */
    private val promoConfigProvider: (() -> com.ridehailing.backend.config.PromoConfig?)? = null,
    /** P8-1 cancellation source: the live cancellation config section (provider-lambda pattern). */
    private val cancellationConfigProvider: (() -> com.ridehailing.backend.config.CancellationConfig?)? = null,
    /** P8-4 concurrent trips: the live rider-limits config section (provider-lambda pattern). */
    private val riderLimitsConfigProvider: (() -> com.ridehailing.backend.config.RiderLimitsConfig?)? = null,
    private val osrm: OsrmRouteSource? = null,
    private val clock: () -> Instant = Instant::now,
    private val eventRecorder: EventRecorder? = null,
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    data class CreateRequest(
        val pickupLat: Double,
        val pickupLon: Double,
        val dropoffLat: Double,
        val dropoffLon: Double,
        val city: String,
        val rideType: String,
        val paymentMethod: String,
        val note: String? = null,
        val pickupName: String? = null,
        val dropoffName: String? = null,
        /** P7-6: optional promo code (server validates; the charge is discounted). */
        val promoCode: String? = null,
    )

    sealed class CreateResult {
        data class Created(val ride: Ride) : CreateResult()
        data class Invalid(val field: String, val code: String) : CreateResult()
        /** Unknown referenced resource (P7-6: unknown promo code -> 404, RFC 9110 semantics). */
        data class NotFound(val code: String) : CreateResult()
        data class Conflict(val code: String) : CreateResult()
        data class Forbidden(val code: String) : CreateResult()
    }

    sealed class CancelResult {
        data class Cancelled(val ride: Ride) : CancelResult()
        data class Error(val status: Int, val code: String) : CancelResult()
    }

    /**
     * P8-1 shared cancel-reason validation (rider + driver flows): trim, 200-char
     * cap (400 cancel_reason_too_long), and catalog membership ONLY when the
     * catalog is non-empty (400 cancel_reason_not_allowed). Blank reasons fold to
     * absent (the create() note-trim pattern) - membership then simply does not
     * apply. Returns the trimmed reason or the first refusing Error.
     */
    private fun validatedReason(
        reason: String?,
        catalog: List<String>,
        required: Boolean,
    ): kotlin.Pair<String?, CancelResult.Error?> {
        val trimmed = reason?.trim()?.ifEmpty { null }
        if (trimmed != null && trimmed.lengthInCodePoints() > com.ridehailing.backend.config.CancellationConfig.MAX_REQUEST_REASON_CHARS) {
            return null to CancelResult.Error(400, "cancel_reason_too_long")
        }
        if (catalog.isNotEmpty()) {
            if (trimmed == null) {
                if (required) return null to CancelResult.Error(400, "cancel_reason_required")
            } else if (trimmed !in catalog) {
                return null to CancelResult.Error(400, "cancel_reason_not_allowed")
            }
        }
        return trimmed to null
    }

    /** The live cancellation section with the safe free-text default (provider may be absent in minimal graphs). */
    private fun cancellationCfg(): com.ridehailing.backend.config.CancellationConfig =
        cancellationConfigProvider?.invoke() ?: com.ridehailing.backend.config.CancellationConfig()

    /** P8-4: the live rider-limits section with the safe default (provider may be absent in minimal graphs). */
    private fun riderLimits(): com.ridehailing.backend.config.RiderLimitsConfig =
        riderLimitsConfigProvider?.invoke() ?: com.ridehailing.backend.config.RiderLimitsConfig()

    fun create(rider: User, req: CreateRequest): CreateResult {
        if (rider.role != Role.RIDER) return CreateResult.Forbidden("booking_role_required")
        val coords = listOf(req.pickupLat, req.pickupLon, req.dropoffLat, req.dropoffLon)
        if (coords.any { !it.isFinite() || kotlin.math.abs(it) > 180.0 }) {
            return CreateResult.Invalid("coordinates", "invalid_coordinates")
        }
        val cfg = fares()
        val cityFares = cfg.cities[req.city] ?: return CreateResult.Invalid("city", "unknown_city")
        val typeFares = cityFares.rideTypes[req.rideType] ?: return CreateResult.Invalid("rideType", "unknown_ride_type")
        // P7-2: WALLET joins CASH - holds require a KNOWN amount, so WALLET is
        // upfront_locked-only (metered rides stay CASH until the meter settlement
        // lands, honest scope note). Units: the quote's minor amount is charged
        // against the POINTS wallet (v1 points-cent equivalence, spec §wallet).
        if (req.paymentMethod != "CASH" && req.paymentMethod != "WALLET") {
            return CreateResult.Invalid("paymentMethod", "payment_method_unavailable")
        }
        // Round-37: ALL documented length bounds count code points (IbYD7y).
        if (req.note != null && req.note.lengthInCodePoints() > 500) return CreateResult.Invalid("note", "note_too_long")
        // pickupName/dropoffName are documented maxLength 200 (RideCreate) - the
        // store-anything pre-P8 behavior accepted schema-invalid long names.
        if (req.pickupName != null && req.pickupName.lengthInCodePoints() > 200) return CreateResult.Invalid("pickupName", "pickup_name_too_long")
        if (req.dropoffName != null && req.dropoffName.lengthInCodePoints() > 200) return CreateResult.Invalid("dropoffName", "dropoff_name_too_long")

        // P8-4: concurrent-trip limit (admin-configurable riderLimits section) enforced
        // at booking. Active = non-terminal per the code-pinned state machine; 409
        // mirrors promo_limit_reached (a state conflict, not malformed input).
        // HONEST v1: benign check-then-insert race - two parallel bookings can
        // transiently both pass countActiveForRider (no DB unique constraint backs
        // the limit); accepted for v1, revisit only if it bites.
        if (store.countActiveForRider(rider.id) >= riderLimits().maxConcurrentTrips) {
            return CreateResult.Conflict("concurrent_limit_reached")
        }

        val now = clock()
        // Route input: OSRM when reachable (null/throw -> degrade to the calibrated
        // straight-line fallback - the rider must never see a 5xx because a geo
        // service is down; identical contract to the P4-1 estimate endpoint).
        val route: FareMath.RouteInput = try {
            val r = osrm?.route(req.pickupLat, req.pickupLon, req.dropoffLat, req.dropoffLon)
            if (r != null) FareMath.RouteInput(r.distanceMeters, r.durationSeconds)
            else null
        } catch (_: Exception) {
            null
        } ?: FareMath.straightLineRoute(
            req.pickupLat, req.pickupLon, req.dropoffLat, req.dropoffLon,
            cfg.straightLine.detourFactor, cfg.straightLine.assumedAvgSpeedKmh,
        )
        val quote = RideQuote.forRide(
            bundle = bundle,
            riderId = rider.id,
            city = req.city,
            rideType = req.rideType,
            currency = cityFares.currency,
            params = typeFares.toParams(),
            route = route,
            pickupLat = req.pickupLat,
            pickupLon = req.pickupLon,
            dropoffLat = req.dropoffLat,
            dropoffLon = req.dropoffLon,
            policy = cfg.quote,
            now = now,
        )
        if (req.paymentMethod == "WALLET" && quote.mode != "upfront_locked") {
            return CreateResult.Invalid("paymentMethod", "wallet_requires_upfront_quote")
        }
        // P7-6: promo application (server-authoritative; the signed quote keeps covering
        // the FULL fare - the promo is a platform-side reduction recorded on the ride
        // and audited). Unknown/inactive/out-of-window/currency-mismatch -> 400 with a
        // verbatim code; an exhausted per-user limit -> 409 promo_limit_reached.
        var promoCodeApplied: String? = null
        var discountMinor = 0L
        val promoRequested = req.promoCode?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        if (promoRequested != null) {
            // Openapi pattern is enforced here (D49 alignment: documented = validated).
            if (!Regex("^[A-Z0-9]{3,24}$").matches(promoRequested)) {
                return CreateResult.NotFound("promo_not_found")
            }
            val promo = promoConfigProvider?.invoke()?.byCode(promoRequested)
                ?: return CreateResult.NotFound("promo_not_found")
            if (!promo.active) return CreateResult.Invalid("promoCode", "promo_not_valid")
            if (now.epochSecond < promo.validFromEpochSec || now.epochSecond > promo.validUntilEpochSec) {
                return CreateResult.Invalid("promoCode", "promo_not_valid")
            }
            if (promo.kind == com.ridehailing.backend.config.PromoCodeConfig.KIND_AMOUNT &&
                promo.currency != null && promo.currency != quote.currency
            ) {
                return CreateResult.Invalid("promoCode", "promo_not_valid")
            }
            if (store.countPromoUses(promo.code, rider.id) >= promo.perUserLimit) {
                return CreateResult.Conflict("promo_limit_reached")
            }
            discountMinor = promo.discountFor(quote.amountMinor)
            promoCodeApplied = promo.code
        }
        val ride = Ride(
            id = com.ridehailing.backend.auth.Ids.newId(),
            riderId = rider.id,
            city = req.city,
            rideType = req.rideType,
            status = RideStatus.REQUESTED,
            paymentMethod = req.paymentMethod,
            note = req.note?.trim()?.ifEmpty { null },
            pickupLat = req.pickupLat,
            pickupLon = req.pickupLon,
            dropoffLat = req.dropoffLat,
            dropoffLon = req.dropoffLon,
            pickupName = req.pickupName?.trim()?.ifEmpty { null },
            dropoffName = req.dropoffName?.trim()?.ifEmpty { null },
            quoteJson = quote.payloadCanonicalJson,
            quoteSignature = quote.signatureHex,
            quoteAmountMinor = quote.amountMinor,
            quoteCurrency = quote.currency,
            quoteMode = quote.mode,
            quoteMeteredCapMinor = quote.meteredCapMinor,
            quoteIssuedAtEpochSec = quote.issuedAtEpochSec,
            quoteValidUntilEpochSec = quote.validUntilEpochSec,
            cancelFeeMinor = 0,
            createdAtEpochSec = now.epochSecond,
            updatedAtEpochSec = now.epochSecond,
            promoCode = promoCodeApplied,
            discountMinor = discountMinor,
        )
        store.insert(ride)
        eventRecorder?.append(
            "ride.requested",
            mapOf(
                "rideId" to ride.id,
                "riderId" to rider.id,
                "city" to ride.city,
                "rideType" to ride.rideType,
                "amountMinor" to ride.quoteAmountMinor.toString(),
                "quoteMode" to ride.quoteMode,
                "promoCode" to ride.promoCode,
                "discountMinor" to ride.discountMinor.toString(),
            ),
        )
        return CreateResult.Created(ride)
    }

    /** Rider-owned read; lazily expires a REQUESTED ride past its quote validity. */
    fun getForRider(riderId: String, rideId: String): Ride? {
        val ride = store.byId(rideId) ?: return null
        if (ride.riderId != riderId) return null
        if (ride.status == RideStatus.REQUESTED && clock().epochSecond > ride.quoteValidUntilEpochSec) {
            val now = clock().epochSecond
            ride.status.requireTransitionTo(RideStatus.EXPIRED)
            val expired = store.updateStatus(rideId, RideStatus.EXPIRED, now) ?: return ride
            eventRecorder?.append(
                "ride.expired",
                mapOf("rideId" to rideId, "riderId" to riderId, "validUntilEpochSec" to ride.quoteValidUntilEpochSec.toString()),
            )
            return expired
        }
        return ride
    }

    fun listForRider(riderId: String, limit: Int, offset: Int): List<Ride> =
        store.forRider(riderId, limit.coerceIn(1, 100), offset.coerceAtLeast(0))

    /** P5: rides assigned to a driver, newest first (driver trip history). */
    fun forDriver(driverId: String, limit: Int, offset: Int): List<Ride> =
        store.forDriver(driverId, limit.coerceIn(1, 100), offset.coerceAtLeast(0))

    /**
     * P8-1 rider cancel. REQUESTED rides honor the configured free window
     * (freeCancelWindowSec from createdAtEpochSec - inside = fee-free, outside =
     * the ride type's cancelFee); ACCEPTED/ARRIVED rides (driver en route) ALWAYS
     * pay the configured fee - no free window exists after the driver committed -
     * and a pending WALLET hold is RELEASED first (adminCancel's outcome pattern;
     * P7-2 honest semantics: the hold covered the CHARGE, the fee is separate and
     * rides the ledger afterwards). IN_PROGRESS/terminal -> 409 cancel_not_allowed
     * (only the platform may abort an in-progress trip, adminCancel). The reason is
     * validated against the rider catalog when that catalog is non-empty; the
     * ride.cancelled event gains reason (when present), freeWindowApplied and the
     * walletRelease outcome, keeping by: rider.
     */
    fun cancel(riderId: String, rideId: String, reason: String? = null): CancelResult {
        val ride = store.byId(rideId) ?: return CancelResult.Error(404, "ride_not_found")
        if (ride.riderId != riderId) return CancelResult.Error(404, "ride_not_found")
        val postAccept = ride.status == RideStatus.ACCEPTED || ride.status == RideStatus.ARRIVED
        if (ride.status != RideStatus.REQUESTED && !postAccept) return CancelResult.Error(409, "cancel_not_allowed")
        val cfg = cancellationCfg()
        val (reasonTrim, reasonErr) = validatedReason(reason, cfg.riderReasons, required = false)
        if (reasonErr != null) return reasonErr
        val now = clock()
        ride.status.requireTransitionTo(RideStatus.CANCELLED_BY_RIDER)

        // Cancel fee from the CURRENT config for the booked ride type (the fee the
        // rider agreed to at booking; an admin price change mid-ride applies forward).
        val fee = fares().cities[ride.city]?.rideTypes?.get(ride.rideType)?.cancelFee ?: 0.0
        val configuredFeeMinor = if (fee > 0.0) Math.round(fee * 100.0) else 0L
        val insideFreeWindow = !postAccept &&
            now.epochSecond - ride.createdAtEpochSec <= cfg.freeCancelWindowSec
        val feeMinor = if (insideFreeWindow) 0L else configuredFeeMinor

        // P8-1 post-accept: the driver is committed, so FIRST release the pending
        // WALLET hold (the charge returns to the rider) and record the outcome; the
        // fee then posts separately (P7-2: the hold was chargeAmountMinor = quote
        // minus promo discount - release and fee are two independent movements).
        var releaseOutcome = "not_applicable"
        if (postAccept && ride.paymentMethod == "WALLET" && ride.chargeAmountMinor > 0) {
            val wallet = walletProvider?.invoke()
            val released = wallet?.release(ride.riderId, ride.chargeAmountMinor, "ride", ride.id)
            releaseOutcome = when (released) {
                is com.ridehailing.backend.wallet.WalletService.HoldResult.Held -> "released"
                is com.ridehailing.backend.wallet.WalletService.HoldResult.Invalid ->
                    "release_failed:${released.code}"
                null -> "wallet_absent"
            }
        }
        if (feeMinor > 0 && ledger != null) {
            // DEBIT the rider's cash wallet (CASH may go negative per the P1-5 schema),
            // CREDIT the platform cash account. Double-entry: legs sum to zero.
            val riderWallet = ledger.ensureWallet(riderId, currency = ride.quoteCurrency, allowNegative = true)
            val platformWallet = ledger.ensureWallet(PLATFORM_ACCOUNT, currency = ride.quoteCurrency, allowNegative = false)
            ledger.postTransaction(
                legs = listOf(
                    LedgerLeg(riderWallet.id, feeMinor, com.ridehailing.backend.ledger.Direction.DEBIT),
                    LedgerLeg(platformWallet.id, feeMinor, com.ridehailing.backend.ledger.Direction.CREDIT),
                ),
                refType = "ride.cancelled",
                refId = ride.id,
                reason = if (postAccept) {
                    "cancellation fee for $ride.city/$ride.rideType (rider cancel after accept)"
                } else {
                    "cancellation fee for $ride.city/$ride.rideType (rider cancel before accept, outside free window)"
                },
            )
        }
        val cancelled = store.updateStatus(rideId, RideStatus.CANCELLED_BY_RIDER, now.epochSecond, feeMinor)!!
        val payload = mutableMapOf(
            "rideId" to rideId,
            "riderId" to riderId,
            "cancelFeeMinor" to feeMinor.toString(),
            "by" to "rider",
            "freeWindowApplied" to insideFreeWindow.toString(),
            "walletRelease" to releaseOutcome,
        )
        reasonTrim?.let { payload["reason"] = it }
        eventRecorder?.append("ride.cancelled", payload)
        return CancelResult.Cancelled(cancelled)
    }

    /**
     * P8-1 driver cancel: the assigned driver aborts an ACCEPTED/ARRIVED ride (409
     * cancel_not_allowed otherwise). Fee-free for the rider - a driver cancellation
     * NEVER charges the rider: the pending WALLET hold is released (adminCancel's
     * outcome pattern) and no fee transaction posts. Role/ownership guards mirror
     * driverAction: 403 driver_role_required, unassigned -> 404 (no existence leak),
     * another driver's ride -> 403 not_your_ride. A reason is REQUIRED against the
     * driver catalog when that catalog is non-empty (400 cancel_reason_required /
     * cancel_reason_not_allowed); the event carries by: driver + reason +
     * walletRelease.
     */
    fun driverCancel(driver: User, rideId: String, reason: String?): CancelResult {
        if (driver.role != Role.DRIVER) return CancelResult.Error(403, "driver_role_required")
        val ride = store.byId(rideId) ?: return CancelResult.Error(404, "ride_not_found")
        if (ride.driverId != driver.id) {
            // Unassigned rides stay invisible (404); another driver's ride is 403.
            return if (ride.driverId == null) {
                CancelResult.Error(404, "ride_not_found")
            } else {
                CancelResult.Error(403, "not_your_ride")
            }
        }
        if (ride.status != RideStatus.ACCEPTED && ride.status != RideStatus.ARRIVED) {
            return CancelResult.Error(409, "cancel_not_allowed")
        }
        val cfg = cancellationCfg()
        val (reasonTrim, reasonErr) = validatedReason(reason, cfg.driverReasons, required = true)
        if (reasonErr != null) return reasonErr
        val now = clock()
        ride.status.requireTransitionTo(RideStatus.CANCELLED_BY_DRIVER)
        var releaseOutcome = "not_applicable"
        if (ride.paymentMethod == "WALLET" && ride.chargeAmountMinor > 0) {
            val wallet = walletProvider?.invoke()
            val released = wallet?.release(ride.riderId, ride.chargeAmountMinor, "ride", ride.id)
            releaseOutcome = when (released) {
                is com.ridehailing.backend.wallet.WalletService.HoldResult.Held -> "released"
                is com.ridehailing.backend.wallet.WalletService.HoldResult.Invalid ->
                    "release_failed:${released.code}"
                null -> "wallet_absent"
            }
        }
        val cancelled = store.updateStatus(rideId, RideStatus.CANCELLED_BY_DRIVER, now.epochSecond, 0L)!!
        val payload = mutableMapOf(
            "rideId" to rideId,
            "riderId" to ride.riderId,
            "driverId" to driver.id,
            "cancelFeeMinor" to "0",
            "by" to "driver",
            "walletRelease" to releaseOutcome,
        )
        reasonTrim?.let { payload["reason"] = it }
        eventRecorder?.append("ride.cancelled", payload)
        return CancelResult.Cancelled(cancelled)
    }

    /**
     * P7-5a: platform cancel (TRIPS_WRITE) - ANY non-terminal ride can be aborted by
     * the operator (incl. an in-progress trip), fee-free (the platform is not a
     * counterparty to its own cancellation). A pending WALLET hold is RELEASED
     * best-effort so the rider's money returns; a release that cannot happen
     * (hold already gone) is recorded in the event chain, never silently dropped.
     */
    fun adminCancel(actorId: String, rideId: String): CancelResult {
        val ride = store.byId(rideId) ?: return CancelResult.Error(404, "ride_not_found")
        if (ride.status.terminal) return CancelResult.Error(409, "cancel_not_allowed")
        val now = clock()
        ride.status.requireTransitionTo(RideStatus.CANCELLED_BY_ADMIN)
        var releaseOutcome = "not_applicable"
        if (ride.paymentMethod == "WALLET" && ride.chargeAmountMinor > 0) {
            val wallet = walletProvider?.invoke()
            val released = wallet?.release(ride.riderId, ride.chargeAmountMinor, "ride", ride.id)
            releaseOutcome = when (released) {
                is com.ridehailing.backend.wallet.WalletService.HoldResult.Held -> "released"
                is com.ridehailing.backend.wallet.WalletService.HoldResult.Invalid ->
                    "release_failed:${released.code}"
                null -> "wallet_absent"
            }
        }
        val cancelled = store.updateStatus(rideId, RideStatus.CANCELLED_BY_ADMIN, now.epochSecond, 0L)!!
        eventRecorder?.append(
            "ride.cancelled",
            mapOf(
                "rideId" to rideId,
                "riderId" to ride.riderId,
                "cancelFeeMinor" to "0",
                "by" to "admin",
                "actorId" to actorId,
                "walletRelease" to releaseOutcome,
            ),
        )
        return CancelResult.Cancelled(cancelled)
    }

    // ---------- P5: driver duty + dispatch (spec delivery plan 5) ----------

    /**
     * Duty registry (online + last known position). HONEST SCOPE: per-process
     * (restart clears it; drivers re-toggle) - persistence lands with the Phase 7
     * store work; every transition is audited to the event chain either way.
     */
    data class DutyState(
        val online: Boolean,
        val lat: Double,
        val lon: Double,
        val updatedAtEpochSec: Long,
    )

    private val duty = java.util.concurrent.ConcurrentHashMap<String, DutyState>()

    sealed class DutyResult {
        data class Set(val state: DutyState) : DutyResult()
        data class Error(val status: Int, val code: String) : DutyResult()
    }

    fun setDuty(driver: User, online: Boolean, lat: Double, lon: Double): DutyResult {
        if (driver.role != Role.DRIVER) return DutyResult.Error(403, "driver_role_required")
        if (!lat.isFinite() || !lon.isFinite() || kotlin.math.abs(lat) > 90.0 || kotlin.math.abs(lon) > 180.0) {
            return DutyResult.Error(400, "invalid_coordinates")
        }
        val state = DutyState(online, lat, lon, clock().epochSecond)
        if (online) duty[driver.id] = state else duty.remove(driver.id)
        eventRecorder?.append(
            "driver.duty",
            mapOf(
                "driverId" to driver.id,
                "online" to online.toString(),
                "lat" to lat.toString(),
                "lon" to lon.toString(),
            ),
        )
        return DutyResult.Set(state)
    }

    fun dutyOf(driverId: String): DutyState? = duty[driverId]

    /**
     * P6-4 admin live map: a consistent copy of the duty registry (driverId ->
     * DutyState). Only ONLINE drivers are present by construction (the registry
     * removes on duty-off); the copy isolates callers from concurrent mutation.
     */
    fun dutySnapshot(): Map<String, DutyState> = java.util.Collections.unmodifiableMap(java.util.HashMap(duty))

    /** Dispatch candidate row: the ride + straight-line distance to the driver. */
    data class AvailableRide(val ride: Ride, val distanceMeters: Double)

    sealed class AvailableResult {
        data class Ok(val rides: List<AvailableRide>) : AvailableResult()
        data class Error(val status: Int, val code: String) : AvailableResult()
    }

    /** Nearby REQUESTED rides, closest first; duty must be ON (409 duty_offline). */
    fun availableRides(driver: User, limit: Int = 20): AvailableResult {
        if (driver.role != Role.DRIVER) return AvailableResult.Error(403, "driver_role_required")
        val d = duty[driver.id] ?: return AvailableResult.Error(409, "duty_offline")
        val rides = store.available(limit.coerceIn(1, 50))
        val sorted = rides
            .map { AvailableRide(it, FareMath.haversineMeters(d.lat, d.lon, it.pickupLat, it.pickupLon)) }
            .sortedBy { it.distanceMeters }
        return AvailableResult.Ok(sorted)
    }

    sealed class DriverActionResult {
        data class Ok(val ride: Ride) : DriverActionResult()
        data class Error(val status: Int, val code: String) : DriverActionResult()
    }

    /**
     * ACCEPT: ATOMIC single-winner claim (REQUESTED -> ACCEPTED + driver). A ride past
     * its quote validity is lazily EXPIRED first, so a stale board entry can never be
     * claimed (409 ride_expired). Two racing drivers: exactly one wins (spec edge).
     */
    fun accept(driver: User, rideId: String): DriverActionResult {
        if (driver.role != Role.DRIVER) return DriverActionResult.Error(403, "driver_role_required")
        val ride = store.byId(rideId) ?: return DriverActionResult.Error(404, "ride_not_found")
        val now = clock()
        if (ride.status == RideStatus.REQUESTED && now.epochSecond > ride.quoteValidUntilEpochSec) {
            ride.status.requireTransitionTo(RideStatus.EXPIRED)
            store.updateStatus(rideId, RideStatus.EXPIRED, now.epochSecond)
            eventRecorder?.append("ride.expired", mapOf("rideId" to rideId, "by" to "accept_raced_expiry"))
            return DriverActionResult.Error(409, "ride_expired")
        }
        // P7-2: WALLET rides hold the upfront-locked fare server-side AT ACCEPT
        // (spec "wallet holds happen server-side at confirmation"). The hold is
        // attempted BEFORE the single-winner claim: a rider without funds never
        // burns the race window (409 keeps the ride on the board for funded drivers).
        // P7-6: the hold covers the CHARGE (quote minus promo discount); a 100%-off
        // promo makes the charge zero - nothing to hold, the accept proceeds freely.
        if (ride.paymentMethod == "WALLET" && ride.chargeAmountMinor > 0) {
            val wallet = walletProvider?.invoke()
            val held = wallet?.hold(ride.riderId, ride.chargeAmountMinor, "ride", ride.id)
            if (wallet == null || held !is com.ridehailing.backend.wallet.WalletService.HoldResult.Held) {
                return DriverActionResult.Error(409, "wallet_hold_failed")
            }
        }
        // P8-5c: the claim stamps a crypto-random 6-digit pickup PIN (one write with
        // the single-winner claim). The rider shows it at pickup; the DRIVER must
        // present it back at start - the trip cannot begin without the passenger.
        val claimed = store.claimForDriver(rideId, driver.id, now.epochSecond, pickupPin = newPickupPin())
            ?: return DriverActionResult.Error(409, "already_accepted")
        eventRecorder?.append(
            "ride.accepted",
            mapOf("rideId" to rideId, "driverId" to driver.id, "riderId" to ride.riderId),
        )
        return DriverActionResult.Ok(claimed)
    }

    /**
     * Driver-owned trip actions (arrive/start/complete): ONLY the assigned driver,
     * ONLY legal machine transitions (in-code enforcement, P4-2 map). Completion is
     * event-audited; the CASH settlement posts in Phase 7 (wallet holds + fees).
     * P8-5c: START carries the pickup-PIN gate - a ride with a [Ride.pickupPin]
     * refuses to start unless the presented pin matches (400 pin_required when the
     * body carries none, 403 pin_invalid on a wrong one); the match stamps
     * pin_verified_at. Rides WITHOUT a pin (pre-V13 rows) start as before.
     */
    fun driverAction(driver: User, rideId: String, target: RideStatus, pin: String? = null): DriverActionResult {
        if (driver.role != Role.DRIVER) return DriverActionResult.Error(403, "driver_role_required")
        val ride = store.byId(rideId) ?: return DriverActionResult.Error(404, "ride_not_found")
        if (ride.driverId != driver.id) {
            // Unassigned rides stay invisible (404); another driver's ride is 403.
            return if (ride.driverId == null) {
                DriverActionResult.Error(404, "ride_not_found")
            } else {
                DriverActionResult.Error(403, "not_your_ride")
            }
        }
        val now = clock()
        try {
            ride.status.requireTransitionTo(target)
        } catch (_: IllegalArgumentException) {
            // requireTransitionTo throws require() -> IllegalArgumentException (409).
            return DriverActionResult.Error(409, "illegal_transition")
        }
        // P8-5c pickup-PIN gate BEFORE the transition write (pin stays unverified on
        // a failed start - the retry re-presents it).
        if (target == RideStatus.IN_PROGRESS && ride.pickupPin != null) {
            if (pin.isNullOrBlank()) return DriverActionResult.Error(400, "pin_required")
            if (pin.trim() != ride.pickupPin) return DriverActionResult.Error(403, "pin_invalid")
            store.markPinVerified(rideId, now.epochSecond)
            eventRecorder?.append(
                "ride.pin_verified",
                mapOf("rideId" to rideId, "driverId" to driver.id),
            )
        }
        val updated = store.updateStatus(rideId, target, now.epochSecond)
            ?: return DriverActionResult.Error(404, "ride_not_found")
        // P7-2: WALLET completion captures the held fare - driver credited minus the
        // configured commission, platform fee wallet credited, ONE atomic transaction.
        // The hold was taken at accept; a hold that is somehow too small surfaces as
        // a money event (the trip itself still completes - the fare debt is tracked
        // by the ledger, never by blocking a finished ride). P7-6: the capture amount
        // is the CHARGE (quote minus promo discount); a zero charge (100%-off promo)
        // skips the ledger movement and records the promo application honestly.
        if (target == RideStatus.COMPLETED && ride.paymentMethod == "WALLET") {
            walletProvider?.invoke()?.let { wallet ->
                val cfgNow = walletConfigProvider?.invoke()
                val commissionBps = cfgNow?.commissionBps ?: 0
                if (ride.chargeAmountMinor > 0) {
                    when (val c = wallet.captureWithCommission(ride.riderId, driver.id, ride.chargeAmountMinor, commissionBps, "ride.completed", ride.id)) {
                        is com.ridehailing.backend.wallet.WalletService.HoldResult.Held ->
                            eventRecorder?.append(
                                "money.captured",
                                mapOf(
                                    "rideId" to rideId,
                                    "amountMinor" to ride.chargeAmountMinor.toString(),
                                    "quoteAmountMinor" to ride.quoteAmountMinor.toString(),
                                    "discountMinor" to ride.discountMinor.toString(),
                                    "commissionBps" to commissionBps.toString(),
                                ),
                            )
                        is com.ridehailing.backend.wallet.WalletService.HoldResult.Invalid ->
                            eventRecorder?.append(
                                "money.capture_failed",
                                mapOf("rideId" to rideId, "code" to c.code, "amountMinor" to ride.chargeAmountMinor.toString()),
                            )
                    }
                } else {
                    eventRecorder?.append(
                        "money.captured",
                        mapOf(
                            "rideId" to rideId,
                            "amountMinor" to "0",
                            "quoteAmountMinor" to ride.quoteAmountMinor.toString(),
                            "discountMinor" to ride.discountMinor.toString(),
                            "commissionBps" to commissionBps.toString(),
                        ),
                    )
                }
            }
        }
        eventRecorder?.append(
            "ride.${target.name.lowercase()}",
            mapOf("rideId" to rideId, "driverId" to driver.id, "riderId" to ride.riderId),
        )
        return DriverActionResult.Ok(updated)
    }

    /**
     * P8-5c: crypto-random 6-digit pickup PIN (SecureRandom; leading zeros kept -
     * the pin is a presentation code, not a number). Generated per ACCEPT, never
     * written to the event chain (the rider's ride GET is its only surface).
     */
    private fun newPickupPin(): String {
        val rng = java.security.SecureRandom()
        return (1..6).map { rng.nextInt(10) }.joinToString("")
    }

    /**
     * P8-5c server-side route-deviation check (spec "route-deviation alerts"):
     * the assigned driver posts a position mid-trip; the server measures the
     * PERPENDICULAR distance from the pickup->dropoff corridor (great-circle
     * haversine point-to-line via the local planar approximation - exact enough
     * for a km-scale threshold, documented) and, beyond [DEVIATION_KM], appends
     * the ride.route_deviation event (the admin trip timeline shows the trail;
     * the rider-facing surface lands with the location work - honest scope).
     *
     * Stateless by design: every deviating post is audited (a trail, not a toggle)
     * and the answer is truthful per post; no server state to seed or lose.
     */
    fun checkDeviation(driver: User, rideId: String, lat: Double, lon: Double): DeviationResult {
        if (driver.role != Role.DRIVER) return DeviationResult.Error(403, "driver_role_required")
        val ride = store.byId(rideId) ?: return DeviationResult.Error(404, "ride_not_found")
        if (ride.driverId != driver.id) {
            return if (ride.driverId == null) {
                DeviationResult.Error(404, "ride_not_found")
            } else {
                DeviationResult.Error(403, "not_your_ride")
            }
        }
        if (ride.status != RideStatus.IN_PROGRESS) {
            return DeviationResult.Error(409, "deviation_not_allowed")
        }
        val distanceKm = corridorDistanceKm(ride, lat, lon)
        val deviating = distanceKm > DEVIATION_KM
        if (deviating) {
            eventRecorder?.append(
                "ride.route_deviation",
                mapOf(
                    "rideId" to rideId,
                    "driverId" to driver.id,
                    "distanceKm" to "%.2f".format(distanceKm),
                ),
            )
        }
        return DeviationResult.Checked(deviating = deviating, distanceKm = "%.2f".format(distanceKm).toDouble(), thresholdKm = DEVIATION_KM)
    }

    /**
     * Perpendicular distance (km) from the pickup->dropoff corridor line to
     * (lat, lon): planar approximation around the pickup point (equirectangular -
     * lon scaled by cos(pickupLat)); exact enough for a 2 km threshold at city
     * scale, which is all this v1 alert needs.
     */
    private fun corridorDistanceKm(ride: Ride, lat: Double, lon: Double): Double {
        // Corridor endpoints in km relative to the pickup (x = lon * cos(lat), y = lat).
        val latRad = Math.toRadians(ride.pickupLat)
        val ax = 0.0
        val ay = 0.0
        val bx = Math.toRadians(ride.dropoffLon - ride.pickupLon) * kotlin.math.cos(latRad) * EARTH_KM
        val by = Math.toRadians(ride.dropoffLat - ride.pickupLat) * EARTH_KM
        val px = Math.toRadians(lon - ride.pickupLon) * kotlin.math.cos(latRad) * EARTH_KM
        val py = Math.toRadians(lat - ride.pickupLat) * EARTH_KM
        val abx = bx - ax
        val aby = by - ay
        val abLenSq = abx * abx + aby * aby
        // Degenerate corridor (pickup == dropoff): the distance is the point's norm.
        val t = if (abLenSq == 0.0) 0.0 else (((px - ax) * abx + (py - ay) * aby) / abLenSq).coerceIn(0.0, 1.0)
        val cx = ax + t * abx
        val cy = ay + t * aby
        val dx = px - cx
        val dy = py - cy
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    sealed class DeviationResult {
        data class Checked(val deviating: Boolean, val distanceKm: Double, val thresholdKm: Double) : DeviationResult()
        data class Error(val status: Int, val code: String) : DeviationResult()
    }

    companion object {
        /** Platform cash account in the ledger (fees converge here; payout flow Phase 7). */
        const val PLATFORM_ACCOUNT = "platform"

        /** P8-5c: corridor half-width beyond which a mid-trip position is a deviation (km). */
        const val DEVIATION_KM = 2.0

        /** Mean Earth radius (km) for the local planar approximation. */
        private const val EARTH_KM = 6371.0088
    }
}
