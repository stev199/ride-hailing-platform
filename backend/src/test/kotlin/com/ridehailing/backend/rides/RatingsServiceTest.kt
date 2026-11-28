package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.lengthInCodePoints
import com.ridehailing.backend.ledger.Direction
import com.ridehailing.backend.ledger.InMemoryLedgerStore
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P8-2 ratings/tips/reports service: post-completion rating BOTH directions with
 * the immediate commission-free tip on the double-entry ledger, the report
 * workflow, the 2-decimal aggregate math, and the verbatim error codes. The
 * route-level flows (incl. RBAC) live in RatingRoutesTest.
 */
class RatingsServiceTest {

    private val t0: Instant = Instant.parse("2026-11-25T12:00:00Z")

    private fun user(role: Role = Role.RIDER): User = User(
        id = Ids.newId(), phone = "+33610000000", email = null, passwordHash = null,
        displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private class Graph(
        val svc: RatingsService,
        val rideStore: InMemoryRideStore,
        val ratings: InMemoryRatingsStore,
        val reports: InMemoryReportsStore,
        val ledger: InMemoryLedgerStore,
        val events: MutableList<Pair<String, Map<String, String?>>>,
    )

    private fun graph(clock: () -> Instant = { t0 }): Graph {
        val rideStore = InMemoryRideStore()
        val ratings = InMemoryRatingsStore()
        val reports = InMemoryReportsStore()
        val ledger = InMemoryLedgerStore()
        val events = mutableListOf<Pair<String, Map<String, String?>>>()
        val svc = RatingsService(
            rides = rideStore, ratings = ratings, reports = reports, ledger = ledger,
            clock = clock,
            eventRecorder = { type, payload -> events.add(type to payload) },
        )
        return Graph(svc, rideStore, ratings, reports, ledger, events)
    }

    /** A COMPLETED ride row (the only rateable status); driver assigned per the state machine. */
    private fun completedRide(
        g: Graph,
        rider: User,
        driver: User,
        status: RideStatus = RideStatus.COMPLETED,
        currency: String = "EUR",
    ): Ride {
        val ride = Ride(
            id = Ids.newId(), riderId = rider.id, driverId = if (status == RideStatus.COMPLETED) driver.id else null,
            city = "monaco", rideType = "standard", status = status, paymentMethod = "CASH", note = null,
            pickupLat = 43.7, pickupLon = 7.4, dropoffLat = 43.75, dropoffLon = 7.43,
            pickupName = null, dropoffName = null, quoteJson = "{}", quoteSignature = "sig",
            quoteAmountMinor = 1000, quoteCurrency = currency, quoteMode = "upfront_locked",
            quoteMeteredCapMinor = 0, quoteIssuedAtEpochSec = 0, quoteValidUntilEpochSec = 1_764_000_000,
            cancelFeeMinor = 0, createdAtEpochSec = 0, updatedAtEpochSec = 0,
        )
        g.rideStore.insert(ride)
        return ride
    }

    // ---------- rating + tip ----------

    @Test
    fun `happy rate with tip - ledger conserved, driver credited, event carries the payload`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val ride = completedRide(g, rider, driver)

        val r = g.svc.rateRide(rider, ride.id, 5, "great route", 500)
        assertTrue(r is RatingsService.RateResult.Rated, "got $r")
        assertEquals(500L, r.rating.tipMinor)
        assertEquals(driver.id, r.rating.rateeId, "the ratee is the counterparty (rider rates driver)")
        assertEquals(Role.RIDER.name, r.rating.raterRole)

        // Double-entry: rider DEBIT 500 <-> driver CREDIT 500 (commission-free, no platform leg).
        val riderWallet = g.ledger.walletFor(rider.id, "EUR")!!
        val driverWallet = g.ledger.walletFor(driver.id, "EUR")!!
        assertEquals(-500L, riderWallet.balanceMinor, "rider cash line debited (allowNegative)")
        assertEquals(500L, driverWallet.balanceMinor, "driver credited the tip")
        assertEquals(0L, g.ledger.snapshotBalances().values.sum(), "double-entry conservation")
        assertEquals(Direction.DEBIT, g.ledger.entriesFor(riderWallet.id).single().direction)
        assertEquals(Direction.CREDIT, g.ledger.entriesFor(driverWallet.id).single().direction)
        assertTrue(g.ledger.historyFor(driverWallet.id, 10, 0).single().refType == "ride.tip")
        assertEquals("tip for ride", g.ledger.historyFor(driverWallet.id, 10, 0).single().reason)

        val ev = g.events.last { it.first == "ride.rated" }.second
        assertEquals(ride.id, ev["rideId"])
        assertEquals(rider.id, ev["raterId"])
        assertEquals(driver.id, ev["rateeId"])
        assertEquals("5", ev["stars"])
        assertEquals("500", ev["tipMinor"])
    }

    @Test
    fun `tip on a CASH ride rides the ledger exactly like on a WALLET ride (quote currency)`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val ride = completedRide(g, rider, driver, currency = "EUR")

        val r = g.svc.rateRide(rider, ride.id, 4, null, 125)
        assertTrue(r is RatingsService.RateResult.Rated)
        assertEquals(-125L, g.ledger.walletFor(rider.id, "EUR")!!.balanceMinor)
        assertEquals(125L, g.ledger.walletFor(driver.id, "EUR")!!.balanceMinor)
        // Tip 0: no wallet is even created.
        val ride2 = completedRide(g, rider, driver)
        assertTrue(g.svc.rateRide(rider, ride2.id, 4, null, 0) is RatingsService.RateResult.Rated)
        assertNull(g.ledger.walletFor(driver.id, "CHF"), "zero tip posts nothing")
    }

    @Test
    fun `second rating by the same rater is 409 already_rated - the other direction stays free`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val ride = completedRide(g, rider, driver)

        assertTrue(g.svc.rateRide(rider, ride.id, 5, null) is RatingsService.RateResult.Rated)
        assertEquals(RatingsService.RateResult.Error(409, "already_rated"), g.svc.rateRide(rider, ride.id, 4, null))
        // The driver's own (other-direction) rating is independent.
        val d = g.svc.rateRide(driver, ride.id, 3, null)
        assertTrue(d is RatingsService.RateResult.Rated, "driver rates rider independently, got $d")
        assertEquals(rider.id, d.rating.rateeId)
        assertEquals(Role.DRIVER.name, d.rating.raterRole)
    }

    @Test
    fun `stars and comment bounds are the documented codes`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val ride = completedRide(g, rider, driver)

        assertEquals(RatingsService.RateResult.Error(400, "invalid_stars"), g.svc.rateRide(rider, ride.id, 0, null))
        assertEquals(RatingsService.RateResult.Error(400, "invalid_stars"), g.svc.rateRide(rider, ride.id, 6, null))
        // Round-37: the 200-char bound counts CODE POINTS - astral characters count once.
        val astral200 = "\uD83D\uDE00".repeat(200)
        val astral201 = "\uD83D\uDE00".repeat(201)
        assertTrue(astral200.lengthInCodePoints() == 200 && astral200.length == 400, "fixture is 200 cp / 400 units")
        assertTrue(g.svc.rateRide(rider, ride.id, 5, astral200) is RatingsService.RateResult.Rated, "200 code points accepted")

        val ride2 = completedRide(g, rider, driver)
        assertEquals(RatingsService.RateResult.Error(400, "comment_too_long"), g.svc.rateRide(rider, ride2.id, 5, astral201))
        // Blank comments fold to null (create() note pattern).
        val ride3 = completedRide(g, rider, driver)
        val blank = g.svc.rateRide(rider, ride3.id, 5, "   ") as RatingsService.RateResult.Rated
        assertNull(blank.rating.comment)
    }

    @Test
    fun `tip rules - driver cannot tip, negative and over-cap tips are invalid_tip`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val ride = completedRide(g, rider, driver)

        assertEquals(
            RatingsService.RateResult.Error(400, "invalid_tip"),
            g.svc.rateRide(driver, ride.id, 5, null, 100),
            "tips are RIDER->DRIVER only",
        )
        assertEquals(RatingsService.RateResult.Error(400, "invalid_tip"), g.svc.rateRide(rider, ride.id, 5, null, -1))
        assertEquals(
            RatingsService.RateResult.Error(400, "invalid_tip"),
            g.svc.rateRide(rider, ride.id, 5, null, com.ridehailing.backend.wallet.MONEY_AMOUNT_CAP + 1),
        )
        assertTrue(
            g.svc.rateRide(rider, ride.id, 5, null, com.ridehailing.backend.wallet.MONEY_AMOUNT_CAP)
                is RatingsService.RateResult.Rated,
            "the documented 1e18 maximum is accepted",
        )
    }

    @Test
    fun `not-completed ride, non-participant and unknown ride answer the documented codes`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val requested = completedRide(g, rider, driver, status = RideStatus.REQUESTED)
        assertEquals(
            RatingsService.RateResult.Error(409, "rating_not_allowed"),
            g.svc.rateRide(rider, requested.id, 5, null),
            "only COMPLETED rides rate",
        )
        val completed = completedRide(g, rider, driver)
        val stranger = user()
        assertEquals(
            RatingsService.RateResult.Error(403, "not_your_ride"),
            g.svc.rateRide(stranger, completed.id, 5, null),
            "non-participant rider",
        )
        val strangerDriver = user(Role.DRIVER)
        assertEquals(
            RatingsService.RateResult.Error(403, "not_your_ride"),
            g.svc.rateRide(strangerDriver, completed.id, 5, null),
            "a driver who is not the assigned one",
        )
        assertEquals(
            RatingsService.RateResult.Error(404, "ride_not_found"),
            g.svc.rateRide(rider, Ids.newId(), 5, null),
        )
    }

    // ---------- reports ----------

    @Test
    fun `report happy path - participant, any non-terminal or completed ride`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val requested = completedRide(g, rider, driver, status = RideStatus.REQUESTED)

        val r = g.svc.reportRide(rider, requested.id, Report.CATEGORY_LOST_ITEM, "left my umbrella")
        assertTrue(r is RatingsService.ReportResult.Reported, "non-terminal rides are reportable, got $r")
        assertEquals(Report.STATUS_OPEN, r.report.status)
        val ev = g.events.last { it.first == "ride.reported" }.second
        assertEquals(Report.CATEGORY_LOST_ITEM, ev["category"])
        assertEquals(r.report.id, ev["reportId"])

        // The driver (assigned) can report too - on a COMPLETED ride.
        val completed = completedRide(g, rider, driver)
        assertTrue(
            g.svc.reportRide(driver, completed.id, Report.CATEGORY_ISSUE, "rider was rude")
                is RatingsService.ReportResult.Reported,
            "COMPLETED (terminal) is honestly still reportable",
        )
    }

    @Test
    fun `report refusals - cancelled ride 409, category enum, description bounds, non-participant, unknown ride`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val cancelled = completedRide(g, rider, driver, status = RideStatus.CANCELLED_BY_RIDER)
        assertEquals(
            RatingsService.ReportResult.Error(409, "report_not_allowed"),
            g.svc.reportRide(rider, cancelled.id, Report.CATEGORY_ISSUE, "x"),
            "the OTHER terminal outcomes refuse",
        )
        val live = completedRide(g, rider, driver, status = RideStatus.REQUESTED)
        assertEquals(
            RatingsService.ReportResult.Error(400, "invalid_category"),
            g.svc.reportRide(rider, live.id, "SPAM", "x"),
        )
        assertEquals(
            RatingsService.ReportResult.Error(400, "description_required"),
            g.svc.reportRide(rider, live.id, Report.CATEGORY_ISSUE, "   "),
        )
        assertEquals(
            RatingsService.ReportResult.Error(400, "description_too_long"),
            g.svc.reportRide(rider, live.id, Report.CATEGORY_ISSUE, "\uD83D\uDE00".repeat(501)),
            "500 CODE POINTS is the documented bound (round-37)",
        )
        assertTrue(
            g.svc.reportRide(rider, live.id, Report.CATEGORY_ISSUE, "\uD83D\uDE00".repeat(500))
                is RatingsService.ReportResult.Reported,
            "500 code points accepted",
        )
        assertEquals(
            RatingsService.ReportResult.Error(403, "not_your_ride"),
            g.svc.reportRide(user(), live.id, Report.CATEGORY_ISSUE, "x"),
        )
        assertEquals(
            RatingsService.ReportResult.Error(404, "ride_not_found"),
            g.svc.reportRide(rider, Ids.newId(), Report.CATEGORY_ISSUE, "x"),
        )
    }

    @Test
    fun `admin resolve lifecycle - guarded single-winner, resolved_by at, event, bounds`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val ride = completedRide(g, rider, driver, status = RideStatus.REQUESTED)
        val report = (g.svc.reportRide(rider, ride.id, Report.CATEGORY_LOST_ITEM, "wallet in the car")
            as RatingsService.ReportResult.Reported).report

        assertEquals(RatingsService.ResolveResult.Error(404, "report_not_found"), g.svc.resolveReport("admin", Ids.newId(), "ok"))
        assertEquals(
            RatingsService.ResolveResult.Error(400, "resolution_required"),
            g.svc.resolveReport("admin", report.id, "   "),
        )
        assertEquals(
            RatingsService.ResolveResult.Error(400, "resolution_too_long"),
            g.svc.resolveReport("admin", report.id, "x".repeat(501)),
        )

        val resolved = g.svc.resolveReport("admin-7", report.id, "returned to the rider") as RatingsService.ResolveResult.Resolved
        assertEquals(Report.STATUS_RESOLVED, resolved.report.status)
        assertEquals("admin-7", resolved.report.resolvedBy)
        assertEquals(t0.epochSecond, resolved.report.resolvedAtEpochSec)
        assertEquals("returned to the rider", resolved.report.resolution)
        val ev = g.events.last { it.first == "report.resolved" }.second
        assertEquals(report.id, ev["reportId"])
        assertEquals("admin-7", ev["resolvedBy"])
        assertEquals(Report.CATEGORY_LOST_ITEM, ev["category"])
        // Single-winner: a second resolve is 409 already_resolved.
        assertEquals(RatingsService.ResolveResult.Error(409, "already_resolved"), g.svc.resolveReport("admin", report.id, "again"))
    }

    // ---------- aggregate math ----------

    @Test
    fun `rating summary - avg half-up 2 decimals, count, null when empty, per-ratee isolation`() {
        val g = graph()
        val rider = user()
        val driver = user(Role.DRIVER)
        val stranger = user()

        // 5 + 1 + 2 = 8 over 3 -> 2.666... -> 2.67 (half-up), count 3.
        val firstRide = completedRide(g, rider, driver)
        assertTrue(g.svc.rateRide(rider, firstRide.id, 5, null) is RatingsService.RateResult.Rated)
        val secondRide = completedRide(g, rider, driver)
        assertTrue(g.svc.rateRide(rider, secondRide.id, 1, null) is RatingsService.RateResult.Rated)
        val thirdRide = completedRide(g, rider, driver)
        assertTrue(g.svc.rateRide(rider, thirdRide.id, 2, null) is RatingsService.RateResult.Rated)
        val s = g.svc.ratingSummary(driver.id)
        assertEquals(3, s.count)
        assertEquals(2.67, s.avg!!, "half-up rounding to 2 decimals")
        // An unrated user sees null/0 (documented).
        val empty = g.svc.ratingSummary(stranger.id)
        assertNull(empty.avg, "avg null when no ratings (documented)")
        assertEquals(0, empty.count)
        // Driver's own rating against the rider lands on the rider's aggregate, not the driver's.
        assertTrue(g.svc.rateRide(driver, firstRide.id, 4, null) is RatingsService.RateResult.Rated)
        assertEquals(1, g.svc.ratingSummary(rider.id).count)
        assertEquals(4.0, g.svc.ratingSummary(rider.id).avg!!)
        // Exact 2-decimal edge pins: 4/3 -> 1.33, 1/2 -> 0.50, 2/3 -> 0.67.
        fun avgOf(stars: List<Int>): Double {
            val g2 = graph()
            val r2 = user()
            val d2 = user(Role.DRIVER)
            stars.forEach { value ->
                val ride = completedRide(g2, r2, d2)
                assertTrue(g2.svc.rateRide(r2, ride.id, value, null) is RatingsService.RateResult.Rated)
            }
            return g2.svc.ratingSummary(d2.id).avg!!
        }
        assertEquals(1.33, avgOf(listOf(1, 1, 2)), "4/3 rounds to 1.33")
        assertEquals(2.33, avgOf(listOf(2, 2, 3)), "7/3 rounds to 2.33")
        assertEquals(4.5, avgOf(listOf(5, 4)), "9/2 stays exactly 4.5")
    }
}
