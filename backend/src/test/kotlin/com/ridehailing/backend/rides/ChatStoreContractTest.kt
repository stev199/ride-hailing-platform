package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import org.flywaydb.core.Flyway

/**
 * P8-5a ChatStore contract (RatingsReportsStoreContractTest pattern): the SAME
 * scenarios against the in-memory store AND Postgres when a PG is reachable
 * (in-memory locally, PG on CI + the round-38 local-PG parity setup). PG needs a
 * real rides row (ride_id FK) - seeded per scenario with raw SQL (minimal V5
 * columns, independent of quote-column drift).
 */
class ChatStoreContractTest {

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    private fun stores(): List<Pair<String, ChatStore>> {
        val list = mutableListOf<Pair<String, ChatStore>>(
            "in-memory" to InMemoryChatStore(),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            list.add("postgres" to com.ridehailing.backend.db.PgChatStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        return list
    }

    /** PG needs real app_user rows for the FKs (verification contract lesson, CI round 22). */
    private fun seedUser(userId: String) {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
            c.prepareStatement(
                "INSERT INTO app_user (id, display_name, role, status, locale) " +
                    "VALUES (?::uuid, 'chat-contract-seed', 'RIDER', 'ACTIVE', 'en') " +
                    "ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setString(1, userId)
                ps.executeUpdate()
            }
        }
    }

    /** Minimal V5 rides row (FK target); columns beyond V5 default server-side. */
    private fun seedRide(rideId: String, riderId: String) {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
            c.prepareStatement(
                "INSERT INTO rides (id, rider_id, status, city, ride_type, payment_method, " +
                    "pickup_lat, pickup_lon, dropoff_lat, dropoff_lon, quote_json, quote_signature, " +
                    "quote_amount_minor, quote_currency, quote_valid_until, quote_issued_at, quote_mode) " +
                    "VALUES (?::uuid, ?::uuid, 'REQUESTED', 'monaco', 'standard', 'CASH', " +
                    "0, 0, 0, 0, '{}', '', 1000, 'EUR', now(), now(), 'upfront_locked') " +
                    "ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setString(1, rideId)
                ps.setString(2, riderId)
                ps.executeUpdate()
            }
        }
    }

    private fun message(rideId: String, seq: Long, role: String = "RIDER") = ChatMessage(
        id = Ids.newId(),
        rideId = rideId,
        senderId = "00000000-0000-0000-0000-000000000000",
        senderRole = role,
        seq = seq,
        body = "msg-$seq",
        createdAtEpochSec = 0,
    )

    private fun scenario(name: String, store: ChatStore, pg: Boolean) {
        val rideId = if (pg) com.ridehailing.backend.auth.Ids.newId() else "ride-$name"
        if (pg) {
            seedUser("00000000-0000-0000-0000-000000000000")
            seedRide(rideId, "00000000-0000-0000-0000-000000000000")
        }

        // Insert 3, pull incrementally, count.
        store.insert(message(rideId, 1))
        store.insert(message(rideId, 2, "DRIVER"))
        store.insert(message(rideId, 3))

        assertEquals(3L, store.countForRide(rideId), "$name: count")

        val all = store.byRide(rideId, 0, 200)
        assertEquals(listOf(1L, 2L, 3L), all.map { it.seq }, "$name: oldest-first full pull")
        assertEquals("DRIVER", all[1].senderRole, "$name: role round-trip")

        val tail = store.byRide(rideId, 2, 200)
        assertEquals(listOf(3L), tail.map { it.seq }, "$name: after is exclusive")

        val capped = store.byRide(rideId, 0, 2)
        assertEquals(listOf(1L, 2L), capped.map { it.seq }, "$name: limit caps the page")

        // A unique (ride_id, seq) violation throws on BOTH stores (the 409 chat_seq_conflict backstop).
        val duplicate = try {
            store.insert(message(rideId, 2, "DRIVER"))
            false
        } catch (_: Exception) {
            true
        }
        assertEquals(true, duplicate, "$name: duplicate seq refused")
    }

    @Test
    fun chatStore_contract() {
        for ((name, store) in stores()) {
            scenario(name, store, pg = name == "postgres")
        }
    }
}
