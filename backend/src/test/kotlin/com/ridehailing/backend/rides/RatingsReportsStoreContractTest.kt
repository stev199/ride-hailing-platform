package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway

/**
 * P8-2 RatingsStore + ReportsStore contract (VerificationStoreContractTest
 * pattern): the SAME scenarios against the in-memory stores AND Postgres when a
 * PG is reachable (in-memory locally, PG on CI). PG needs real app_user rows
 * (rater/ratee/reporter/resolved_by FKs) and a real rides row (ride_id FK) -
 * seeded per scenario with raw SQL (minimal V5 columns; the rides row never
 * touches PgRideStore, so the seed stays independent of quote-column drift).
 */
class RatingsReportsStoreContractTest {

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    private fun stores(): List<Pair<String, RatingsStore>> {
        val list = mutableListOf<Pair<String, RatingsStore>>(
            "in-memory" to InMemoryRatingsStore(),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            list.add("postgres" to com.ridehailing.backend.db.PgRatingsStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        return list
    }

    private fun reportStores(): List<Pair<String, ReportsStore>> {
        val list = mutableListOf<Pair<String, ReportsStore>>(
            "in-memory" to InMemoryReportsStore(),
        )
        if (pgAvailable()) {
            list.add("postgres" to com.ridehailing.backend.db.PgReportsStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        return list
    }

    /** PG needs real app_user rows for the FKs (verification contract lesson, CI round 22). */
    private fun seedUsers(tag: String, ids: List<String>) {
        if (tag != "postgres") return
        ids.forEach { id ->
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                c.prepareStatement(
                    "INSERT INTO app_user (id, display_name, role, status, locale) " +
                        "VALUES (?::uuid, 'ratings-contract-seed', 'RIDER', 'ACTIVE', 'en') " +
                        "ON CONFLICT (id) DO NOTHING",
                ).use { ps ->
                    ps.setString(1, id)
                    ps.executeUpdate()
                }
            }
        }
    }

    /** PG needs a real rides row for the ride_id FK (minimal V5 column set, raw SQL). */
    private fun seedRide(tag: String, rideId: String, riderId: String) {
        if (tag != "postgres") return
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
            c.prepareStatement(
                "INSERT INTO rides (id, rider_id, status, city, ride_type, payment_method, pickup_lat, pickup_lon, " +
                    "dropoff_lat, dropoff_lon, quote_json, quote_signature, quote_amount_minor, quote_currency, " +
                    "quote_valid_until, quote_issued_at, quote_mode) " +
                    "VALUES (?::uuid, ?::uuid, 'COMPLETED', 'monaco', 'standard', 'CASH', 0, 0, 0, 0, '{}', '', 1000, 'EUR', " +
                    "to_timestamp(0), to_timestamp(0), 'upfront_locked') ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setString(1, rideId)
                ps.setString(2, riderId)
                ps.executeUpdate()
            }
        }
    }

    private fun rating(
        rideId: String,
        raterId: String,
        rateeId: String,
        stars: Int = 5,
        tipMinor: Long = 0,
        createdAtEpochSec: Long = 100,
    ) = Rating(
        id = Ids.newId(), rideId = rideId, raterId = raterId, raterRole = "RIDER",
        rateeId = rateeId, stars = stars, comment = "contract", tipMinor = tipMinor,
        createdAtEpochSec = createdAtEpochSec,
    )

    private fun report(rideId: String, reporterId: String, createdAtEpochSec: Long = 100, status: String = Report.STATUS_OPEN) =
        Report(
            id = Ids.newId(), rideId = rideId, reporterId = reporterId, category = Report.CATEGORY_LOST_ITEM,
            description = "contract report", status = status, resolution = null,
            createdAtEpochSec = createdAtEpochSec, resolvedBy = null, resolvedAtEpochSec = null,
        )

    @Test
    fun `rating insert, byRideAndRater round-trip, aggregate per ratee`() {
        for ((tag, store) in stores()) {
            val rider = Ids.newId()
            val driver = Ids.newId()
            val stranger = Ids.newId()
            seedUsers(tag, listOf(rider, driver, stranger))
            val ride = Ids.newId()
            seedRide(tag, ride, rider)

            val a = store.insert(rating(ride, rider, driver, stars = 5, tipMinor = 120, createdAtEpochSec = 100))
            assertEquals(a.id, store.byRideAndRater(ride, rider)!!.id)
            assertEquals(5, store.byRideAndRater(ride, rider)!!.stars)
            assertEquals(120L, store.byRideAndRater(ride, rider)!!.tipMinor)
            assertNull(store.byRideAndRater(ride, stranger), "$tag: unknown rater -> null")
            assertNull(store.byRideAndRater(Ids.newId(), rider), "$tag: unknown ride -> null")

            // Two more ratings for the same ratee on OTHER rides: aggregate = 3 ratings, 13 stars.
            val ride2 = Ids.newId()
            seedRide(tag, ride2, rider)
            val ride3 = Ids.newId()
            seedRide(tag, ride3, rider)
            store.insert(rating(ride2, rider, driver, stars = 4))
            store.insert(rating(ride3, stranger, driver, stars = 4))
            val agg = store.aggregateForRatee(driver)
            assertEquals(3L, agg.count, "$tag: count over ALL ratings of the ratee")
            assertEquals(13L, agg.sumStars, "$tag: star sum over ALL ratings of the ratee")
            // The rider's own aggregate stays empty (directions are isolated).
            assertEquals(0L, store.aggregateForRatee(rider).count)
        }
    }

    @Test
    fun `report insert, list newest-first with status filter, guarded single-winner resolve`() {
        for ((tag, store) in reportStores()) {
            val rider = Ids.newId()
            val admin = Ids.newId()
            seedUsers(tag, listOf(rider, admin))
            val ride = Ids.newId()
            seedRide(tag, ride, rider)

            val a = store.insert(report(ride, rider, createdAtEpochSec = 100))
            assertEquals(a.id, store.byId(a.id)!!.id)
            assertEquals(Report.CATEGORY_LOST_ITEM, store.byId(a.id)!!.category)
            assertNull(store.byId(Ids.newId()), "$tag")

            val b = store.insert(report(ride, rider, createdAtEpochSec = 200))
            val cDraft = store.insert(report(ride, rider, createdAtEpochSec = 150))
            val c = store.resolve(cDraft.id, admin, "seed-resolved", 300)
            assertNotNull(c, "$tag: seed resolve")

            // Newest first ACROSS THIS TEST'S OWN ROWS (shared-DB scoping, verification lesson).
            val all = store.list(null, 50, 0).filter { it.id in setOf(a.id, b.id, c.id) }
            assertEquals(listOf(b.id, c.id, a.id), all.map { it.id }, "$tag: newest-first order")

            val open = store.list(Report.STATUS_OPEN, 50, 0).filter { it.id in setOf(a.id, b.id, c.id) }
            assertEquals(listOf(b.id, a.id), open.map { it.id }, "$tag: only OPEN rows under the filter")
            val resolved = store.list(Report.STATUS_RESOLVED, 50, 0).filter { it.id in setOf(a.id, b.id, c.id) }
            assertEquals(listOf(c.id), resolved.map { it.id }, "$tag: only RESOLVED rows under the filter")

            // Guarded single-winner resolve: OPEN resolves once, the second call nulls.
            val r = store.resolve(b.id, admin, "handled", 400)
            assertNotNull(r, "$tag")
            assertEquals(Report.STATUS_RESOLVED, r.status)
            assertEquals(admin, r.resolvedBy)
            assertEquals("handled", r.resolution)
            assertEquals(400L, r.resolvedAtEpochSec)
            assertNull(store.resolve(b.id, admin, "again", 500), "$tag: second resolve is null (single-winner guard)")
            assertNull(store.resolve(Ids.newId(), admin, "x", 500), "$tag: unknown id is null")
        }
    }
}
