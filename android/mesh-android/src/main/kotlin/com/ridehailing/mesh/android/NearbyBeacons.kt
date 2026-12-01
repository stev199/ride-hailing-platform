package com.ridehailing.mesh.android

import com.ridehailing.mesh.app.BeaconPayload

/**
 * M-4c slice 3 (rider offline UX): the pure machinery behind the offline-ride
 * surface - the nearby-driver beacon directory and the offline request/quote
 * state machine. All decisions are JVM-testable; the wire glue (transport
 * feeding beacons, gateway returning quotes) lands with M-4d GATE 4 and Stage 5
 * GATE 5 - this slice makes the UI contract complete and pinned.
 *
 * PRIVACY (MESH_SPEC_PROMPT): markers carry ONLY the rotating beacon id, the
 * quantized relative offset, the ride-type bitmap and the availability flag -
 * NEVER a driver identity. The rotating id CHANGES per beacon window, so two
 * sessions cannot be linked on screen (identity NEVER from MACs/ADV hints -
 * same M-4b rule, applied to the marker layer).
 */

/** One anonymized nearby driver, as the rider's offline surface renders it. */
data class NearbyDriverMarker(
    /** Rotating beacon id (8 bytes) - the dedup key; never a stable identity. */
    val rotatingId: ByteArray,
    /** Quantized meter offsets (grid [com.ridehailing.mesh.app.BeaconCodec.BEACON_POSITION_GRID_M]) relative to the rider. */
    val latOffsetM: Double,
    val lonOffsetM: Double,
    val rideTypeBitmap: Int,
    val available: Boolean,
    /** False when the HMAC did not verify (rendered flagged, GATE 1 charter). */
    val macVerified: Boolean,
    val heardAtMs: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is NearbyDriverMarker && rotatingId.contentEquals(other.rotatingId)

    override fun hashCode(): Int = rotatingId.contentHashCode()
}

/**
 * TTL directory of decoded driver beacons. [offer] refreshes the entry of the
 * same rotating id (new position wins - beacons carry the CURRENT location);
 * anything not re-heard within [ttlMs] expires. Malformed beacons never enter
 * (the transport decodes first); MAC-invalid ones enter flagged [NearbyDriverMarker.macVerified].
 */
class BeaconDirectory(
    private val nowMs: () -> Long,
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    private val entries = LinkedHashMap<ByteArray, NearbyDriverMarker>()

    fun offer(payload: BeaconPayload, macVerified: Boolean) {
        val heard = nowMs()
        // LinkedHashMap keyed by CONTENT (payload.rotatingId would alias); we
        // remove/re-add so "most recently heard" order is stable for the UI.
        entries.keys.removeAll { it.contentEquals(payload.rotatingId) }
        entries[payload.rotatingId.copyOf()] = NearbyDriverMarker(
            rotatingId = payload.rotatingId.copyOf(),
            latOffsetM = payload.latQuantized * GRID_M,
            lonOffsetM = payload.lonQuantized * GRID_M,
            rideTypeBitmap = payload.rideTypeBitmap,
            available = payload.available,
            macVerified = macVerified,
            heardAtMs = heard,
        )
    }

    /** Current markers: TTL-expired entries dropped, stale entries pruned. */
    fun markers(): List<NearbyDriverMarker> {
        val now = nowMs()
        entries.entries.removeAll { now - it.value.heardAtMs > ttlMs }
        return entries.values.toList()
    }

    fun size(): Int = markers().size

    fun clear() = entries.clear()

    companion object {
        const val DEFAULT_TTL_MS = 90_000L

        /** Mirrors BeaconCodec.BEACON_POSITION_GRID_M (kept local to stay mesh-core-version-independent in tests). */
        const val GRID_M: Double = 10.0
    }
}

/**
 * Offline request/quote lifecycle (pure). The rider UX timeline renders exactly
 * these states; the countdown and the estimate-vs-quote difference are pinned
 * math so the UI copy can never drift from the wire contract.
 */
sealed class OfflineRideState {
    data object Idle : OfflineRideState()

    /** On-device estimate computed from the cached signed fare bundle - explicitly NOT the final price. */
    data class EstimateReady(
        val rideType: String,
        val currency: String,
        val lowTotal: Double,
        val highTotal: Double,
    ) : OfflineRideState()

    /** The RIDE_REQUEST left the device over the mesh (or is queued store-and-forward). */
    data class RequestPending(val sentAtMs: Long) : OfflineRideState()

    /** The signed backend QUOTE returned over the mesh - final, with a validity window. */
    data class QuoteReady(
        val rideType: String,
        val currency: String,
        val amount: Double,
        val estimateLow: Double,
        val estimateHigh: Double,
        val expiresAtMs: Long,
    ) : OfflineRideState()

    /** The quote window elapsed without an accept - the rider may re-request. */
    data object QuoteExpired : OfflineRideState()

    /**
     * GATE 5 accept leg: the rider accepted the quote and the QUOTE_ACCEPT
     * envelope left the device (over the mesh or the HTTPS leg) - the TRIP_UPDATE
     * confirmation is awaited.
     */
    data class AcceptPending(val sentAtMs: Long) : OfflineRideState()

    /**
     * GATE 5 accept leg complete: the backend's TRIP_UPDATE returned over the
     * same path - the trip is CONFIRMED and dispatch owns it (the offline-origin
     * ride is indistinguishable from an online booking from here on).
     */
    data class TripConfirmed(val rideId: String) : OfflineRideState()

    /** No gateway/path in time (or the request was refused upstream). */
    data class Failed(val reason: String) : OfflineRideState()
}

object QuoteCountdown {
    /** Seconds left in the quote window, clamped at 0 (UI renders "expired"). */
    fun remainingSec(expiresAtMs: Long, nowMs: Long): Long =
        ((expiresAtMs - nowMs).coerceAtLeast(0) + 999) / 1000

    fun expired(expiresAtMs: Long, nowMs: Long): Boolean = nowMs >= expiresAtMs
}

object QuoteDifference {
    enum class Bucket { SAME, MINOR, MAJOR }

    /**
     * Compare the FINAL quote against the on-device estimate range. Buckets:
     * within the estimate range -> SAME; deviation <= [MINOR_FRACTION] of the
     * range midpoint -> MINOR; anything else -> MAJOR (the UI copy escalates).
     */
    fun bucket(estimateLow: Double, estimateHigh: Double, quote: Double): Bucket {
        if (quote in estimateLow..estimateHigh) return Bucket.SAME
        val mid = (estimateLow + estimateHigh) / 2.0
        val delta = Math.abs(quote - mid)
        val scale = Math.abs(mid).coerceAtLeast(1.0)
        return if (delta / scale <= MINOR_FRACTION) Bucket.MINOR else Bucket.MAJOR
    }

    const val MINOR_FRACTION = 0.10
}
