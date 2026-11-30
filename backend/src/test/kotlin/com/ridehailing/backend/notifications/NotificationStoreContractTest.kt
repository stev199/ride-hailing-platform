package com.ridehailing.backend.notifications

import com.ridehailing.backend.auth.Ids
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway

/**
 * P9-1 NotificationStore contract (SupportStoreContractTest pattern): the SAME
 * scenarios against the in-memory store AND Postgres when a PG is reachable
 * (in-memory locally, PG on CI). notification rows are FK-free by design (the
 * projection may outlive its source rows); prefs ride in a 1:1 table.
 */
class NotificationStoreContractTest {

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    private fun stores(): List<Pair<String, NotificationStore>> {
        val list = mutableListOf<Pair<String, NotificationStore>>(
            "in-memory" to InMemoryNotificationStore(),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            // Per-test cleanup (r47b lesson): the suite asserts ABSOLUTE counts
            // (unreadCount(USER_1) == 1, list == [b, a]) - leftovers from a sibling
            // test ordered earlier (or a previous run) would break it, exactly like
            // the support suite's cross-test leak on the r47 CI runs.
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                c.createStatement().use { st ->
                    st.executeUpdate("DELETE FROM notifications")
                    st.executeUpdate("DELETE FROM notification_prefs")
                }
            }
            list.add("postgres" to com.ridehailing.backend.db.PgNotificationStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        return list
    }

    companion object {
        // PG casts user_id/id with ?::uuid - literal strings would fail the cast, AND
        // the id must be VALID-UUID hex ('u' in "...u1" is not a hex digit - the r47
        // CI dispatch run proved that exact shape: invalid input syntax for type uuid).
        const val USER_1 = "b0000000-0000-0000-0000-0000000000b1"
        const val USER_2 = "b0000000-0000-0000-0000-0000000000b2"
        const val MISSING = "00000000-0000-0000-0000-00000000dead"
    }

    private fun notification(
        id: String = Ids.newId(),
        userId: String = USER_1,
        category: String = Notification.CATEGORY_RIDES,
        readAt: Long? = null,
        createdAt: Long = 1_000,
    ) = Notification(
        id = id, userId = userId, category = category,
        title = "Title $id", body = "Body $id",
        rideId = null, ticketId = null,
        readAtEpochSec = readAt, createdAtEpochSec = createdAt,
    )

    @Test
    fun `insert + byId + newest-first list with offset pagination`() {
        for ((name, store) in stores()) {
            val s = store
            val a = s.insert(notification(id = Ids.newId(), createdAt = 1_000))
            val b = s.insert(notification(id = Ids.newId(), createdAt = 2_000))
            s.insert(notification(id = Ids.newId(), userId = USER_2, createdAt = 3_000))
            assertEquals(a.id, s.byId(a.id)?.id, name)
            val page = s.ofUser(USER_1, onlyUnread = false, limit = 25, offset = 0)
            assertEquals(listOf(b.id, a.id), page.map { it.id }, name)
            val shifted = s.ofUser(USER_1, onlyUnread = false, limit = 25, offset = 1)
            assertEquals(listOf(a.id), shifted.map { it.id }, name)
        }
    }

    @Test
    fun `onlyUnread filters, unreadCount counts, markRead is a guarded single-winner`() {
        for ((name, store) in stores()) {
            val s = store
            val unread = s.insert(notification(id = Ids.newId(), createdAt = 1_000))
            s.insert(notification(id = Ids.newId(), readAt = 5_000, createdAt = 2_000))
            assertEquals(1, s.unreadCount(USER_1), name)
            assertEquals(1, s.ofUser(USER_1, onlyUnread = true, limit = 25, offset = 0).size, name)
            val marked = s.markRead(unread.id, 6_000)
            assertEquals(6_000L, marked?.readAtEpochSec, name)
            assertNull(s.markRead(unread.id, 7_000), "$name second read must lose (already read)")
            assertNull(s.markRead(MISSING, 7_000), name)
            assertEquals(0, s.unreadCount(USER_1), name)
        }
    }

    @Test
    fun `markAllRead flips only still-unread rows of the caller`() {
        for ((name, store) in stores()) {
            val s = store
            s.insert(notification(id = Ids.newId(), createdAt = 1_000))
            s.insert(notification(id = Ids.newId(), createdAt = 2_000))
            s.insert(notification(id = Ids.newId(), userId = USER_2, createdAt = 3_000))
            assertEquals(2, s.markAllRead(USER_1, 9_000), name)
            assertEquals(0, s.unreadCount(USER_1), name)
            assertEquals(1, s.unreadCount(USER_2), name)
        }
    }

    @Test
    fun `prefs roundtrip - null default, full-replace put, categories survive as a set`() {
        for ((name, store) in stores()) {
            val s = store
            assertNull(s.prefsOf(USER_1), "$name no prefs before the first save")
            val saved = s.putPrefs(
                NotificationPrefs(
                    userId = USER_1,
                    categories = setOf(Notification.CATEGORY_SAFETY, Notification.CATEGORY_SUPPORT),
                    quietStartHour = 22,
                    quietEndHour = 7,
                    updatedAtEpochSec = 1_234,
                ),
            )
            assertTrue(saved.categories.contains(Notification.CATEGORY_SAFETY), name)
            val readBack = s.prefsOf(USER_1)
            assertEquals(setOf(Notification.CATEGORY_SAFETY, Notification.CATEGORY_SUPPORT), readBack?.categories, "$name categories survive the roundtrip as a set")
            assertEquals(22, readBack?.quietStartHour, name)
            assertEquals(7, readBack?.quietEndHour, name)
        }
    }
}
