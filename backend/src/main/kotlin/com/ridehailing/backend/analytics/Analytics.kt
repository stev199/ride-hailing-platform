package com.ridehailing.backend.analytics

import kotlinx.serialization.Serializable

/**
 * P9-3 admin analytics (spec admin §analytics): rides-per-day/week, revenue by
 * fee type, completion + cancel rates, active users, driver utilization - SQL
 * views behind RBAC ANALYTICS_READ (V20), admin AnalyticsPage + CSV on the web
 * half. No paid services (self-hosted only, hard constraint).
 *
 * Port pattern (NotificationStore/SupportStore): [AnalyticsStore] in-memory
 * default + PG-backed on CI (PgAnalyticsStore reads the V20 views). The store
 * returns RAW windowed FACTS only (no grouping); the grouping lives in the PURE
 * functions below so the unit tests drive the aggregation directly (no store,
 * no HTTP, no clock hidden behind the service).
 *
 * PII minimization: RideFact carries riderId for the DISTINCT-rider count only -
 * it is never emitted; the summary exposes counts, buckets and driverId rows
 * (driver ids are already admin-visible on the users/trips surfaces).
 *
 * Day/week buckets are UTC (date_trunc('day'|'week') in PG, the same epoch
 * bucketing in the in-memory port) - documented in openapi; no per-admin
 * timezone personalization (v1 honesty).
 */
data class RideFact(
    val createdAtEpochSec: Long,
    val status: String,
    val riderId: String,
    val driverId: String?,
)

/** One CREDIT leg (or a pre-grouped day-bucket) into the platform fee wallet. */
data class RevenueFact(
    val createdAtEpochSec: Long,
    val refType: String,
    val creditedMinor: Long,
    /** Legs behind this fact (in-memory: 1 per leg; PG: the view's bucket count). */
    val transactions: Int = 1,
)

@Serializable
data class RidesDailyRow(
    val day: String,
    val rides: Int,
    val completed: Int,
    val cancelled: Int,
)

@Serializable
data class RidesWeeklyRow(
    val week: String,
    val rides: Int,
)

@Serializable
data class StatusRateRow(
    val status: String,
    val count: Int,
    /** count / total rides in the window, 3 decimals (0.0 when the window is empty). */
    val rate: Double,
)

@Serializable
data class RevenueRow(
    val refType: String,
    val creditedMinor: Long,
    val transactions: Int,
)

@Serializable
data class DriverRidesRow(
    val driverId: String,
    val rides: Int,
)

@Serializable
data class AnalyticsSummary(
    val days: Int,
    val generatedAtEpochSec: Long,
    val ridesDaily: List<RidesDailyRow>,
    val ridesWeekly: List<RidesWeeklyRow>,
    val statusRates: List<StatusRateRow>,
    val revenueByRefType: List<RevenueRow>,
    val activeRiders: Int,
    val activeDrivers: Int,
    val ridesPerDriver: List<DriverRidesRow>,
)

/** UTC day key ("2026-12-01") of an epoch-second timestamp. */
fun dayKeyOf(epochSec: Long): String =
    java.time.Instant.ofEpochSecond(epochSec).toString().substring(0, 10)

/** ISO week key ("2026-W48") of an epoch-second timestamp (UTC, ISO weeks). */
fun weekKeyOf(epochSec: Long): String {
    val date = java.time.LocalDate.ofInstant(java.time.Instant.ofEpochSecond(epochSec), java.time.ZoneOffset.UTC)
    val fields = java.time.temporal.WeekFields.ISO
    val week = date.get(fields.weekOfWeekBasedYear())
    return "%04d-W%02d".format(date.get(fields.weekBasedYear()), week)
}

private val CANCELLED_STATUSES = setOf(
    "CANCELLED_BY_RIDER", "CANCELLED_BY_DRIVER", "CANCELLED_BY_ADMIN", "CANCELLED_TIMEOUT", "EXPIRED",
)

/**
 * Rides per day over the window, oldest first. A day with rides in ANY status
 * appears; completed/cancelled are status-group counts (the CANCELLED_* family
 * + EXPIRED collapse onto `cancelled` - the spec's "completion + cancel rates"
 * read the statusRates block for the exact statuses).
 */
fun groupRidesDaily(facts: List<RideFact>): List<RidesDailyRow> {
    val byDay = facts.groupBy { dayKeyOf(it.createdAtEpochSec) }
    return byDay.keys.sorted().map { day ->
        val rows = byDay.getValue(day)
        RidesDailyRow(
            day = day,
            rides = rows.size,
            completed = rows.count { it.status == "COMPLETED" },
            cancelled = rows.count { it.status in CANCELLED_STATUSES },
        )
    }
}

/** Rides per ISO week over the window, oldest first. */
fun groupRidesWeekly(facts: List<RideFact>): List<RidesWeeklyRow> {
    val byWeek = facts.groupBy { weekKeyOf(it.createdAtEpochSec) }
    return byWeek.keys.sorted().map { week -> RidesWeeklyRow(week, byWeek.getValue(week).size) }
}

/** Per-status counts + rate over the window (count / total, 3 decimals). */
fun groupStatusRates(facts: List<RideFact>): List<StatusRateRow> {
    val total = facts.size
    if (total == 0) return emptyList()
    return facts.groupBy { it.status }
        .entries
        .sortedBy { it.key }
        .map { (status, rows) ->
            StatusRateRow(status = status, count = rows.size, rate = Math.round(rows.size * 1000.0 / total) / 1000.0)
        }
}

/** Platform credits by ref_type over the window, biggest first. */
fun groupRevenue(facts: List<RevenueFact>): List<RevenueRow> =
    facts.groupBy { it.refType }
        .entries
        .map { (refType, rows) ->
            RevenueRow(
                refType = refType,
                creditedMinor = rows.sumOf { it.creditedMinor },
                transactions = rows.sumOf { it.transactions },
            )
        }
        .sortedByDescending { it.creditedMinor }

/** Rides with an assigned driver, per driver, window - biggest first. */
fun groupRidesPerDriver(facts: List<RideFact>): List<DriverRidesRow> =
    facts.filter { it.driverId != null }
        .groupBy { it.driverId!! }
        .entries
        .map { (driverId, rows) -> DriverRidesRow(driverId = driverId, rides = rows.size) }
        .sortedByDescending { it.rides }

/** Distinct riders / drivers with a ride in the window (ids never emitted). */
fun activeCounts(facts: List<RideFact>): Pair<Int, Int> =
    facts.map { it.riderId }.distinct().size to facts.mapNotNull { it.driverId }.distinct().size
