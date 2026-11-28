package com.ridehailing.backend.rides

/**
 * P8-2 report model + store port (spec A-16 lost-and-found + issue workflow,
 * admin support queue). Same port pattern as [RatingsStore]: in-memory default,
 * PG-backed on CI via [com.ridehailing.backend.db.PgReportsStore].
 *
 * The resolve is SINGLE-WINNER at the store level (guarded update, verification
 * review pattern): the PG UPDATE carries `AND status = 'OPEN'` so two racing
 * resolves yield exactly one winner; the in-memory store mirrors the guard under
 * its lock. Unknown id and already-resolved both return null (the service
 * distinguishes via its prior read and answers 404 / 409 already_resolved).
 */
data class Report(
    val id: String,
    val rideId: String,
    val reporterId: String,
    val category: String,
    /** Free text 1..500 code points (service-enforced, trimmed). */
    val description: String,
    val status: String,
    /** Set by the resolving admin (1..500 code points). */
    val resolution: String?,
    val createdAtEpochSec: Long,
    val resolvedBy: String?,
    val resolvedAtEpochSec: Long?,
) {
    companion object {
        const val STATUS_OPEN = "OPEN"
        const val STATUS_RESOLVED = "RESOLVED"
        const val CATEGORY_LOST_ITEM = "LOST_ITEM"
        const val CATEGORY_ISSUE = "ISSUE"
        const val CATEGORY_OTHER = "OTHER"
        val CATEGORIES = listOf(CATEGORY_LOST_ITEM, CATEGORY_ISSUE, CATEGORY_OTHER)
    }
}

interface ReportsStore {
    fun insert(report: Report): Report

    fun byId(id: String): Report?

    /** Support queue, newest first, optional status filter (null = both). */
    fun list(status: String?, limit: Int, offset: Int): List<Report>

    /** Guarded single-winner resolve; null when unknown OR already RESOLVED. */
    fun resolve(id: String, resolvedBy: String, resolution: String, nowEpochSec: Long): Report?
}
