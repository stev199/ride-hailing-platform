package com.ridehailing.mesh.android.persist

/**
 * M-4c (Stage 4 persistence): the PROCESS-DEATH state the mesh must survive,
 * spec Stage 4: "persistence: seen-cache, route table, store-and-forward queue,
 * key material survive process death".
 *
 * These are FLAT, transport-agnostic copies (not references to mesh-core
 * internals): the stack adapter feeds snapshots at checkpoints and rehydrates
 * fresh primitives after a restart. The route form carries the FULL path
 * (CandidatePath hops) so rehydration rebuilds forwarding without re-discovery,
 * and the queue carries raw ENVELOPE BYTES so a codec version change can never
 * strand a persisted message.
 */
data class MeshPersistedState(
    val seenKeys: List<PersistedSeenKey>,
    val routes: List<PersistedRoute>,
    val queued: List<PersistedQueued>,
) {
    companion object {
        fun empty() = MeshPersistedState(emptyList(), emptyList(), emptyList())
    }
}

/** SeenCache.Key + its expiry (dedup continuity across restarts). */
data class PersistedSeenKey(
    val originId: ByteArray,
    val msgId: ByteArray,
    val expiresAtMs: Long,
)

/** RouteTable.RouteEntry reduced to what rehydration needs. */
data class PersistedRoute(
    val destination: String,
    val cost: Double,
    val expiresAtMs: Long,
    val hops: List<PersistedHop>,
)

/** CandidatePath hop in forwarding order. */
data class PersistedHop(
    val node: String,
    val etx: Double,
    val batteryPenalty: Double,
    val loadPenalty: Double,
    val instabilityPenalty: Double,
    val latencyMs: Double,
    val revoked: Boolean,
)

/** StoreAndForward queue item - the envelope rides as RAW BYTES. */
data class PersistedQueued(
    val id: String,
    val envelopeBytes: ByteArray,
    val nextHop: String?,
    val expiresAtMs: Long,
    val queuedAtMs: Long,
)
