package com.ridehailing.backend.db

import com.ridehailing.backend.security.SecurityEvent
import com.ridehailing.backend.security.SecurityEventStatus
import com.ridehailing.backend.security.SecurityEventType
import com.ridehailing.backend.security.SecurityEventStore
import com.ridehailing.backend.security.SecuritySightingStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P9-4 PG-backed security stores (V21 migration: security_event + security_sighting).
 * Same contract as [com.ridehailing.backend.security.InMemorySecurityEventStore] /
 * [com.ridehailing.backend.security.InMemorySecuritySightingStore]; the contract test
 * runs identical scenarios against both. resolve() is a guarded single-winner UPDATE
 * (status = 'OPEN' in the WHERE) - two racing admins yield exactly one RETURNING row
 * (verification-review pattern, PgSafetyStore). userId is NULLABLE (spike events key
 * on the attempted identifier), so ?::uuid binds read null-safe.
 */
class PgSecurityEventStore(private val connect: () -> Connection) : SecurityEventStore {

    private fun ResultSet.toEvent(): SecurityEvent = SecurityEvent(
        id = getString("id"),
        type = SecurityEventType.valueOf(getString("type")),
        userId = getString("user_id"),
        detail = getString("detail"),
        status = SecurityEventStatus.valueOf(getString("status")),
        createdAtEpochSec = getLong("created_at_epoch_sec"),
        resolvedAtEpochSec = getObject("resolved_at_epoch_sec")?.let { getLong("resolved_at_epoch_sec") },
        resolution = getString("resolution"),
    )

    private fun bindNullableUuid(ps: java.sql.PreparedStatement, index: Int, value: String?) {
        if (value == null) ps.setNull(index, java.sql.Types.VARCHAR) else ps.setString(index, value)
    }

    override fun append(event: SecurityEvent): SecurityEvent = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO security_event (id, type, user_id, detail, status, created_at_epoch_sec, resolved_at_epoch_sec, resolution) " +
                "VALUES (?::uuid, ?, ?::uuid, ?, ?, ?, ?, ?)",
        ).use { ps ->
            ps.setString(1, event.id)
            ps.setString(2, event.type.name)
            bindNullableUuid(ps, 3, event.userId)
            ps.setString(4, event.detail)
            ps.setString(5, event.status.name)
            ps.setLong(6, event.createdAtEpochSec)
            if (event.resolvedAtEpochSec == null) ps.setNull(7, java.sql.Types.BIGINT) else ps.setLong(7, event.resolvedAtEpochSec!!)
            ps.setString(8, event.resolution)
            ps.executeUpdate()
        }
        event
    }

    override fun findById(id: String): SecurityEvent? = connect().use { c ->
        c.prepareStatement("SELECT * FROM security_event WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toEvent() else null }
        }
    }

    override fun list(
        status: SecurityEventStatus?,
        type: SecurityEventType?,
        userId: String?,
        limit: Int,
        offset: Int,
    ): List<SecurityEvent> = connect().use { c ->
        val clauses = mutableListOf<String>()
        status?.let { clauses.add("status = ?") }
        type?.let { clauses.add("type = ?") }
        userId?.let { clauses.add("user_id = ?::uuid") }
        val where = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        c.prepareStatement(
            "SELECT * FROM security_event $where ORDER BY created_at_epoch_sec DESC, id LIMIT ? OFFSET ?",
        ).use { ps ->
            var i = 1
            status?.let { ps.setString(i++, it.name) }
            type?.let { ps.setString(i++, it.name) }
            userId?.let { ps.setString(i++, it) }
            ps.setInt(i++, limit)
            ps.setInt(i, offset)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<SecurityEvent>()
                while (rs.next()) out.add(rs.toEvent())
                out
            }
        }
    }

    override fun resolve(id: String, resolution: String, atSec: Long): SecurityEvent? = connect().use { c ->
        c.prepareStatement(
            "UPDATE security_event SET status = 'RESOLVED', resolution = ?, resolved_at_epoch_sec = ? " +
                "WHERE id = ?::uuid AND status = 'OPEN' RETURNING *",
        ).use { ps ->
            ps.setString(1, resolution)
            ps.setLong(2, atSec)
            ps.setString(3, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toEvent() else null }
        }
    }

    override fun hasOpen(type: SecurityEventType, key: String): Boolean = connect().use { c ->
        c.prepareStatement(
            "SELECT 1 FROM security_event WHERE type = ? AND status = 'OPEN' AND detail = ? LIMIT 1",
        ).use { ps ->
            ps.setString(1, type.name)
            ps.setString(2, key)
            ps.executeQuery().use { rs -> rs.next() }
        }
    }
}

class PgSecuritySightingStore(private val connect: () -> Connection) : SecuritySightingStore {
    override fun firstSeen(userId: String, kind: String, key: String, atSec: Long): Boolean = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO security_sighting (user_id, kind, key, first_seen_epoch_sec) VALUES (?::uuid, ?, ?, ?) " +
                "ON CONFLICT (user_id, kind, key) DO NOTHING",
        ).use { ps ->
            ps.setString(1, userId)
            ps.setString(2, kind)
            ps.setString(3, key)
            ps.setLong(4, atSec)
            ps.executeUpdate() == 1
        }
    }
}
