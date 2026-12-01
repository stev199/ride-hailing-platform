package com.ridehailing.mesh.android

/**
 * Mesh Stage 4 diagnostics (MESH_SPEC_PROMPT: "Drivers see only aggregate
 * counters, never per-rider data"). The snapshot carries ONLY aggregates - node
 * counts, signal/hop/queue numbers, health - and NO rider identifiers, no
 * addresses, no payload traces. The transport layer later fills it; the reducer
 * here is the pinned contract for what "mesh health" means on screen.
 */
data class MeshDiagnosticsSnapshot(
    /** Nodes heard from in the last beacon window (aggregate count only). */
    val nearbyNodes: Int = 0,
    /** Best (highest) RSSI of the last window, null when no peer was heard. */
    val bestRssiDbm: Int? = null,
    /** Remaining hop budget from the signed config bundle. */
    val hopBudget: Int = 0,
    /** Store-and-forward queue depth (envelopes waiting to send). */
    val queueSize: Int = 0,
    /** Route table size (destinations the SourceRouter currently knows). */
    val knownRoutes: Int = 0,
    /** Gateways reachable right now (0 = no internet path via peers). */
    val reachableGateways: Int = 0,
)

enum class MeshHealth { OFFLINE_NO_PEERS, DEGRADED, HEALTHY }

object MeshHealthRules {

    /**
     * - no peers heard -> OFFLINE_NO_PEERS (the UI shows the stale-data card).
     * - peers exist but traffic cannot move trustably (spent hop budget, a
     *   below-threshold best signal, or a store-and-forward queue under
     *   pressure) -> DEGRADED.
     * - peers + signal worth trusting + queue draining -> HEALTHY.
     */
    fun evaluate(snapshot: MeshDiagnosticsSnapshot): MeshHealth {
        if (snapshot.nearbyNodes <= 0) return MeshHealth.OFFLINE_NO_PEERS
        val weakSignal = snapshot.bestRssiDbm != null && snapshot.bestRssiDbm < WEAK_RSSI_DBM
        val budgetSpent = snapshot.hopBudget <= 0
        val queuePressure = snapshot.queueSize >= QUEUE_DEGRADED_AT
        return if (weakSignal || budgetSpent || queuePressure) MeshHealth.DEGRADED else MeshHealth.HEALTHY
    }

    /** Below this the peer is heard but not trustable for a 3-hop quote round-trip. */
    const val WEAK_RSSI_DBM = -90

    /** Queue depth at which the UI must warn (store-and-forward pressure). */
    const val QUEUE_DEGRADED_AT = 25
}
