package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.InMemoryUserStore
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.config.SchedulingConfig
import com.ridehailing.backend.config.SignedConfigBundle
import com.ridehailing.backend.ledger.InMemoryLedgerStore
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P8-3 scheduled-ride service: booking-intent CRUD with the scheduling-window
 * validation, the fee-free owner cancel, and the dispatch poller core (dispatchDue):
 * reminder hook (event chain, single-shot), ride materialization through
 * RideService.create (signed quote at DISPATCH time), failure attempts with the
 * DISPATCH_FAILED cap. Deterministic via the injected clock.
 */
class ScheduledRideServiceTest {

    private val t0: Instant = Instant.parse("2026-11-25T12:00:00Z")

    private fun user(role: Role = Role.RIDER, seq: Int = 0): User = User(
        id = Ids.newId(), phone = "+33610%06d".format(seq), email = null, passwordHash = null,
        displayName = "Test ${role.name}", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private fun rider(seq: Int = 0) = user(Role.RIDER, seq)

    private val intent = ScheduledRideService.CreateRequest(
        pickupLat = 43.7384, pickupLon = 7.4246,
        dropoffLat = 43.7543, dropoffLon = 7.4312,
        city = "monaco", rideType = "standard", paymentMethod = "CASH",
        scheduledForEpochSec = t0.epochSecond + 3600, // +1h: inside the default window
        note = "gate code 1234",
    )

    /** Fresh graph: rides + scheduled store + user store + the default scheduling config. */
    private class Graph(val config: SchedulingConfig = SchedulingConfig(), val now: Instant = Instant.parse("2026-11-25T12:00:00Z")) {
        val rideStore = InMemoryRideStore()
        val rides = RideService(
            store = rideStore,
            fares = { com.ridehailing.backend.config.defaultFares() },
            bundle = SignedConfigBundle.inMemoryDevKeys(),
            ledger = InMemoryLedgerStore(),
            osrm = null,
            eventRecorder = { type, _ -> events.add(type) },
        )
        val users = InMemoryUserStore()
        val scheduledStore = InMemoryScheduledRideStore()
        val events = mutableListOf<String>()
        val scheduled = ScheduledRideService(
            store = scheduledStore,
            rideService = rides,
            users = users,
            fares = { com.ridehailing.backend.config.defaultFares() },
            schedulingConfigProvider = { config },
            clock = { now },
            eventRecorder = { type, _ -> events.add(type) },
        )
    }

    @Test
    fun `rider schedules a ride - SCHEDULED intent, no quote, no ride, event chain entry`() {
        val g = Graph()
        val rider = rider(1)
        g.users.insert(rider)
        val r = g.scheduled.create(rider, intent)
        assertTrue(r is ScheduledRideService.CreateResult.Created, "got $r")
        val sr = r.scheduled
        assertEquals(ScheduledRideStatus.SCHEDULED, sr.status)
        assertEquals(null, sr.rideId, "no real ride exists at creation")
        assertEquals(0, g.rideStore.forRider(rider.id, 10, 0).size, "dispatch pool untouched - a scheduled ride is invisible to drivers")
        assertTrue(g.events.contains("scheduled.ride.created"), "audit event appended")
    }

    @Test
    fun `window validation - too soon and past the horizon both 400 with verbatim codes`() {
        val g = Graph()
        val rider = rider(2)
        g.users.insert(rider)
        val tooSoon = g.scheduled.create(rider, intent.copy(scheduledForEpochSec = t0.epochSecond + 1799))
        assertTrue(tooSoon is ScheduledRideService.CreateResult.Invalid && tooSoon.code == "scheduled_too_soon", "got $tooSoon")
        val tooFar = g.scheduled.create(rider, intent.copy(scheduledForEpochSec = t0.epochSecond + 7 * 86400 + 1))
        assertTrue(tooFar is ScheduledRideService.CreateResult.Invalid && tooFar.code == "scheduled_too_far", "got $tooFar")
        // Exactly at both edges: accepted (inclusive window).
        val atLead = g.scheduled.create(rider, intent.copy(scheduledForEpochSec = t0.epochSecond + 1800))
        assertTrue(atLead is ScheduledRideService.CreateResult.Created, "min-lead edge accepted, got $atLead")
        val atHorizon = g.scheduled.create(rider, intent.copy(scheduledForEpochSec = t0.epochSecond + 7 * 86400))
        assertTrue(atHorizon is ScheduledRideService.CreateResult.Created, "max-horizon edge accepted, got $atHorizon")
    }

    @Test
    fun `field validation mirrors the booking endpoint - role, coords, city, rideType, payment, caps`() {
        val g = Graph()
        val driver = user(Role.DRIVER, 3)
        g.users.insert(driver)
        val roleR = g.scheduled.create(driver, intent)
        assertTrue(roleR is ScheduledRideService.CreateResult.Forbidden && roleR.code == "booking_role_required", "got $roleR")
        val rider = rider(4)
        g.users.insert(rider)
        val coords = g.scheduled.create(rider, intent.copy(pickupLat = 999.0))
        assertTrue(coords is ScheduledRideService.CreateResult.Invalid && coords.code == "invalid_coordinates", "got $coords")
        val city = g.scheduled.create(rider, intent.copy(city = "paris"))
        assertTrue(city is ScheduledRideService.CreateResult.Invalid && city.code == "unknown_city", "got $city")
        val type = g.scheduled.create(rider, intent.copy(rideType = "van"))
        assertTrue(type is ScheduledRideService.CreateResult.Invalid && type.code == "unknown_ride_type", "got $type")
        val pay = g.scheduled.create(rider, intent.copy(paymentMethod = "BITCOIN"))
        assertTrue(pay is ScheduledRideService.CreateResult.Invalid && pay.code == "payment_method_unavailable", "got $pay")
        val note = g.scheduled.create(rider, intent.copy(note = "x".repeat(501)))
        assertTrue(note is ScheduledRideService.CreateResult.Invalid && note.code == "note_too_long", "got $note")
        val name = g.scheduled.create(rider, intent.copy(pickupName = "x".repeat(201)))
        assertTrue(name is ScheduledRideService.CreateResult.Invalid && name.code == "pickup_name_too_long", "got $name")
    }

    @Test
    fun `reschedule - owner+SCHEDULED only, window re-checked, event appended`() {
        val g = Graph()
        val rider = rider(5)
        val other = rider(6)
        g.users.insert(rider)
        g.users.insert(other)
        val sr = (g.scheduled.create(rider, intent) as ScheduledRideService.CreateResult.Created).scheduled
        val newTime = t0.epochSecond + 7200

        val notOwner = g.scheduled.reschedule(other.id, sr.id, newTime)
        assertTrue(notOwner is ScheduledRideService.RescheduleResult.NotFound, "no existence leak, got $notOwner")
        val tooSoon = g.scheduled.reschedule(rider.id, sr.id, t0.epochSecond + 100)
        assertTrue(tooSoon is ScheduledRideService.RescheduleResult.Invalid && tooSoon.code == "scheduled_too_soon", "got $tooSoon")

        val ok = g.scheduled.reschedule(rider.id, sr.id, newTime)
        assertTrue(ok is ScheduledRideService.RescheduleResult.Updated, "got $ok")
        assertEquals(newTime, g.scheduledStore.byId(sr.id)!!.scheduledForEpochSec)
        assertTrue(g.events.contains("scheduled.ride.updated"), "audit event appended")

        // After dispatch the intent is frozen (the real ride has its own cancel flow).
        g.scheduled.dispatchDue(newTime)
        val frozen = g.scheduled.reschedule(rider.id, sr.id, t0.epochSecond + 9000)
        assertTrue(frozen is ScheduledRideService.RescheduleResult.Conflict && frozen.code == "scheduled_not_editable", "got $frozen")
    }

    @Test
    fun `cancel before dispatch is fee-free and single-shot - after dispatch 409`() {
        val g = Graph()
        val rider = rider(7)
        g.users.insert(rider)
        val sr = (g.scheduled.create(rider, intent) as ScheduledRideService.CreateResult.Created).scheduled

        val tooLong = g.scheduled.cancelByRider(rider.id, sr.id, "x".repeat(201))
        assertTrue(tooLong is ScheduledRideService.CancelResult.Error && tooLong.code == "cancel_reason_too_long", "got $tooLong")

        val ok = g.scheduled.cancelByRider(rider.id, sr.id, "plans changed")
        assertTrue(ok is ScheduledRideService.CancelResult.Cancelled, "got $ok")
        assertEquals(ScheduledRideStatus.CANCELLED_BY_RIDER, g.scheduledStore.byId(sr.id)!!.status)
        assertTrue(g.events.contains("scheduled.ride.cancelled"), "audit event appended")
        assertEquals(0, g.rideStore.forRider(rider.id, 10, 0).size, "cancelled intent never materializes a ride")

        val again = g.scheduled.cancelByRider(rider.id, sr.id)
        assertTrue(again is ScheduledRideService.CancelResult.Conflict && again.code == "scheduled_not_cancellable", "got $again")

        // Dispatching after cancel is a no-op (status filter in scheduledUntil).
        val report = g.scheduled.dispatchDue(t0.epochSecond + 7200)
        assertEquals(0, report.dispatched, "terminal rows never dispatch")
    }

    @Test
    fun `dispatchDue - reminder fires once inside the lead window, dispatch materializes a REAL signed ride`() {
        val g = Graph()
        val rider = rider(8)
        g.users.insert(rider)
        val sr = (g.scheduled.create(rider, intent) as ScheduledRideService.CreateResult.Created).scheduled
        val pickup = sr.scheduledForEpochSec

        // T+0: outside the lead window - nothing happens (default lead 600s).
        var report = g.scheduled.dispatchDue(t0.epochSecond)
        assertEquals(0, report.dispatched + report.reminded + report.failed)

        // T+pickup-600: inside the lead window - reminder fires ONCE, no ride yet.
        report = g.scheduled.dispatchDue(pickup - 600)
        assertEquals(1, report.reminded, "reminder hook v1")
        assertEquals(0, report.dispatched)
        assertTrue(g.events.contains("scheduled.ride.reminder"), "reminder is an event-chain entry")
        val sentAgain = g.scheduled.dispatchDue(pickup - 300)
        assertEquals(0, sentAgain.reminded, "single-shot guard (reminderSent flag)")

        // T+pickup: dispatch creates the REAL ride through RideService.create.
        report = g.scheduled.dispatchDue(pickup)
        assertEquals(1, report.dispatched)
        assertTrue(g.events.contains("scheduled.ride.dispatched"), "dispatch audit event")
        val dispatched = g.scheduledStore.byId(sr.id)!!
        assertEquals(ScheduledRideStatus.DISPATCHED, dispatched.status)
        val rideId = dispatched.rideId!!
        val ride = g.rideStore.byId(rideId)!!
        assertEquals(RideStatus.REQUESTED, ride.status, "the real ride enters the normal dispatch pool")
        assertEquals(rider.id, ride.riderId)
        assertEquals("monaco", ride.city)
        assertTrue(ride.quoteAmountMinor > 0, "signed quote issued at DISPATCH time")
        assertTrue(g.events.contains("ride.requested"), "the real ride is a normal booking (audited)")

        // Another tick: terminal rows are never re-dispatched (idempotent poller).
        report = g.scheduled.dispatchDue(pickup + 30)
        assertEquals(0, report.dispatched + report.reminded + report.failed, "no re-dispatch, no duplicate reminder")
    }

    @Test
    fun `dispatch failures count attempts - DISPATCH_FAILED at maxAttempts with verbatim code`() {
        val cfg = SchedulingConfig(maxAttempts = 3)
        val g = Graph(config = cfg)
        // A rider object NOT present in the user store: create() takes the caller
        // object (no lookup), so the intent exists but every dispatch attempt fails
        // with rider_not_found - the deterministic failure fixture.
        val ghost = User(
            id = Ids.newId(), phone = null, email = null, passwordHash = null,
            displayName = "Ghost Rider", role = Role.RIDER, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        val sr = (g.scheduled.create(ghost, intent) as ScheduledRideService.CreateResult.Created).scheduled
        val pickup = sr.scheduledForEpochSec

        assertEquals(1, g.scheduled.dispatchDue(pickup).failed)
        assertEquals(1, g.scheduledStore.byId(sr.id)!!.attempts, "attempts increment per failed tick")
        assertEquals(1, g.scheduled.dispatchDue(pickup + 1).failed)
        val finalReport = g.scheduled.dispatchDue(pickup + 2)
        assertEquals(1, finalReport.failed)
        val failed = g.scheduledStore.byId(sr.id)!!
        assertEquals(ScheduledRideStatus.DISPATCH_FAILED, failed.status, "terminal at maxAttempts")
        assertEquals(3, failed.attempts)
        assertTrue(g.events.contains("scheduled.ride.dispatch_failed"), "failure audit event")
        // The failed intent never produced a real ride.
        assertEquals(0, g.rideStore.listAll(null, null, 100, 0).size)
    }

    @Test
    fun `listing - owner-scoped, newest first, pagination coerced`() {
        val g = Graph()
        val rider = rider(9)
        val other = rider(10)
        g.users.insert(rider)
        g.users.insert(other)
        // Two intents for this rider + one for another rider. Booking time (createdAt)
        // is the service clock for BOTH of this rider's rows, so the newest-first
        // ORDER assertion lives in the STORE contract test (distinct createdAt);
        // here we assert scoping + shape.
        val a = (g.scheduled.create(rider, intent) as ScheduledRideService.CreateResult.Created).scheduled
        val b = (g.scheduled.create(rider, intent.copy(scheduledForEpochSec = intent.scheduledForEpochSec + 60)) as ScheduledRideService.CreateResult.Created).scheduled
        val otherIntent = (g.scheduled.create(other, intent) as ScheduledRideService.CreateResult.Created).scheduled
        val list = g.scheduled.listForRider(rider.id, 10, 0)
        assertEquals(setOf(a.id, b.id), list.map { it.id }.toSet(), "only this rider's rows")
        assertTrue(list.none { it.id == otherIntent.id }, "the other rider's intent is absent")
        assertEquals(1, g.scheduled.listForRider(rider.id, 1, 0).size, "limit coerced")
    }
}
