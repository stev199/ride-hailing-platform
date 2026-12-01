package com.ridehailing.mesh.android

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * M-4c slice 3 (rider offline UX): the UI-facing seam between the mesh stack
 * and the offline-ride surface. v1 OWNS the state; the wire glue lands with
 * M-4d GATE 4 / Stage 5 GATE 5 (the transport feeds [onBeaconHeard] per beacon
 * window; the gateway path feeds [onQuoteReceived] / [onRequestFailed]).
 *
 * The beacons flow backs the map markers + the "N drivers heard" aggregate; the
 * ride flow backs the estimate -> request -> quote timeline. Both are
 * aggregate/anonymous by construction ([NearbyDriverMarker] has no identity).
 */
@Singleton
class MeshRideSource @Inject constructor() {

    private val nowMs = { System.currentTimeMillis() }
    val directory = BeaconDirectory(nowMs)

    private val _beacons = MutableStateFlow<List<NearbyDriverMarker>>(emptyList())
    val beacons: StateFlow<List<NearbyDriverMarker>> = _beacons.asStateFlow()

    private val _ride = MutableStateFlow<OfflineRideState>(OfflineRideState.Idle)
    val ride: StateFlow<OfflineRideState> = _ride.asStateFlow()

    /** Transport hook: one decoded beacon payload per reception. */
    fun onBeaconHeard(payload: com.ridehailing.mesh.app.BeaconPayload, macVerified: Boolean) {
        directory.offer(payload, macVerified)
        _beacons.value = directory.markers()
    }

    /** Per-beacon-window hook: refresh the marker list even when nothing new arrived. */
    fun refreshBeacons() {
        _beacons.value = directory.markers()
    }

    /** The on-device estimator produced the offline estimate (NOT the final price). */
    fun onEstimateReady(rideType: String, currency: String, lowTotal: Double, highTotal: Double) {
        if (_ride.value is OfflineRideState.RequestPending ||
            _ride.value is OfflineRideState.QuoteReady
        ) return
        _ride.value = OfflineRideState.EstimateReady(rideType, currency, lowTotal, highTotal)
    }

    /** The RIDE_REQUEST left the device (or entered the store-and-forward queue). */
    fun onRequestSent(sentAtMs: Long = System.currentTimeMillis()) {
        _ride.value = OfflineRideState.RequestPending(sentAtMs)
    }

    /** The signed QUOTE returned over the mesh. */
    fun onQuoteReceived(
        rideType: String,
        currency: String,
        amount: Double,
        estimateLow: Double,
        estimateHigh: Double,
        expiresAtMs: Long,
    ) {
        _ride.value = OfflineRideState.QuoteReady(rideType, currency, amount, estimateLow, estimateHigh, expiresAtMs)
    }

    /** Quote window elapsed without an accept (timer hook). */
    fun onQuoteExpired() {
        if (_ride.value is OfflineRideState.QuoteReady) _ride.value = OfflineRideState.QuoteExpired
    }

    /**
     * No path/gateway in time, refused upstream, or a GATE rejection before the
     * request left (consent_required / auth_required fire from Idle - the state
     * machine must surface them, not swallow them).
     */
    fun onRequestFailed(reason: String) {
        if (_ride.value is OfflineRideState.RequestPending || _ride.value is OfflineRideState.Idle) {
            _ride.value = OfflineRideState.Failed(reason)
        }
    }

    /** Rider dismisses the offline surface / cancels a pending request (local-only v1). */
    fun reset() {
        _ride.value = OfflineRideState.Idle
    }
}
