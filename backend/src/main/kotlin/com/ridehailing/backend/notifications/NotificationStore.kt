package com.ridehailing.backend.notifications

/**
 * P9-1 notification model + store ports (spec delivery plan 9: notifications).
 * Same port pattern as the P8-7 SupportStore: in-memory default, PG-backed on CI
 * via [com.ridehailing.backend.db.PgNotificationStore].
 *
 * Notifications are the USER-FACING projection of the event chain - derived by the
 * NotificationEventTap (support answers / resolves, ride transitions, safety
 * incident ack/resolve), never user-writable. PII minimization: titles/bodies are
 * short service phrases (no contact snapshots, no chat text, no resolution prose
 * from OTHER users beyond the ticket thread they already see).
 *
 * Categories: RIDES (trip state), CHAT (reserved - live chat already has its own
 * WS, v1 stores no duplicate), SUPPORT (ticket answered/resolved), SAFETY
 * (incident ack/resolve for the reporter).
 *
 * Quiet hours: per-user window muting the LIVE WS push only - rows are ALWAYS
 * stored (nothing is silently lost; the inbox shows everything). start == end
 * disables the window (documented in openapi).
 */
data class Notification(
    val id: String,
    val userId: String,
    val category: String,
    val title: String,
    val body: String,
    val rideId: String?,
    val ticketId: String?,
    val readAtEpochSec: Long?,
    val createdAtEpochSec: Long,
) {
    companion object {
        const val CATEGORY_RIDES = "RIDES"
        const val CATEGORY_CHAT = "CHAT"
        const val CATEGORY_SUPPORT = "SUPPORT"
        const val CATEGORY_SAFETY = "SAFETY"
        val CATEGORIES = listOf(CATEGORY_RIDES, CATEGORY_CHAT, CATEGORY_SUPPORT, CATEGORY_SAFETY)
    }
}

data class NotificationPrefs(
    val userId: String,
    /** Enabled categories - a non-empty subset of [Notification.CATEGORIES]. */
    val categories: Set<String>,
    /** 0..23; start == end disables the window. */
    val quietStartHour: Int,
    val quietEndHour: Int,
    val updatedAtEpochSec: Long,
) {
    /**
     * Quiet-hours check (pure, tested): the LIVE push is muted while the local
     * hour-of-day sits inside the window; midnight-wrapping windows
     * (start > end) work too; start == end is disabled.
     */
    fun suppressesLivePush(hourOfDay: Int): Boolean {
        if (quietStartHour == quietEndHour) return false
        return if (quietStartHour < quietEndHour) {
            hourOfDay in quietStartHour until quietEndHour
        } else {
            hourOfDay >= quietStartHour || hourOfDay < quietEndHour
        }
    }
}

interface NotificationStore {
    fun insert(notification: Notification): Notification

    fun byId(id: String): Notification?

    /** Newest first; [onlyUnread] filters to read_at IS NULL. */
    fun ofUser(userId: String, onlyUnread: Boolean, limit: Int, offset: Int): List<Notification>

    fun unreadCount(userId: String): Int

    /** Guarded read: stamps read_at ONLY when still unread; null when unknown/already read. */
    fun markRead(id: String, atEpochSec: Long): Notification?

    /** Marks every unread row of [userId]; returns how many rows flipped. */
    fun markAllRead(userId: String, atEpochSec: Long): Int

    /** Null when the user never saved prefs (defaults apply). */
    fun prefsOf(userId: String): NotificationPrefs?

    fun putPrefs(prefs: NotificationPrefs): NotificationPrefs
}

/** Thread-safe in-memory implementation (contract tier + local dev default). */
class InMemoryNotificationStore : NotificationStore {
    private val lock = Any()
    private val rows = LinkedHashMap<String, Notification>()
    private val prefsByUser = LinkedHashMap<String, NotificationPrefs>()

    override fun insert(notification: Notification): Notification = synchronized(lock) {
        rows[notification.id] = notification
        notification
    }

    override fun byId(id: String): Notification? = synchronized(lock) { rows[id] }

    override fun ofUser(userId: String, onlyUnread: Boolean, limit: Int, offset: Int): List<Notification> =
        synchronized(lock) {
            rows.values
                .filter { it.userId == userId && (!onlyUnread || it.readAtEpochSec == null) }
                .sortedWith(compareByDescending<Notification> { it.createdAtEpochSec }.thenByDescending { it.id })
                .drop(offset)
                .take(limit)
        }

    override fun unreadCount(userId: String): Int = synchronized(lock) {
        rows.values.count { it.userId == userId && it.readAtEpochSec == null }
    }

    override fun markRead(id: String, atEpochSec: Long): Notification? = synchronized(lock) {
        val current = rows[id] ?: return@synchronized null
        if (current.readAtEpochSec != null) return@synchronized null
        rows[id] = current.copy(readAtEpochSec = atEpochSec)
        rows[id]
    }

    override fun markAllRead(userId: String, atEpochSec: Long): Int = synchronized(lock) {
        var flipped = 0
        for ((id, n) in rows) {
            if (n.userId == userId && n.readAtEpochSec == null) {
                rows[id] = n.copy(readAtEpochSec = atEpochSec)
                flipped++
            }
        }
        flipped
    }

    override fun prefsOf(userId: String): NotificationPrefs? = synchronized(lock) { prefsByUser[userId] }

    override fun putPrefs(prefs: NotificationPrefs): NotificationPrefs = synchronized(lock) {
        prefsByUser[prefs.userId] = prefs
        prefs
    }
}
