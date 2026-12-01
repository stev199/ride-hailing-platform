package com.ridehailing.backend.analytics

/**
 * P9-3 analytics store port (NotificationStore/SupportStore pattern): in-memory
 * default, PG-backed on CI (PgAnalyticsStore reads the V20 views). The store
 * window-filters and returns RAW FACTS; all grouping is pure (Analytics.kt).
 */
interface AnalyticsStore {

    /** Rides created within the window [cutoffEpochSec, now]. */
    fun ridesInWindow(cutoffEpochSec: Long): List<RideFact>

    /** Platform-wallet CREDIT legs posted within the window [cutoffEpochSec, now]. */
    fun revenueInWindow(cutoffEpochSec: Long): List<RevenueFact>
}
