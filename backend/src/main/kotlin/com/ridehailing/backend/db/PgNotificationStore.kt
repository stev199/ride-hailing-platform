package com.ridehailing.backend.db

import com.ridehailing.backend.notifications.Notification
import com.ridehailing.backend.notifications.NotificationPrefs
import com.ridehailing.backend.notifications.NotificationStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P9-1 PG-backed NotificationStore (V18 migration: notifications +
 * notification_prefs). Same contract as
 * [com.ridehailing.backend.notifications.InMemoryNotificationStore];
 * NotificationStoreContractTest runs identical scenarios against both.
 *
 * markRead is a guarded UPDATE (WHERE read_at IS NULL, RETURNING *) - a racing
 * double-read yields exactly one winner. markAllRead flips only still-unread rows.
 */
class PgNotificationStore(private val connect: () -> Connection) : NotificationStore {

    private fun ResultSet.toNotification(): Notification = Notification(
        id = getString("id"),
        userId = getString("user_id"),
        category = getString("category"),
        title = getString("title"),
        body = getString("body"),
        rideId = getString("ride_id"),
        ticketId = getString("ticket_id"),
        readAtEpochSec = getTimestamp("read_at")?.time?.div(1000),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
    )

    private fun ResultSet.toPrefs(): NotificationPrefs = NotificationPrefs(
        userId = getString("user_id"),
        categories = getString("categories").split(",").filter { it.isNotEmpty() }.toSet(),
        quietStartHour = getInt("quiet_start_hour"),
        quietEndHour = getInt("quiet_end_hour"),
        updatedAtEpochSec = getTimestamp("updated_at").time / 1000,
    )

    override fun insert(notification: Notification): Notification = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO notifications (id, user_id, category, title, body, ride_id, ticket_id, read_at, created_at) " +
                "VALUES (?::uuid, ?::uuid, ?, ?, ?, ?::uuid, ?::uuid, ?, to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, notification.id)
            ps.setString(2, notification.userId)
            ps.setString(3, notification.category)
            ps.setString(4, notification.title)
            ps.setString(5, notification.body)
            if (notification.rideId == null) ps.setNull(6, java.sql.Types.VARCHAR) else ps.setString(6, notification.rideId)
            if (notification.ticketId == null) ps.setNull(7, java.sql.Types.VARCHAR) else ps.setString(7, notification.ticketId)
            if (notification.readAtEpochSec == null) {
                ps.setNull(8, java.sql.Types.TIMESTAMP)
            } else {
                ps.setTimestamp(8, java.sql.Timestamp(notification.readAtEpochSec * 1000))
            }
            ps.setLong(9, notification.createdAtEpochSec)
            ps.executeUpdate()
        }
        notification
    }

    override fun byId(id: String): Notification? = connect().use { c ->
        c.prepareStatement("SELECT * FROM notifications WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toNotification() else null }
        }
    }

    override fun ofUser(userId: String, onlyUnread: Boolean, limit: Int, offset: Int): List<Notification> =
        connect().use { c ->
            val sql = "SELECT * FROM notifications WHERE user_id = ?::uuid" +
                (if (onlyUnread) " AND read_at IS NULL" else "") +
                " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?"
            c.prepareStatement(sql).use { ps ->
                ps.setString(1, userId)
                ps.setInt(2, limit)
                ps.setInt(3, offset)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<Notification>()
                    while (rs.next()) out.add(rs.toNotification())
                    out
                }
            }
        }

    override fun unreadCount(userId: String): Int = connect().use { c ->
        c.prepareStatement("SELECT COUNT(*) AS n FROM notifications WHERE user_id = ?::uuid AND read_at IS NULL").use { ps ->
            ps.setString(1, userId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt("n") else 0 }
        }
    }

    override fun markRead(id: String, atEpochSec: Long): Notification? = connect().use { c ->
        c.prepareStatement(
            "UPDATE notifications SET read_at = to_timestamp(?) " +
                "WHERE id = ?::uuid AND read_at IS NULL RETURNING *",
        ).use { ps ->
            ps.setLong(1, atEpochSec)
            ps.setString(2, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toNotification() else null }
        }
    }

    override fun markAllRead(userId: String, atEpochSec: Long): Int = connect().use { c ->
        c.prepareStatement(
            "UPDATE notifications SET read_at = to_timestamp(?) " +
                "WHERE user_id = ?::uuid AND read_at IS NULL",
        ).use { ps ->
            ps.setLong(1, atEpochSec)
            ps.setString(2, userId)
            ps.executeUpdate()
        }
    }

    override fun prefsOf(userId: String): NotificationPrefs? = connect().use { c ->
        c.prepareStatement("SELECT * FROM notification_prefs WHERE user_id = ?::uuid").use { ps ->
            ps.setString(1, userId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toPrefs() else null }
        }
    }

    override fun putPrefs(prefs: NotificationPrefs): NotificationPrefs = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO notification_prefs (user_id, categories, quiet_start_hour, quiet_end_hour, updated_at) " +
                "VALUES (?::uuid, ?, ?, ?, to_timestamp(?)) " +
                "ON CONFLICT (user_id) DO UPDATE SET categories = EXCLUDED.categories, " +
                "quiet_start_hour = EXCLUDED.quiet_start_hour, quiet_end_hour = EXCLUDED.quiet_end_hour, " +
                "updated_at = EXCLUDED.updated_at RETURNING *",
        ).use { ps ->
            ps.setString(1, prefs.userId)
            ps.setString(2, prefs.categories.sorted().joinToString(","))
            ps.setInt(3, prefs.quietStartHour)
            ps.setInt(4, prefs.quietEndHour)
            ps.setLong(5, prefs.updatedAtEpochSec)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toPrefs() else prefs }
        }
    }
}
