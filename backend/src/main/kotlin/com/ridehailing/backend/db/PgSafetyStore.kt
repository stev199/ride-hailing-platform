package com.ridehailing.backend.db

import com.ridehailing.backend.rides.SafetyIncident
import com.ridehailing.backend.rides.SafetyStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P8-6 PG-backed SafetyStore (V16 migration: safety_incidents). Same contract as
 * [com.ridehailing.backend.rides.InMemorySafetyStore]; SafetyStoreContractTest runs
 * identical scenarios against both. ack() is a guarded single-winner UPDATE
 * (status = 'OPEN' in the WHERE), resolve() guards on (OPEN|ACK) - two racing
 * admins yield exactly one RETURNING row (verification-review pattern, PgReportsStore).
 */
class PgSafetyStore(private val connect: () -> Connection) : SafetyStore {

    private fun ResultSet.toIncident(): SafetyIncident = SafetyIncident(
        id = getString("id"),
        rideId = getString("ride_id"),
        reporterId = getString("reporter_id"),
        reporterRole = getString("reporter_role"),
        type = getString("type"),
        status = getString("status"),
        contactsJson = getString("contacts_json"),
        note = getString("note"),
        ackedBy = getString("acked_by"),
        ackedAtEpochSec = getTimestamp("acked_at")?.time?.div(1000),
        resolution = getString("resolution"),
        resolvedBy = getString("resolved_by"),
        resolvedAtEpochSec = getTimestamp("resolved_at")?.time?.div(1000),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
    )

    override fun insert(incident: SafetyIncident): SafetyIncident = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO safety_incidents (id, ride_id, reporter_id, reporter_role, type, status, contacts_json, note, " +
                "acked_by, acked_at, resolution, resolved_by, resolved_at, created_at) " +
                "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?::uuid, ?, ?, ?::uuid, ?, to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, incident.id)
            ps.setString(2, incident.rideId)
            ps.setString(3, incident.reporterId)
            ps.setString(4, incident.reporterRole)
            ps.setString(5, incident.type)
            ps.setString(6, incident.status)
            ps.setString(7, incident.contactsJson)
            ps.setString(8, incident.note)
            if (incident.ackedBy == null) ps.setNull(9, java.sql.Types.VARCHAR) else ps.setString(9, incident.ackedBy)
            if (incident.ackedAtEpochSec == null) ps.setNull(10, java.sql.Types.TIMESTAMP)
            else ps.setTimestamp(10, java.sql.Timestamp(incident.ackedAtEpochSec * 1000))
            ps.setString(11, incident.resolution)
            if (incident.resolvedBy == null) ps.setNull(12, java.sql.Types.VARCHAR) else ps.setString(12, incident.resolvedBy)
            if (incident.resolvedAtEpochSec == null) ps.setNull(13, java.sql.Types.TIMESTAMP)
            else ps.setTimestamp(13, java.sql.Timestamp(incident.resolvedAtEpochSec * 1000))
            ps.setLong(14, incident.createdAtEpochSec)
            ps.executeUpdate()
        }
        incident
    }

    override fun byId(id: String): SafetyIncident? = connect().use { c ->
        c.prepareStatement("SELECT * FROM safety_incidents WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toIncident() else null }
        }
    }

    override fun list(status: String?, limit: Int, offset: Int): List<SafetyIncident> = connect().use { c ->
        val where = if (status != null) "WHERE status = ?" else ""
        c.prepareStatement(
            "SELECT * FROM safety_incidents $where ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
        ).use { ps ->
            var i = 1
            if (status != null) ps.setString(i++, status)
            ps.setInt(i++, limit)
            ps.setInt(i, offset)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<SafetyIncident>()
                while (rs.next()) out.add(rs.toIncident())
                out
            }
        }
    }

    override fun byRide(rideId: String): List<SafetyIncident> = connect().use { c ->
        c.prepareStatement(
            "SELECT * FROM safety_incidents WHERE ride_id = ?::uuid ORDER BY created_at, id",
        ).use { ps ->
            ps.setString(1, rideId)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<SafetyIncident>()
                while (rs.next()) out.add(rs.toIncident())
                out
            }
        }
    }

    override fun ack(id: String, ackedBy: String, nowEpochSec: Long): SafetyIncident? = connect().use { c ->
        c.prepareStatement(
            "UPDATE safety_incidents SET status = 'ACK', acked_by = ?::uuid, acked_at = to_timestamp(?) " +
                "WHERE id = ?::uuid AND status = 'OPEN' RETURNING *",
        ).use { ps ->
            ps.setString(1, ackedBy)
            ps.setLong(2, nowEpochSec)
            ps.setString(3, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toIncident() else null }
        }
    }

    override fun resolve(id: String, resolvedBy: String, resolution: String, nowEpochSec: Long): SafetyIncident? =
        connect().use { c ->
            c.prepareStatement(
                "UPDATE safety_incidents SET status = 'RESOLVED', resolution = ?, resolved_by = ?::uuid, resolved_at = to_timestamp(?) " +
                    "WHERE id = ?::uuid AND status IN ('OPEN','ACK') RETURNING *",
            ).use { ps ->
                ps.setString(1, resolution)
                ps.setString(2, resolvedBy)
                ps.setLong(3, nowEpochSec)
                ps.setString(4, id)
                ps.executeQuery().use { rs -> if (rs.next()) rs.toIncident() else null }
            }
        }
}
