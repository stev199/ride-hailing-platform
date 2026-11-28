package com.ridehailing.backend.db

import com.ridehailing.backend.rides.Report
import com.ridehailing.backend.rides.ReportsStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P8-2 PG-backed ReportsStore (V9 migration: ride_reports). Same contract as
 * [com.ridehailing.backend.rides.InMemoryReportsStore]; RatingsReportsStoreContractTest
 * runs identical scenarios against both (in-memory locally, this one on CI's PG
 * container). resolve() is a guarded single-winner UPDATE (status = 'OPEN' in the
 * WHERE, verification-review pattern): two racing resolves yield exactly one
 * RETURNING row.
 */
class PgReportsStore(private val connect: () -> Connection) : ReportsStore {

    private fun ResultSet.toReport(): Report = Report(
        id = getString("id"),
        rideId = getString("ride_id"),
        reporterId = getString("reporter_id"),
        category = getString("category"),
        description = getString("description"),
        status = getString("status"),
        resolution = getString("resolution"),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
        resolvedBy = getString("resolved_by"),
        resolvedAtEpochSec = getTimestamp("resolved_at")?.time?.div(1000),
    )

    override fun insert(report: Report): Report = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO ride_reports (id, ride_id, reporter_id, category, description, status, resolution, created_at, resolved_by, resolved_at) " +
                "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, to_timestamp(?), ?::uuid, ?)",
        ).use { ps ->
            ps.setString(1, report.id)
            ps.setString(2, report.rideId)
            ps.setString(3, report.reporterId)
            ps.setString(4, report.category)
            ps.setString(5, report.description)
            ps.setString(6, report.status)
            ps.setString(7, report.resolution)
            ps.setLong(8, report.createdAtEpochSec)
            ps.setString(9, report.resolvedBy)
            if (report.resolvedAtEpochSec == null) ps.setNull(10, java.sql.Types.TIMESTAMP) else ps.setTimestamp(10, java.sql.Timestamp(report.resolvedAtEpochSec * 1000))
            ps.executeUpdate()
        }
        report
    }

    override fun byId(id: String): Report? = connect().use { c ->
        c.prepareStatement("SELECT * FROM ride_reports WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toReport() else null }
        }
    }

    override fun list(status: String?, limit: Int, offset: Int): List<Report> = connect().use { c ->
        val where = if (status != null) "WHERE status = ?" else ""
        c.prepareStatement(
            "SELECT * FROM ride_reports $where ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
        ).use { ps ->
            var i = 1
            if (status != null) ps.setString(i++, status)
            ps.setInt(i++, limit)
            ps.setInt(i, offset)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<Report>()
                while (rs.next()) out.add(rs.toReport())
                out
            }
        }
    }

    override fun resolve(id: String, resolvedBy: String, resolution: String, nowEpochSec: Long): Report? =
        connect().use { c ->
            c.prepareStatement(
                "UPDATE ride_reports SET status = 'RESOLVED', resolution = ?, resolved_by = ?::uuid, resolved_at = to_timestamp(?) " +
                    "WHERE id = ?::uuid AND status = 'OPEN' RETURNING *",
            ).use { ps ->
                ps.setString(1, resolution)
                ps.setString(2, resolvedBy)
                ps.setLong(3, nowEpochSec)
                ps.setString(4, id)
                ps.executeQuery().use { rs -> if (rs.next()) rs.toReport() else null }
            }
        }
}
