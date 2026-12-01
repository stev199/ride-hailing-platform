package com.ridehailing.backend.analytics

/**
 * P9-3 analytics service (spec admin §analytics): window validation + assembly.
 * The store returns raw facts; the grouping is the PURE Analytics.kt layer, so
 * the service stays a thin shell over tested code.
 *
 * Window: `days` in 1..90 (routes 400 invalid_window outside it); cutoff =
 * now - days*86400 (rolling window, UTC day/week buckets). No caching (v1
 * honesty - the aggregates are cheap on the current data scale and a cached
 * summary would silently go stale mid-session).
 */
class AnalyticsService(private val store: AnalyticsStore) {

    companion object {
        const val MIN_DAYS = 1
        const val MAX_DAYS = 90
        const val DEFAULT_DAYS = 7
    }

    /** Route-validated already (400 invalid_window is a routes concern). */
    fun summary(days: Int, nowEpochSec: Long): AnalyticsSummary {
        val effectiveDays = days.coerceIn(MIN_DAYS, MAX_DAYS)
        val cutoff = nowEpochSec - effectiveDays * 86_400L
        val rideFacts = store.ridesInWindow(cutoff)
        val revenueFacts = store.revenueInWindow(cutoff)
        val (riders, drivers) = activeCounts(rideFacts)
        return AnalyticsSummary(
            days = effectiveDays,
            generatedAtEpochSec = nowEpochSec,
            ridesDaily = groupRidesDaily(rideFacts),
            ridesWeekly = groupRidesWeekly(rideFacts),
            statusRates = groupStatusRates(rideFacts),
            revenueByRefType = groupRevenue(revenueFacts),
            activeRiders = riders,
            activeDrivers = drivers,
            ridesPerDriver = groupRidesPerDriver(rideFacts),
        )
    }
}
