package com.ridehailing.backend.notifications

import com.ridehailing.backend.auth.User

/**
 * P9-1 notification service. State/validation live HERE; routes only translate
 * outcomes (B-04 verbatim errors).
 *
 * push() is called by the NotificationEventTap when the event chain records an
 * event a user should see. Category gates + quiet hours: the STORE always gets
 * the row (nothing silently lost); prefs.categoryEnabled gates whether the row
 * is created at all (an opted-out category produces NO row - that is the
 * preference contract), while quiet hours only mute the LIVE WS push.
 *
 * Event-chain PII discipline: every push appends `notification.created` carrying
 * ids + category ONLY (never title/body) - the chain stays a tamper-evident
 * audit, not a PII store (T-06 rule).
 */
class NotificationService(
    private val store: NotificationStore,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
    private val eventRecorder: ((type: String, payload: Map<String, String?>) -> Unit)? = null,
    private val idGen: () -> String = { com.ridehailing.backend.auth.Ids.newId() },
) {
    companion object {
        const val DEFAULT_LIMIT = 25
        const val MAX_LIMIT = 500
        val CATEGORIES = Notification.CATEGORIES
        /** Categories enabled when the user never saved prefs. */
        val DEFAULT_CATEGORIES = Notification.CATEGORIES.toSet()
    }

    // ------------------------- push (event-tap + future adapters) -------------------------

    /**
     * Store a notification for [userId]. Refused (silently, by contract) when the
     * category is outside [CATEGORIES] or the user opted the category out - the
     * preference center is the authority.
     */
    fun push(
        userId: String,
        category: String,
        title: String,
        body: String,
        rideId: String? = null,
        ticketId: String? = null,
    ): Notification? {
        if (category !in CATEGORIES) return null
        if (userId.isBlank()) return null
        val saved = store.prefsOf(userId)
        if (saved != null && category !in saved.categories) return null
        val now = clock().epochSecond
        val row = store.insert(
            Notification(
                id = idGen(),
                userId = userId,
                category = category,
                title = title,
                body = body,
                rideId = rideId,
                ticketId = ticketId,
                readAtEpochSec = null,
                createdAtEpochSec = now,
            ),
        )
        // Chain carries ids + category only (PII minimization).
        eventRecorder?.invoke(
            "notification.created",
            mapOf(
                "notificationId" to row.id,
                "userId" to userId,
                "category" to category,
            ),
        )
        return row
    }

    // ------------------------- inbox (creator-scoped) -------------------------

    sealed class ListResult {
        data class Page(
            val notifications: List<Notification>,
            val unread: Int,
            val limit: Int,
            val offset: Int,
        ) : ListResult()
        data class Error(val status: Int, val code: String) : ListResult()
    }

    fun list(user: User, onlyUnread: Boolean, limit: Int, offset: Int): ListResult.Page =
        ListResult.Page(
            notifications = store.ofUser(user.id, onlyUnread, limit, offset),
            unread = store.unreadCount(user.id),
            limit = limit,
            offset = offset,
        )

    sealed class ReadResult {
        data class Read(val notification: Notification, val unread: Int) : ReadResult()
        data class Error(val status: Int, val code: String) : ReadResult()
    }

    /** Creator-guarded read receipt (foreign ids answer 404 - no enumeration). */
    fun markRead(user: User, id: String): ReadResult {
        val row = store.byId(id)
        if (row == null || row.userId != user.id) return ReadResult.Error(404, "notification_not_found")
        if (row.readAtEpochSec != null) return ReadResult.Error(409, "already_read")
        val updated = store.markRead(id, clock().epochSecond)
            ?: return ReadResult.Error(409, "already_read") // racing read lost - honest replay
        return ReadResult.Read(updated, store.unreadCount(user.id))
    }

    fun markAllRead(user: User): Int = store.markAllRead(user.id, clock().epochSecond)

    // ------------------------- preference center -------------------------

    sealed class PrefsResult {
        data class Saved(val prefs: NotificationPrefs) : PrefsResult()
        data class Error(val status: Int, val code: String) : PrefsResult()
    }

    /** Effective prefs = stored or defaults (all categories, no quiet window: 0 == 0 disables). */
    fun effectivePrefs(user: User): NotificationPrefs =
        store.prefsOf(user.id)
            ?: NotificationPrefs(
                userId = user.id,
                categories = DEFAULT_CATEGORIES,
                quietStartHour = 0,
                quietEndHour = 0, // start == end disables the window (documented contract)
                updatedAtEpochSec = clock().epochSecond,
            )

    /** Whether the LIVE push to this user is muted right now (quiet hours). */
    fun suppressesLivePush(user: User, hourOfDay: Int): Boolean =
        effectivePrefs(user).suppressesLivePush(hourOfDay)

    /**
     * Full-replace save (D75): categories non-empty subset of [CATEGORIES] (400
     * invalid_categories), hours 0..23 (400 invalid_quiet_hours), start == end
     * disables the window.
     */
    fun putPrefs(
        user: User,
        categories: Set<String>,
        quietStartHour: Int,
        quietEndHour: Int,
    ): PrefsResult {
        if (categories.isEmpty() || categories.any { it !in CATEGORIES }) {
            return PrefsResult.Error(400, "invalid_categories")
        }
        if (quietStartHour !in 0..23 || quietEndHour !in 0..23) {
            return PrefsResult.Error(400, "invalid_quiet_hours")
        }
        val saved = store.putPrefs(
            NotificationPrefs(
                userId = user.id,
                categories = categories,
                quietStartHour = quietStartHour,
                quietEndHour = quietEndHour,
                updatedAtEpochSec = clock().epochSecond,
            ),
        )
        return PrefsResult.Saved(saved)
    }
}
