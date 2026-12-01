package com.ridehailing.backend.analytics

import com.ridehailing.backend.ledger.InMemoryLedgerStore
import com.ridehailing.backend.rides.InMemoryRideStore

/**
 * P9-3 in-memory AnalyticsStore (default graph): computes the raw windowed facts
 * from the live InMemoryRideStore + InMemoryLedgerStore - the same joins the V20
 * views run in SQL on the PG side (credits into the platform wallet grouped by
 * ref_type; rides with an assigned driver). All grouping stays pure (Analytics.kt).
 */
class InMemoryAnalyticsStore(
    private val rides: InMemoryRideStore,
    private val ledger: InMemoryLedgerStore,
) : AnalyticsStore {

    override fun ridesInWindow(cutoffEpochSec: Long): List<RideFact> {
        val rows = rides.listAll(status = null, city = null, limit = Int.MAX_VALUE, offset = 0)
        return rows.filter { it.createdAtEpochSec >= cutoffEpochSec }.map {
            RideFact(
                createdAtEpochSec = it.createdAtEpochSec,
                status = it.status.name,
                riderId = it.riderId,
                driverId = it.driverId,
            )
        }
    }

    override fun revenueInWindow(cutoffEpochSec: Long): List<RevenueFact> {
        val platformWalletIds = ledger.snapshotWallets()
            .filter { it.ownerId == PLATFORM_OWNER }
            .map { it.id }
            .toSet()
        if (platformWalletIds.isEmpty()) return emptyList()
        val txById = ledger.snapshotTransactions().associateBy { it.id }
        return ledger.snapshotEntries()
            .filter { it.walletId in platformWalletIds && it.direction.name == "CREDIT" }
            .mapNotNull { entry ->
                val tx = txById[entry.transactionId] ?: return@mapNotNull null
                if (tx.createdAtEpochSec < cutoffEpochSec) return@mapNotNull null
                RevenueFact(
                    createdAtEpochSec = tx.createdAtEpochSec,
                    refType = tx.refType ?: "unspecified",
                    creditedMinor = entry.amountMinor,
                )
            }
    }

    companion object {
        /** RideService.PLATFORM_ACCOUNT - the platform fee wallet's owner id. */
        const val PLATFORM_OWNER = "platform"
    }
}
