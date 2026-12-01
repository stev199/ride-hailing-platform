package com.ridehailing.mesh.android

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M-4c slice 2: the diagnostics feed contract on plain JVM. Pins (1) the default
 * snapshot evaluates OFFLINE_NO_PEERS (the honest "no transport bound yet" UI
 * state), (2) update() replaces the whole snapshot (aggregate build - no
 * accumulation of stale counters), (3) the StateFlow always exposes the latest
 * value late-collector-safe.
 */
class MeshDiagnosticsSourceTest {

    @Test
    fun `default snapshot is empty and evaluates OFFLINE_NO_PEERS`() = runTest {
        val source = MeshDiagnosticsSource()
        val snap = source.snapshot.first()
        assertEquals(0, snap.nearbyNodes)
        assertEquals(MeshHealth.OFFLINE_NO_PEERS, MeshHealthRules.evaluate(snap))
    }

    @Test
    fun `update replaces the whole snapshot - latest wins`() = runTest {
        val source = MeshDiagnosticsSource()
        source.update(MeshDiagnosticsSnapshot(nearbyNodes = 4, bestRssiDbm = -60, hopBudget = 3))
        source.update(MeshDiagnosticsSnapshot(nearbyNodes = 1, bestRssiDbm = -95, hopBudget = 0))
        val snap = source.snapshot.first()
        assertEquals(1, snap.nearbyNodes)
        assertEquals(-95, snap.bestRssiDbm)
        assertEquals(0, snap.hopBudget)
        assertEquals("stale healthy window must not linger", MeshHealth.DEGRADED, MeshHealthRules.evaluate(snap))
    }

    @Test
    fun `snapshot flow is the same instance the source holds - StateFlow semantics`() = runTest {
        val source = MeshDiagnosticsSource()
        val seen = source.snapshot
        source.update(MeshDiagnosticsSnapshot(nearbyNodes = 7))
        assertEquals("StateFlow exposes the latest value without re-collecting", 7, seen.value.nearbyNodes)
        assertNotSame(MeshDiagnosticsSnapshot(), seen.value)
        assertTrue(seen.value.nearbyNodes > 0)
    }
}
