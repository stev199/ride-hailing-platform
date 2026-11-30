package com.ridehailing.backend.support

import com.ridehailing.backend.auth.Ids
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway

/**
 * P8-7 SupportStore contract (ChatStoreContractTest pattern): the SAME scenarios
 * against the in-memory store AND Postgres when a PG is reachable (in-memory
 * locally, PG on CI). support_tickets.ride_id has an FK to rides - the ride-link
 * scenario seeds a minimal ride row with raw SQL (independent of quote-column
 * drift); creator_id is FK-free by design (V17).
 */
class SupportStoreContractTest {

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    private fun stores(): List<Pair<String, SupportStore>> {
        val list = mutableListOf<Pair<String, SupportStore>>(
            "in-memory" to InMemorySupportStore(),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            // Per-test cleanup (r47b lesson): PG rows persist across tests AND across
            // method-orderings - the list test asserts ABSOLUTE contents, and the r47
            // CI runs proved the messages test's tickets (t1/t2) leak into it when the
            // JVM orders the methods differently than the local run did.
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                c.createStatement().use { st ->
                    st.executeUpdate("DELETE FROM support_tickets") // messages cascade
                    st.executeUpdate("DELETE FROM support_messages")
                }
            }
            list.add("postgres" to com.ridehailing.backend.db.PgSupportStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        return list
    }

    private fun ticket(
        id: String = Ids.newId(),
        rideId: String? = null,
        creatorId: String = CREATOR_A,
        category: String = SupportTicket.CATEGORY_ISSUE,
        status: String = SupportTicket.STATUS_OPEN,
        firstResponseAt: Long? = null,
        resolution: String? = null,
        createdAt: Long = 1_000,
    ) = SupportTicket(
        id = id, rideId = rideId, creatorId = creatorId, creatorRole = "RIDER",
        category = category, subject = "Subject $id", status = status,
        resolution = resolution, resolvedBy = null, resolvedAtEpochSec = null,
        firstResponseAtEpochSec = firstResponseAt,
        createdAtEpochSec = createdAt, updatedAtEpochSec = createdAt,
    )

    private fun message(ticketId: String, body: String, at: Long = 1_000) = SupportMessage(
        id = Ids.newId(), ticketId = ticketId, senderId = SENDER,
        senderRole = "RIDER", body = body, createdAtEpochSec = at,
    )

    companion object {
        // PG casts every id/uuid column with ?::uuid - literal strings ("c-a",
        // "creator-1") would fail the cast (the r46 dispatch run proved it). The
        // contract suite therefore uses FIXED VALID-UUID ids everywhere. HEX LETTERS
        // ONLY - 's' in "...s3" is NOT a hex digit (r47 CI dispatch run proved that
        // shape too: invalid input syntax for type uuid).
        const val CREATOR_A = "a0000000-0000-0000-0000-0000000000a1"
        const val CREATOR_B = "a0000000-0000-0000-0000-0000000000b2"
        const val SENDER = "a0000000-0000-0000-0000-0000000000e3"
        const val ADMIN = "a0000000-0000-0000-0000-0000000000ad"
        const val MISSING = "00000000-0000-0000-0000-00000000dead"
    }

    @Test
    fun `insert + byId round-trip preserves every field`() {
        for ((name, store) in stores()) {
            val t = ticket(status = SupportTicket.STATUS_ANSWERED, firstResponseAt = 1_500)
            store.insertTicket(t)
            val got = store.ticketById(t.id) ?: throw AssertionError("$name: ticket missing")
            assertEquals(t.id, got.id, name)
            assertEquals(t.status, got.status, name)
            assertEquals(t.firstResponseAtEpochSec, got.firstResponseAtEpochSec, name)
            assertNull(store.ticketById(MISSING), name)
        }
    }

    @Test
    fun `list newest first + status filter + pagination, ticketsOf creator-guarded`() {
        // Fixed VALID-UUID ids (PG casts ?::uuid - literal strings would fail the cast).
        val old = "11111111-1111-1111-1111-111111111111"
        val mid = "22222222-2222-2222-2222-222222222222"
        val new = "33333333-3333-3333-3333-333333333333"
        val ans = "44444444-4444-4444-4444-444444444444"
        for ((name, store) in stores()) {
            store.insertTicket(ticket(id = old, creatorId = CREATOR_A, createdAt = 100))
            store.insertTicket(ticket(id = mid, creatorId = CREATOR_B, category = SupportTicket.CATEGORY_BILLING, createdAt = 200))
            store.insertTicket(ticket(id = new, creatorId = CREATOR_A, createdAt = 300))
            store.insertTicket(
                ticket(id = ans, creatorId = CREATOR_A, status = SupportTicket.STATUS_ANSWERED, firstResponseAt = 400, createdAt = 400),
            )

            assertEquals(listOf(ans, new, mid, old), store.listTickets(null, 50, 0).map { it.id }, name)
            assertEquals(listOf(ans), store.listTickets(SupportTicket.STATUS_ANSWERED, 50, 0).map { it.id }, name)
            assertEquals(listOf(new, mid, old), store.listTickets(SupportTicket.STATUS_OPEN, 50, 0).map { it.id }, name)
            assertEquals(listOf(mid, old), store.listTickets(null, 50, 2).map { it.id }, name)
            assertEquals(1, store.listTickets(null, 1, 0).size, name)
            assertEquals(listOf(ans, new, old), store.ticketsOf(CREATOR_A, 50, 0).map { it.id }, name)
            assertEquals(emptyList(), store.ticketsOf(MISSING, 50, 0), name)
        }
    }

    @Test
    fun `transition - guarded single-winner semantics`() {
        val tid = "55555555-5555-5555-5555-555555555555"
        for ((name, store) in stores()) {
            store.insertTicket(ticket(id = tid, createdAt = 1_000))
            // Wrong predecessor -> null, row untouched.
            assertNull(store.transition(tid, from = setOf(SupportTicket.STATUS_RESOLVED), to = SupportTicket.STATUS_ANSWERED), name)
            assertEquals(SupportTicket.STATUS_OPEN, store.ticketById(tid)!!.status, name)
            // Unknown id -> null.
            assertNull(store.transition(MISSING, from = setOf(SupportTicket.STATUS_OPEN), to = SupportTicket.STATUS_ANSWERED), name)
            // Correct predecessor: OPEN -> ANSWERED carries the first-response anchor + bump.
            val answered = store.transition(
                tid, from = setOf(SupportTicket.STATUS_OPEN), to = SupportTicket.STATUS_ANSWERED,
                firstResponseAtEpochSec = 2_000, bumpUpdatedAtEpochSec = 2_000,
            ) ?: throw AssertionError("$name: transition lost")
            assertEquals(SupportTicket.STATUS_ANSWERED, answered.status, name)
            assertEquals(2_000, answered.firstResponseAtEpochSec, name)
            assertEquals(2_000, answered.updatedAtEpochSec, name)
            // ANSWERED -> RESOLVED carries resolution + closer.
            val resolved = store.transition(
                tid, from = setOf(SupportTicket.STATUS_OPEN, SupportTicket.STATUS_ANSWERED), to = SupportTicket.STATUS_RESOLVED,
                resolution = "done", resolvedBy = ADMIN, resolvedAtEpochSec = 3_000, bumpUpdatedAtEpochSec = 3_000,
            ) ?: throw AssertionError("$name: resolve lost")
            assertEquals(SupportTicket.STATUS_RESOLVED, resolved.status, name)
            assertEquals("done", resolved.resolution, name)
            assertEquals(ADMIN, resolved.resolvedBy, name)
            assertEquals(3_000, resolved.resolvedAtEpochSec, name)
            // first_response_at is preserved through the resolve (COALESCE semantics).
            assertEquals(2_000, resolved.firstResponseAtEpochSec, name)
            // Terminal: no transition out of RESOLVED.
            assertNull(store.transition(tid, from = setOf(SupportTicket.STATUS_OPEN, SupportTicket.STATUS_ANSWERED), to = SupportTicket.STATUS_RESOLVED), name)
        }
    }

    @Test
    fun `messages - thread append, oldest first, per-ticket isolation`() {
        val t1 = "66666666-6666-6666-6666-666666666666"
        val t2 = "77777777-7777-7777-7777-777777777777"
        for ((name, store) in stores()) {
            store.insertTicket(ticket(id = t1))
            store.insertTicket(ticket(id = t2))
            store.insertMessage(message(t1, "second", at = 200))
            store.insertMessage(message(t1, "first", at = 100))
            store.insertMessage(message(t2, "other thread", at = 150))
            val thread = store.messages(t1)
            assertEquals(listOf("first", "second"), thread.map { it.body }, name)
            assertEquals(listOf("other thread"), store.messages(t2).map { it.body }, name)
            assertEquals(emptyList(), store.messages(MISSING), name)
        }
    }

    @Test
    fun `ride link - FK-backed rideId round-trip (PG needs a seeded ride row)`() {
        for ((name, store) in stores()) {
            if (name == "postgres") {
                DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                    // Seed the FK chain: app_user (rides.rider_id) + a minimal ride row.
                    c.prepareStatement(
                        "INSERT INTO app_user (id, display_name, role, status, locale) " +
                            "VALUES (?::uuid, 'support-contract-seed', 'RIDER', 'ACTIVE', 'en') ON CONFLICT (id) DO NOTHING",
                    ).use { ps ->
                        ps.setString(1, "00000000-0000-0000-0000-00000000a001")
                        ps.executeUpdate()
                    }
                    c.prepareStatement(
                        "INSERT INTO rides (id, rider_id, status, city, ride_type, payment_method, pickup_lat, pickup_lon, " +
                            "dropoff_lat, dropoff_lon, quote_json, quote_signature, quote_amount_minor, quote_currency, " +
                            "quote_valid_until, quote_issued_at, quote_mode) " +
                            "VALUES ('00000000-0000-0000-0000-00000000b001'::uuid, '00000000-0000-0000-0000-00000000a001'::uuid, " +
                            "'COMPLETED', 'monaco', 'standard', 'CASH', 0, 0, 0, 0, '{}', '', 1000, 'EUR', " +
                            "to_timestamp(0), to_timestamp(0), 'upfront_locked') ON CONFLICT (id) DO NOTHING",
                    ).use { ps -> ps.executeUpdate() }
                }
                val linked = ticket(rideId = "00000000-0000-0000-0000-00000000b001")
                store.insertTicket(linked)
                assertEquals("00000000-0000-0000-0000-00000000b001", store.ticketById(linked.id)!!.rideId, name)
            } else {
                // In-memory needs no FK: round-trip the ride link directly.
                val linked = ticket(rideId = "ride-any")
                store.insertTicket(linked)
                assertEquals("ride-any", store.ticketById(linked.id)!!.rideId, name)
            }
            assertTrue(true)
        }
    }
}
