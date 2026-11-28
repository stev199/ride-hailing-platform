package com.ridehailing.backend.rides

/**
 * P8-2 in-memory ReportsStore (default graph; the PG store joins on CI like the
 * P1-3/P6-1 stores - RatingsReportsStoreContractTest runs identical scenarios
 * against both).
 */
class InMemoryReportsStore : ReportsStore {
    private val lock = Any()
    private val byId = LinkedHashMap<String, Report>()

    /** Insertion sequence: tie-break for reports created in the same second (PG orders by created_at DESC, id). */
    private val seq = HashMap<String, Long>()
    private var nextSeq = 0L

    override fun insert(report: Report): Report = synchronized(lock) {
        byId[report.id] = report
        seq[report.id] = nextSeq++
        report
    }

    override fun byId(id: String): Report? = synchronized(lock) { byId[id] }

    override fun list(status: String?, limit: Int, offset: Int): List<Report> = synchronized(lock) {
        byId.values
            .filter { status == null || it.status == status }
            .sortedWith(compareByDescending<Report> { it.createdAtEpochSec }.thenByDescending { seq[it.id] ?: 0L })
            .drop(offset)
            .take(limit)
    }

    override fun resolve(id: String, resolvedBy: String, resolution: String, nowEpochSec: Long): Report? =
        synchronized(lock) {
            val current = byId[id] ?: return null
            // Single-winner guard (verification review pattern): only an OPEN report resolves.
            if (current.status != Report.STATUS_OPEN) return null
            val next = current.copy(
                status = Report.STATUS_RESOLVED,
                resolution = resolution,
                resolvedBy = resolvedBy,
                resolvedAtEpochSec = nowEpochSec,
            )
            byId[id] = next
            next
        }
}
