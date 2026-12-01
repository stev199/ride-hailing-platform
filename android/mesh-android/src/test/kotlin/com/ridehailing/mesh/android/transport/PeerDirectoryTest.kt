package com.ridehailing.mesh.android.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * M-4b: rotating-address awareness - MACs are hints, logical ids are identity
 * anchors, TTL expiry keeps resolution honest.
 */
class PeerDirectoryTest {

    @Test
    fun `hear then resolve returns the latest mac and rssi`() {
        val d = PeerDirectory()
        d.hear(logical = "aaaa", mac = "AA:BB:CC:00:00:01", rssiDbm = -55, atMs = 1_000)
        val link = d.resolve("aaaa", atMs = 2_000)
        assertNotNull(link)
        assertEquals("AA:BB:CC:00:00:01", link!!.mac)
        assertEquals(-55, link.rssiDbm)
    }

    @Test
    fun `a rotating private address REPLACES the old mac for the same logical id`() {
        val d = PeerDirectory()
        d.hear(logical = "aaaa", mac = "AA:BB:CC:00:00:01", rssiDbm = -55, atMs = 1_000)
        d.hear(logical = "aaaa", mac = "AA:BB:CC:00:00:02", rssiDbm = -60, atMs = 2_000)
        val link = d.resolve("aaaa", atMs = 3_000)!!
        assertEquals("AA:BB:CC:00:00:02", link.mac)
        // the old mac must no longer map anywhere (rotation, not dual-homing)
        assertNull(d.logicalForMac("AA:BB:CC:00:00:01"))
        assertEquals("aaaa", d.logicalForMac("AA:BB:CC:00:00:02"))
    }

    @Test
    fun `the same mac seen on a new logical id is a hint refresh - never dual identity`() {
        val d = PeerDirectory()
        d.hear(logical = "aaaa", mac = "AA:BB:CC:00:00:01", rssiDbm = -55, atMs = 1_000)
        d.hear(logical = "bbbb", mac = "AA:BB:CC:00:00:01", rssiDbm = -58, atMs = 2_000)
        // latest sighting wins the mac hint; identity ALWAYS comes from envelopes
        assertEquals("bbbb", d.logicalForMac("AA:BB:CC:00:00:01"))
        assertEquals("AA:BB:CC:00:00:01", d.resolve("aaaa", atMs = 2_100)!!.mac)
    }

    @Test
    fun `expired peers are unreachable - a stale mac is a dead connect attempt`() {
        val d = PeerDirectory()
        d.hear(logical = "aaaa", mac = "AA:BB:CC:00:00:01", rssiDbm = -55, atMs = 1_000)
        assertNull(d.resolve("aaaa", atMs = 1_000 + PeerDirectory.PEER_TTL_MS + 1))
        // still inside the window -> resolvable
        assertNotNull(d.resolve("aaaa", atMs = 1_000 + PeerDirectory.PEER_TTL_MS - 1))
    }

    @Test
    fun `expire prunes exactly the stale entries and returns the count`() {
        val d = PeerDirectory()
        d.hear("old", "AA:00:00:00:00:01", -60, atMs = 0)
        d.hear("fresh", "AA:00:00:00:00:02", -60, atMs = 100_000)
        val pruned = d.expire(atMs = PeerDirectory.PEER_TTL_MS + 1)
        assertEquals(1, pruned)
        assertNull(d.resolve("old", atMs = PeerDirectory.PEER_TTL_MS + 2))
        assertNotNull(d.resolve("fresh", atMs = PeerDirectory.PEER_TTL_MS + 2))
        // the pruned mac no longer maps
        assertNull(d.logicalForMac("AA:00:00:00:00:01"))
    }

    @Test
    fun `live aggregates feed the diagnostics snapshot - count and best rssi only`() {
        val d = PeerDirectory()
        d.hear("n1", "AA:00:00:00:00:01", -80, atMs = 0)
        d.hear("n2", "AA:00:00:00:00:02", -55, atMs = 0)
        d.hear("n3", "AA:00:00:00:00:03", -70, atMs = 0)
        assertEquals(3, d.liveCount(atMs = 1_000))
        assertEquals(-55, d.bestRssi(atMs = 1_000))
        d.hear("gone", "AA:00:00:00:00:04", -40, atMs = 0)
        d.expire(atMs = PeerDirectory.PEER_TTL_MS + 1)
        assertEquals(0, d.liveCount(atMs = PeerDirectory.PEER_TTL_MS + 2))
        assertNull(d.bestRssi(atMs = PeerDirectory.PEER_TTL_MS + 2))
    }

    @Test
    fun `unknown logical id resolves to null`() {
        val d = PeerDirectory()
        assertNull(d.resolve("ghost", atMs = 1_000))
    }
}
