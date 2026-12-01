package com.ridehailing.core.map

import com.ridehailing.mesh.android.MeshDiagnosticsSnapshot
import com.ridehailing.mesh.android.MeshDiagnosticsSource
import com.ridehailing.mesh.android.MeshHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * M-4c slice 2 MeshDiagnosticsViewModel on plain JVM (Unconfined-Main harness).
 * Pins the screen contract: the health badge is MeshHealthRules.evaluate
 * VERBATIM over the source snapshot (no UI-side re-derivation that could drift
 * from the transport's thresholds), the snapshot passes through aggregate-only,
 * and the default (no transport bound yet) renders OFFLINE_NO_PEERS.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeshDiagnosticsViewModelTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `default state is OFFLINE_NO_PEERS with an empty aggregate snapshot`() = runBlocking {
        val vm = MeshDiagnosticsViewModel(MeshDiagnosticsSource())
        assertEquals(MeshDiagnosticsSnapshot(), vm.snapshot.first())
        assertEquals(MeshHealth.OFFLINE_NO_PEERS, vm.health.first())
    }

    @Test
    fun `health badge rides the pinned rules - healthy and degraded shapes`() = runBlocking {
        val source = MeshDiagnosticsSource()
        val vm = MeshDiagnosticsViewModel(source)
        source.update(MeshDiagnosticsSnapshot(nearbyNodes = 4, bestRssiDbm = -60, hopBudget = 3, queueSize = 1))
        assertEquals(MeshHealth.HEALTHY, vm.health.first())
        source.update(MeshDiagnosticsSnapshot(nearbyNodes = 4, bestRssiDbm = -95, hopBudget = 3, queueSize = 1))
        assertEquals("weak signal must downgrade the badge", MeshHealth.DEGRADED, vm.health.first())
        source.update(MeshDiagnosticsSnapshot(nearbyNodes = 4, bestRssiDbm = -60, hopBudget = 0, queueSize = 1))
        assertEquals("spent hop budget must downgrade the badge", MeshHealth.DEGRADED, vm.health.first())
        source.update(MeshDiagnosticsSnapshot(nearbyNodes = 4, bestRssiDbm = -60, hopBudget = 3, queueSize = 25))
        assertEquals("queue pressure must downgrade the badge", MeshHealth.DEGRADED, vm.health.first())
    }

    @Test
    fun `snapshot passes through verbatim - aggregate counts only`() = runBlocking {
        val source = MeshDiagnosticsSource()
        val vm = MeshDiagnosticsViewModel(source)
        val pushed = MeshDiagnosticsSnapshot(
            nearbyNodes = 7, bestRssiDbm = -55, hopBudget = 4,
            queueSize = 2, knownRoutes = 5, reachableGateways = 1,
        )
        source.update(pushed)
        assertEquals(pushed, vm.snapshot.first())
        assertEquals(7, vm.snapshot.first().nearbyNodes)
        assertEquals(1, vm.snapshot.first().reachableGateways)
    }
}
