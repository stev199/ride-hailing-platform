package com.ridehailing.mesh.android.transport

/**
 * M-4b (Stage 4 transport): bounded GATT connection pool - pure decision surface.
 *
 * Android stacks tolerate only a handful of concurrent GATT connections and
 * degrade well before the hard limit (connection callbacks start timing out).
 * The transport opens connections on demand and asks THIS pool what to evict
 * when the budget is full - least-recently-USED first (an LRU by last active
 * exchange, not by connect time, so a busy relay link is never evicted in favor
 * of a stale one).
 *
 * The Android class executes the actual disconnect; the pool only decides. All
 * state transitions are pinned by unit tests.
 */
class ConnectionPool(private val capacity: Int = MAX_GATT_CONNECTIONS) {

    data class Eviction(val evictedPeer: String, val incomingPeer: String)

    private val lastUsed = HashMap<String, Long>()
    private var clockMs = 0L

    /**
     * Marks [peer] as actively used at a strictly-increasing logical time. Returns
     * an [Eviction] when the pool was full and [peer] was admitted anyway - the
     * transport MUST disconnect [Eviction.evictedPeer] after admitting [peer].
     * Returns null when there was room (or [peer] was already pooled).
     */
    fun admit(peer: String): Eviction? {
        require(peer.isNotBlank()) { "peer id required" }
        clockMs += 1
        lastUsed[peer] = clockMs
        if (lastUsed.size <= capacity) return null
        val lru = lastUsed.entries
            .filter { it.key != peer }
            .minByOrNull { it.value }
            ?: return null // capacity 0 edge: nothing evictable, caller rejects
        lastUsed.remove(lru.key)
        return Eviction(evictedPeer = lru.key, incomingPeer = peer)
    }

    /** Timestamps-only refresh (a notify/read counts as use, not just sends). */
    fun touch(peer: String) {
        if (peer in lastUsed) {
            clockMs += 1
            lastUsed[peer] = clockMs
        }
    }

    fun remove(peer: String) {
        lastUsed.remove(peer)
    }

    fun contains(peer: String): Boolean = peer in lastUsed

    fun size(): Int = lastUsed.size

    fun isFull(): Boolean = lastUsed.size >= capacity

    fun peers(): Set<String> = lastUsed.keys.toSet()

    companion object {
        /**
         * Budget pinned for Stage 4: 7 concurrent GATT links. Rationale - Android
         * documented behavior degrades past ~7 client connections (queue overflows
         * on many OEM stacks), and the mesh needs at most: 1 gateway + 3 midpath
         * relays + 2 nearby peers + 1 headroom for a fresh connect handshake.
         */
        const val MAX_GATT_CONNECTIONS: Int = 7
    }
}
