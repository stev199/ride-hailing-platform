package com.ridehailing.mesh.android.persist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-4c: versioned snapshot codec - round-trip, malformation-safe, capped. */
class SnapshotCodecTest {

    private fun fullState(): MeshPersistedState = MeshPersistedState(
        seenKeys = listOf(
            PersistedSeenKey(ByteArray(8) { 1 }, ByteArray(16) { 2 }, 123_456L),
            PersistedSeenKey(ByteArray(8) { 3 }, ByteArray(16) { 4 }, 654_321L),
        ),
        routes = listOf(
            PersistedRoute(
                destination = "aabbccdd",
                cost = 3.25,
                expiresAtMs = 999_999L,
                hops = listOf(
                    PersistedHop("relay1", 1.1, 0.2, 0.3, 0.4, 12.5, false),
                    PersistedHop("gw1", 1.0, 0.0, 0.1, 0.0, 30.0, false),
                ),
            ),
        ),
        queued = listOf(
            PersistedQueued("sq-1", ByteArray(64) { 7 }, "relay2", 88_000L, 77_000L),
            PersistedQueued("sq-2", ByteArray(512) { 9 }, null, 88_000L, 77_001L),
        ),
    )

    @Test
    fun `full state round-trips byte-for-byte through the codec`() {
        val state = fullState()
        val restored = SnapshotCodec.decode(SnapshotCodec.encode(state))!!
        assertEquals(state.seenKeys.size, restored.seenKeys.size)
        assertTrue(state.seenKeys[0].originId.contentEquals(restored.seenKeys[0].originId))
        assertTrue(state.seenKeys[0].msgId.contentEquals(restored.seenKeys[0].msgId))
        assertEquals(state.seenKeys[0].expiresAtMs, restored.seenKeys[0].expiresAtMs)
        assertEquals(1, restored.routes.size)
        assertEquals("aabbccdd", restored.routes[0].destination)
        assertEquals(3.25, restored.routes[0].cost, 1e-12)
        assertEquals(2, restored.routes[0].hops.size)
        assertEquals(12.5, restored.routes[0].hops[0].latencyMs, 1e-12)
        assertTrue(!restored.routes[0].hops[0].revoked)
        assertEquals(2, restored.queued.size)
        assertTrue(restored.queued[0].envelopeBytes.contentEquals(state.queued[0].envelopeBytes))
        assertEquals("relay2", restored.queued[0].nextHop)
        assertNull(restored.queued[1].nextHop)
        assertEquals("sq-2", restored.queued[1].id)
    }

    @Test
    fun `empty state round-trips`() {
        val restored = SnapshotCodec.decode(SnapshotCodec.encode(MeshPersistedState.empty()))!!
        assertEquals(0, restored.seenKeys.size)
        assertEquals(0, restored.routes.size)
        assertEquals(0, restored.queued.size)
    }

    @Test
    fun `null garbage truncated and wrong-version snapshots all decode to null`() {
        assertNull(SnapshotCodec.decode(null))
        assertNull(SnapshotCodec.decode(ByteArray(0)))
        assertNull(SnapshotCodec.decode(ByteArray(3))) // magic only
        assertNull(SnapshotCodec.decode(ByteArray(10))) // truncated header

        val good = SnapshotCodec.encode(fullState())
        // wrong version
        val wrongVer = good.copyOf().also { it[3] = 0x7F }
        assertNull(SnapshotCodec.decode(wrongVer))
        // corrupted magic
        val badMagic = good.copyOf().also { it[0] = 'X'.code.toByte() }
        assertNull(SnapshotCodec.decode(badMagic))
        // truncated mid-body
        assertNull(SnapshotCodec.decode(good.copyOfRange(0, good.size / 2)))
        // trailing garbage
        assertNull(SnapshotCodec.decode(good + ByteArray(7)))
        // random garbage never crashes
        val rng = kotlin.random.Random(9)
        repeat(50) {
            val junk = ByteArray(rng.nextInt(1, 300)) { rng.nextInt(0, 256).toByte() }
            // may or may not decode; the ONLY assertion is: no exception
            SnapshotCodec.decode(junk)
        }
    }

    @Test
    fun `oversized section counts are rejected as corrupt files`() {
        // craft a header claiming 4097 seen keys
        val out = java.io.ByteArrayOutputStream()
        out.write('M'.code); out.write('S'.code); out.write('H'.code)
        out.write(SnapshotCodec.VERSION)
        out.write(((4097 ushr 8) and 0xFF)); out.write(4097 and 0xFF)
        assertNull(SnapshotCodec.decode(out.toByteArray()))
    }

    @Test
    fun `caps match the spec budgets`() {
        assertEquals(4096, SnapshotCodec.MAX_SEEN)
        assertEquals(256, SnapshotCodec.MAX_ROUTES)
        assertEquals(128, SnapshotCodec.MAX_QUEUED)
    }
}
