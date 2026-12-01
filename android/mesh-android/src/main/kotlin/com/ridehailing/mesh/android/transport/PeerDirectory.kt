package com.ridehailing.mesh.android.transport

/**
 * M-4b (Stage 4 transport): rotating-address awareness - pure, CI-pinned.
 *
 * BLE private addresses ROTATE (typically every ~15 minutes, per the platform's
 * privacy feature) and ADV-originated connections give nothing better than a
 * MAC + an 8-byte hint. Both are ROUTING HINTS ONLY:
 *
 *  - the LOGICAL mesh address (what routing keys on) is the envelope's originId
 *    carried INSIDE the signed envelope - never the MAC, never the hint;
 *  - this directory tracks logical -> latest-MAC + RSSI + lastSeen so the
 *    transport knows WHERE to open the next GATT link;
 *  - a MAC that shows up on a NEW logical id (rotation or reuse) is a hint
 *    refresh, never an identity statement - the stack re-derives identity from
 *    the envelope signature on every receive.
 *
 * Expiry keeps the directory honest: a peer not heard from within the TTL is
 * unreachable (its MAC may have rotated), so resolve() stops returning it.
 */
class PeerDirectory(
    private val ttlMs: Long = PEER_TTL_MS,
) {
    data class Link(val mac: String, val rssiDbm: Int, val lastSeenMs: Long)

    private val byLogical = HashMap<String, Link>()
    /** MAC -> logical hint for GATT-server callbacks (an inbound write knows only the MAC). */
    private val logicalByMac = HashMap<String, String>()
    private var nowMs = 0L

    /**
     * Records a sighting. [logical] is the stable mesh id (originId hex or the
     * ADV hint hex pre-verification), [mac] the link address seen NOW.
     * A new MAC for a known logical id REPLACES the old one (rotation awareness).
     */
    fun hear(logical: String, mac: String, rssiDbm: Int, atMs: Long) {
        require(logical.isNotBlank() && mac.isNotBlank()) { "logical id and mac required" }
        nowMs = maxOf(nowMs, atMs)
        val previous = byLogical[logical]
        if (previous != null && previous.mac != mac) logicalByMac.remove(previous.mac)
        byLogical[logical] = Link(mac = mac, rssiDbm = rssiDbm, lastSeenMs = atMs)
        logicalByMac[mac] = logical
    }

    /** Where + how strong is this logical peer right now (null = expired/unknown). */
    fun resolve(logical: String, atMs: Long): Link? {
        val link = byLogical[logical] ?: return null
        if (atMs - link.lastSeenMs > ttlMs) return null
        return link
    }

    /** Best-effort logical-id hint for an inbound MAC (server-side write path). */
    fun logicalForMac(mac: String): String? = logicalByMac[mac]

    /** Drops stale entries (TTL passed); returns how many were pruned. */
    fun expire(atMs: Long): Int {
        val stale = byLogical.filter { (_, link) -> atMs - link.lastSeenMs > ttlMs }
        stale.keys.forEach {
            logicalByMac.remove(byLogical.remove(it)?.mac)
        }
        return stale.size
    }

    /** Live (non-expired) peer count for the diagnostics snapshot. */
    fun liveCount(atMs: Long): Int = byLogical.count { (_, link) -> atMs - link.lastSeenMs <= ttlMs }

    /** Strongest live RSSI for the diagnostics snapshot (null = nobody heard). */
    fun bestRssi(atMs: Long): Int? =
        byLogical.values
            .filter { atMs - it.lastSeenMs <= ttlMs }
            .maxByOrNull { it.rssiDbm }
            ?.rssiDbm

    fun allLogical(): Set<String> = byLogical.keys.toSet()

    companion object {
        /**
         * A peer not heard for 2 minutes is treated as unreachable: BLE private
         * addresses rotate every ~15 min, so a stale MAC is a dead connect
         * attempt; the peer re-announces (ADV) and re-enters fresh when back.
         */
        const val PEER_TTL_MS: Long = 120_000
    }
}
