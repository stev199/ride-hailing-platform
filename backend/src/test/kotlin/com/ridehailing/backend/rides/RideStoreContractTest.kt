package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import org.flywaydb.core.Flyway

/**
 * P8-4 RideStore contract for countActiveForRider (ScheduledRideStoreContractTest
 * pattern): the SAME scenarios against the in-memory store AND Postgres when a PG
 * is reachable (in-memory fallback; PG on CI AND locally since the round-38 parity
 * fix - the local portable PG makes this variant part of every local run).
 *
 * The active set is the code-pinned non-terminal set of the ride state machine
 * (REQUESTED/ACCEPTED/ARRIVED/IN_PROGRESS): the PgRideStore SQL enumerates it
 * explicitly, the InMemory store derives it from RideStatus.terminal - this test
 * pins the two implementations TOGETHER so a new non-terminal status can only
 * pass with both stores updated (state-machine lesson).
 */
class RideStoreContractTest {

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    private fun stores(): List<Pair<String, RideStore>> {
        val list = mutableListOf<Pair<String, RideStore>>(
            "in-memory" to InMemoryRideStore(),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            list.add("postgres" to com.ridehailing.backend.db.PgRideStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        return list
    }

    /** PG needs a real app_user row for the rides.rider_id FK (contract-test lesson). */
    private fun seedUser(id: String) {
        if (!pgAvailable()) return
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
            c.prepareStatement(
                "INSERT INTO app_user (id, display_name, role, status, locale) " +
                    "VALUES (?::uuid, 'ride-contract-seed', 'RIDER', 'ACTIVE', 'en') " +
                    "ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setString(1, id)
                ps.executeUpdate()
            }
        }
    }

    /** Minimal ride row (same shape the booking service builds, minus the promo fields). */
    private fun ride(riderId: String, status: RideStatus) = Ride(
        id = Ids.newId(),
        riderId = riderId,
        city = "monaco",
        rideType = "standard",
        status = status,
        paymentMethod = "CASH",
        note = null,
        pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
        pickupName = null, dropoffName = null,
        quoteJson = "{}", quoteSignature = "", quoteAmountMinor = 1000, quoteCurrency = "EUR",
        quoteMode = "upfront_locked", quoteMeteredCapMinor = 0,
        quoteIssuedAtEpochSec = 0, quoteValidUntilEpochSec = 90,
        cancelFeeMinor = 0, createdAtEpochSec = 100, updatedAtEpochSec = 100,
    )

    @Test
    fun `countActiveForRider - exactly the non-terminal set, terminal excluded, owner-scoped`() {
        for ((tag, store) in stores()) {
            val rider = Ids.newId()
            val other = Ids.newId()
            seedUser(rider)
            seedUser(other)
            assertEquals(0, store.countActiveForRider(rider), "$tag: fresh rider holds zero active trips")

            // One ride per EVERY status: the count must land on exactly the 4
            // non-terminal ones (a new RideStatus that forgets either store fails here).
            store.insert(ride(rider, RideStatus.REQUESTED))
            store.insert(ride(rider, RideStatus.ACCEPTED))
            store.insert(ride(rider, RideStatus.ARRIVED))
            store.insert(ride(rider, RideStatus.IN_PROGRESS))
            store.insert(ride(rider, RideStatus.COMPLETED))
            store.insert(ride(rider, RideStatus.EXPIRED))
            store.insert(ride(rider, RideStatus.CANCELLED_BY_RIDER))
            store.insert(ride(rider, RideStatus.CANCELLED_BY_DRIVER))
            store.insert(ride(rider, RideStatus.CANCELLED_BY_ADMIN))
            store.insert(ride(rider, RideStatus.CANCELLED_TIMEOUT))
            store.insert(ride(other, RideStatus.REQUESTED)) // another rider never counts

            assertEquals(4, store.countActiveForRider(rider), "$tag: exactly the 4 non-terminal statuses count")
            assertEquals(1, store.countActiveForRider(other), "$tag: owner scoping")
            assertEquals(0, store.countActiveForRider(Ids.newId()), "$tag: unknown rider has zero")

            // A terminal transition frees the slot immediately (booking can resume).
            val inProgress = store.forRider(rider, 50, 0).first { it.status == RideStatus.IN_PROGRESS }
            store.updateStatus(inProgress.id, RideStatus.COMPLETED, 200)
            assertEquals(3, store.countActiveForRider(rider), "$tag: completing a trip frees the slot")
        }
    }
}
