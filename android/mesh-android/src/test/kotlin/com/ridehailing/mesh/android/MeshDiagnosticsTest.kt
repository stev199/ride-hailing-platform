package com.ridehailing.mesh.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Mesh health reducer (Stage 4 diagnostics). Pins the aggregate-only contract:
 * the snapshot has NO rider-identifying fields, and the health rules stay honest
 * - OFFLINE_NO_PEERS is a PEER fact (not a "no internet" fact), DEGRADED is the
 * cannot-move-traffic state, HEALTHY needs signal + budget + a draining queue.
 */
class MeshDiagnosticsTest {

    @Test
    fun `no peers is OFFLINE_NO_PEERS regardless of everything else`() {
        assertEquals(
            MeshHealth.OFFLINE_NO_PEERS,
            MeshHealthRules.evaluate(MeshDiagnosticsSnapshot(nearbyNodes = 0, hopBudget = 3, queueSize = 0)),
        )
    }

    @Test
    fun `strong signal + budget + draining queue is HEALTHY`() {
        assertEquals(
            MeshHealth.HEALTHY,
            MeshHealthRules.evaluate(
                MeshDiagnosticsSnapshot(
                    nearbyNodes = 4, bestRssiDbm = -55, hopBudget = 3,
                    queueSize = 2, reachableGateways = 1,
                ),
            ),
        )
    }

    @Test
    fun `weak best signal is DEGRADED even with budget and peers`() {
        assertEquals(
            MeshHealth.DEGRADED,
            MeshHealthRules.evaluate(
                MeshDiagnosticsSnapshot(nearbyNodes = 2, bestRssiDbm = -97, hopBudget = 3, queueSize = 0),
            ),
        )
        // exactly at the threshold stays trustable (-90 >= WEAK_RSSI_DBM)
        assertEquals(
            MeshHealth.HEALTHY,
            MeshHealthRules.evaluate(
                MeshDiagnosticsSnapshot(nearbyNodes = 2, bestRssiDbm = -90, hopBudget = 3, queueSize = 0),
            ),
        )
    }

    @Test
    fun `spent hop budget is DEGRADED`() {
        assertEquals(
            MeshHealth.DEGRADED,
            MeshHealthRules.evaluate(
                MeshDiagnosticsSnapshot(nearbyNodes = 3, bestRssiDbm = -50, hopBudget = 0, queueSize = 0),
            ),
        )
    }

    @Test
    fun `queue pressure is DEGRADED at the pinned threshold`() {
        assertEquals(
            MeshHealth.DEGRADED,
            MeshHealthRules.evaluate(
                MeshDiagnosticsSnapshot(nearbyNodes = 3, bestRssiDbm = -50, hopBudget = 3, queueSize = MeshHealthRules.QUEUE_DEGRADED_AT),
            ),
        )
        assertEquals(
            MeshHealth.HEALTHY,
            MeshHealthRules.evaluate(
                MeshDiagnosticsSnapshot(nearbyNodes = 3, bestRssiDbm = -50, hopBudget = 3, queueSize = MeshHealthRules.QUEUE_DEGRADED_AT - 1),
            ),
        )
    }

    @Test
    fun `null rssi with peers stays healthy when budget and queue are fine`() {
        // A transport that cannot measure RSSI yet must not fake a degraded state.
        assertEquals(
            MeshHealth.HEALTHY,
            MeshHealthRules.evaluate(
                MeshDiagnosticsSnapshot(nearbyNodes = 1, bestRssiDbm = null, hopBudget = 3, queueSize = 0),
            ),
        )
    }
}
