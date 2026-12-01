package com.ridehailing.backend.db

import com.ridehailing.backend.analytics.AnalyticsStore
import com.ridehailing.backend.analytics.RevenueFact
import com.ridehailing.backend.analytics.RideFact
import java.sql.Connection

/**
 * P9-3 PG-backed AnalyticsStore: reads the V20 views (v_analytics_rides_daily_status,
 * v_analytics_platform_revenue_daily, v_analytics_driver_rides_daily) with the
 * caller's window predicate. The views do the heavy grouping; this store only
 * re-aggregates the windowed day rows back into RAW FACTS (the pure Analytics.kt
 * layer regroups them exactly like the in-memory port does - the two ports answer
 * with the SAME summary shapes by construction).
 */
class PgAnalyticsStore(private val connect: () -> Connection) : AnalyticsStore {

    override fun ridesInWindow(cutoffEpochSec: Long): List<RideFact> = connect().use { c ->
        // The rides FACTS come from the rides table itself (the daily-status view
        // has no rider/driver ids - the ids are needed for the active-counts and
        // the per-driver rows).
        val out = mutableListOf<RideFact>()
        c.prepareStatement(
            "SELECT created_at, status::text, rider_id, driver_id FROM rides WHERE created_at >= to_timestamp(?)",
        ).use { ps ->
            ps.setLong(1, cutoffEpochSec)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out += RideFact(
                        createdAtEpochSec = rs.getTimestamp("created_at").time / 1000,
                        status = rs.getString("status"),
                        riderId = rs.getString("rider_id"),
                        driverId = rs.getString("driver_id"),
                    )
                }
            }
        }
        out
    }

    override fun revenueInWindow(cutoffEpochSec: Long): List<RevenueFact> = connect().use { c ->
        val out = mutableListOf<RevenueFact>()
        c.prepareStatement(
            "SELECT day, ref_type, credited_minor, transactions FROM v_analytics_platform_revenue_daily " +
                "WHERE day >= to_timestamp(?)",
        ).use { ps ->
            ps.setLong(1, cutoffEpochSec)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    // The view pre-groups by (day, ref_type): each row expands to one
                    // fact of its summed amount (the pure layer re-groups by ref_type).
                    val daySec = rs.getTimestamp("day").time / 1000
                    val refType = rs.getString("ref_type") ?: "unspecified"
                    out += RevenueFact(
                        createdAtEpochSec = daySec,
                        refType = refType,
                        creditedMinor = rs.getLong("credited_minor"),
                        transactions = rs.getInt("transactions"),
                    )
                }
            }
        }
        out
    }
}
