package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway

/**
 * P8-3 ScheduledRideStore contract (RatingsReportsStoreContractTest pattern): the
 * SAME scenarios against the in-memory store AND Postgres when a PG is reachable
 * (in-memory locally, PG on CI). PG needs real app_user rows (rider_id FK) and a
 * real rides row for the DISPATCHED ride_id FK - seeded per scenario with raw SQL.
 */
class ScheduledRideStoreContractTest {

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    private fun stores(): List<Pair<String, ScheduledRideStore>> {
        val list = mutableListOf<Pair<String, ScheduledRideStore>>(
            "in-memory" to InMemoryScheduledRideStore(),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            list.add("postgres" to com.ridehailing.backend.db.PgScheduledRideStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        return list
    }

    /** PG needs a real app_user row for the rider_id FK (verification contract lesson). */
    private fun seedUsers(tag: String, ids: List<String>) {
        if (tag != "postgres") return
        ids.forEach { id ->
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                c.prepareStatement(
                    "INSERT INTO app_user (id, display_name, role, status, locale) " +
                        "VALUES (?::uuid, 'sched-contract-seed', 'RIDER', 'ACTIVE', 'en') " +
                        "ON CONFLICT (id) DO NOTHING",
                ).use { ps ->
                    ps.setString(1, id)
                    ps.executeUpdate()
                }
            }
        }
    }

    /** PG needs a real rides row for the ride_id FK set at DISPATCHED (minimal V5 columns). */
    private fun seedRide(tag: String, rideId: String, riderId: String) {
        if (tag != "postgres") return
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
            c.prepareStatement(
                "INSERT INTO rides (id, rider_id, status, city, ride_type, payment_method, pickup_lat, pickup_lon, " +
                    "dropoff_lat, dropoff_lon, quote_json, quote_signature, quote_amount_minor, quote_currency, " +
                    "quote_valid_until, quote_issued_at, quote_mode) " +
                    "VALUES (?::uuid, ?::uuid, 'REQUESTED', 'monaco', 'standard', 'CASH', 0, 0, 0, 0, '{}', '', 1000, 'EUR', " +
                    "to_timestamp(0), to_timestamp(0), 'upfront_locked') ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setString(1, rideId)
                ps.setString(2, riderId)
                ps.executeUpdate()
            }
        }
    }

    private fun intent(riderId: String, scheduledFor: Long = 1000) = ScheduledRide(
        id = Ids.newId(),
        riderId = riderId,
        city = "monaco",
        rideType = "standard",
        paymentMethod = "CASH",
        note = "contract",
        pickupLat = 43.7384, pickupLon = 7.4246,
        dropoffLat = 43.7543, dropoffLon = 7.4312,
        pickupName = "pick", dropoffName = "drop",
        scheduledForEpochSec = scheduledFor,
        status = ScheduledRideStatus.SCHEDULED,
        createdAtEpochSec = 100,
        updatedAtEpochSec = 100,
    )

    @Test
    fun `insert, byId, forRider round-trip with owner scoping and pagination`() {
        for ((tag, store) in stores()) {
            val rider = Ids.newId()
            val other = Ids.newId()
            seedUsers(tag, listOf(rider, other))

            val a = store.insert(intent(rider, scheduledFor = 1000))
            val b = store.insert(intent(rider, scheduledFor = 2000).copy(
                id = Ids.newId(), createdAtEpochSec = 200, updatedAtEpochSec = 200,
            ))
            store.insert(intent(other, scheduledFor = 3000).copy(id = Ids.newId()))

            val got = store.byId(a.id)!!
            assertEquals(a.id, got.id)
            assertEquals("monaco", got.city)
            assertEquals(43.7384, got.pickupLat)
            assertEquals(1000L, got.scheduledForEpochSec)
            assertEquals(ScheduledRideStatus.SCHEDULED, got.status)
            assertNull(got.rideId, "$tag: no ride link at insert")

            // Owner scoping: only THIS rider's rows, newest created first.
            assertEquals(listOf(b.id, a.id), store.forRider(rider, 10, 0).map { it.id }, "$tag: newest first")
            assertEquals(listOf(a.id), store.forRider(rider, 10, 1).map { it.id }, "$tag: offset pages")
            assertTrue(store.forRider(other, 10, 0).none { it.id == a.id }, "$tag: owner scoping")
            assertNull(store.byId(Ids.newId()), "$tag: unknown id -> null")
        }
    }

    @Test
    fun `scheduledUntil - only SCHEDULED rows, pickup-time order, terminal rows excluded`() {
        for ((tag, store) in stores()) {
            val rider = Ids.newId()
            seedUsers(tag, listOf(rider))
            val early = store.insert(intent(rider, scheduledFor = 100).copy(id = Ids.newId()))
            val late = store.insert(intent(rider, scheduledFor = 200).copy(id = Ids.newId()))
            val future = store.insert(intent(rider, scheduledFor = 900).copy(id = Ids.newId()))

            // Everything scheduled_for <= 500, oldest pickup first.
            assertEquals(
                listOf(early.id, late.id),
                store.scheduledUntil(500, 50).map { it.id },
                "$tag: SCHEDULED rows inside the window, pickup order",
            )
            assertTrue(store.scheduledUntil(500, 50).none { it.id == future.id }, "$tag: beyond the window excluded")

            // After a terminal transition the row leaves the dispatch set.
            store.updateStatus(early.id, ScheduledRideStatus.CANCELLED_BY_RIDER, 300)
            assertEquals(listOf(late.id), store.scheduledUntil(500, 50).map { it.id }, "$tag: terminal rows excluded")
        }
    }

    @Test
    fun `updateStatus - DISPATCHED links the ride, attempts + reminder flag persist`() {
        for ((tag, store) in stores()) {
            val rider = Ids.newId()
            seedUsers(tag, listOf(rider))
            val ride = Ids.newId()
            seedRide(tag, ride, rider)
            val sr = store.insert(intent(rider, scheduledFor = 100))

            // Reminder flag flips WITHOUT a status change (SCHEDULED stays SCHEDULED).
            val reminded = store.updateStatus(sr.id, ScheduledRideStatus.SCHEDULED, 150, reminderSent = true)!!
            assertTrue(reminded.reminderSent, "$tag: reminder single-shot guard persists")
            assertEquals(ScheduledRideStatus.SCHEDULED, reminded.status)

            // Dispatch: status + rideId + updatedAt move together.
            val dispatched = store.updateStatus(sr.id, ScheduledRideStatus.DISPATCHED, 200, rideId = ride)!!
            assertEquals(ScheduledRideStatus.DISPATCHED, dispatched.status)
            assertEquals(ride, dispatched.rideId, "$tag: the real ride link persists")
            assertEquals(200L, dispatched.updatedAtEpochSec)
            assertTrue(dispatched.reminderSent, "$tag: reminder flag survives the dispatch write")

            // Attempts overwrite only when supplied.
            val failed = store.updateStatus(sr.id, ScheduledRideStatus.DISPATCH_FAILED, 300, attempts = 3)!!
            assertEquals(ScheduledRideStatus.DISPATCH_FAILED, failed.status)
            assertEquals(3, failed.attempts)
            assertEquals(ride, failed.rideId, "$tag: ride link survives")

            assertNull(store.updateStatus(Ids.newId(), ScheduledRideStatus.SCHEDULED, 10), "$tag: unknown id -> null")
            assertNull(store.updatePickupTime(Ids.newId(), 500, 10), "$tag: unknown id -> null")
        }
    }

    @Test
    fun `updatePickupTime - only the time moves (reschedule)`() {
        for ((tag, store) in stores()) {
            val rider = Ids.newId()
            seedUsers(tag, listOf(rider))
            val sr = store.insert(intent(rider, scheduledFor = 100))
            val updated = store.updatePickupTime(sr.id, 777, 150)!!
            assertEquals(777L, updated.scheduledForEpochSec)
            assertEquals(150L, updated.updatedAtEpochSec)
            assertEquals(ScheduledRideStatus.SCHEDULED, updated.status, "$tag: reschedule keeps the status")
            assertEquals(100L, updated.createdAtEpochSec, "$tag: createdAt immutable")
        }
    }
}
