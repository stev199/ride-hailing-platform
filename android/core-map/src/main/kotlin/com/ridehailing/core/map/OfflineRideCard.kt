package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.MeshGatewayRepository
import com.ridehailing.core.data.network.MeshGatewayResult
import com.ridehailing.core.data.prefs.SessionStore
import com.ridehailing.core.data.pricing.FareEstimator
import com.ridehailing.core.data.pricing.OfflineEstimateOutcome
import com.ridehailing.mesh.android.ConsentStore
import com.ridehailing.mesh.android.MeshBackendKeys
import com.ridehailing.mesh.crypto.MeshCrypto
import com.ridehailing.mesh.android.MeshBridgeChannel
import com.ridehailing.mesh.android.MeshGatewayCodec
import com.ridehailing.mesh.android.MeshQuoteAcceptPayload
import com.ridehailing.mesh.android.MeshQuotePayload
import com.ridehailing.mesh.android.MeshRideRequestPayload
import com.ridehailing.mesh.android.MeshRideSource
import com.ridehailing.mesh.android.OfflineRideState
import com.ridehailing.mesh.android.QuoteCountdown
import com.ridehailing.mesh.android.QuoteDifference
import com.ridehailing.mesh.android.persist.MeshOriginKeyStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * M-4c slice 3 (rider offline UX): the offline-ride surface - nearby driver
 * markers on the cached map (via [MapScreen] beacon overlay), the on-device
 * estimate with the NOT-FINAL note (P4-3 [FareEstimator] runs purely on the
 * cached signed fare bundle), the offline request action, the final quote with
 * its expiry countdown and the estimate-vs-quote difference note, and the
 * request status timeline.
 *
 * HONESTY (MESH_SPEC_PROMPT Stage 4): the estimate is never presented as the
 * final price; the quote countdown renders "expired" at 0; when no fare config
 * is cached the estimate section says exactly that (fetch /v1/config while
 * online); when no beacons are heard the card says so instead of pretending.
 * The wire glue (request over the transport, quote back through the gateway)
 * lands with M-4d GATE 4 / Stage 5 GATE 5 - the request action today moves the
 * local timeline and is labeled as pending until the mesh leg exists.
 */
@HiltViewModel
class OfflineRideViewModel @Inject constructor(
    private val meshRide: MeshRideSource,
    private val estimator: FareEstimator,
    private val consent: ConsentStore,
    private val identity: MeshOriginKeyStore,
    private val gateway: MeshGatewayRepository,
    private val bridge: MeshBridgeChannel,
    private val sessionStore: SessionStore,
    private val auth: AuthRepository,
) : ViewModel() {

    /** Raw beacon markers passthrough (RiderMapScreen converts offsets to LatLng). */
    val meshBeacons: StateFlow<List<com.ridehailing.mesh.android.NearbyDriverMarker>> = meshRide.beacons

    private val codec = MeshGatewayCodec()

    /**
     * GATE 5: the crypto/quote context of the CURRENT offline ride session.
     * The sealing pair lives for the app session (the QUOTE returns within
     * seconds); the accept leg needs it again to open the TRIP_UPDATE and to
     * build the QUOTE_ACCEPT, so the pair survives past [request].
     */
    private class RideSession(
        val signing: java.security.KeyPair,
        val sealing: java.security.KeyPair,
        val backend: MeshBackendKeys,
        val originId: ByteArray,
        val epoch: Int,
        val riderId: String,
    )

    @Volatile
    private var rideSession: RideSession? = null

    /** The last QUOTE parsed this session - the accept leg's ride id source. */
    @Volatile
    private var lastQuote: MeshQuotePayload? = null

    private suspend fun gatewayBearer(): String = auth.accessToken()
        ?: throw ApiRequestException(
            com.ridehailing.core.data.network.ApiError("auth_required", "Sign in first", null),
        )

    data class UiState(
        /** Aggregate nearby-driver count (markers carry no identity). */
        val beaconsHeard: Int = 0,
        val ride: OfflineRideState = OfflineRideState.Idle,
        /** Estimate honesty fields straight from the estimator outcome. */
        val estimateLoaded: Boolean = false,
        val routeSource: String? = null,
        val staleConfig: Boolean = false,
        val estimateError: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            meshRide.beacons.collect { _state.value = _state.value.copy(beaconsHeard = it.size) }
        }
        viewModelScope.launch {
            meshRide.ride.collect { _state.value = _state.value.copy(ride = it) }
        }
        // Quote countdown ticker: flips the timeline to expired at 0.
        viewModelScope.launch {
            while (true) {
                val ride = meshRide.ride.value
                if (ride is OfflineRideState.QuoteReady && QuoteCountdown.expired(ride.expiresAtMs, System.currentTimeMillis())) {
                    meshRide.onQuoteExpired()
                }
                delay(1_000)
            }
        }
        // GATE 5 bridge leg: quotes / trip updates arrive ASYNCHRONOUSLY over the
        // mesh (forced relay hop) - the channel surfaces unwrapped QUOTE /
        // TRIP_UPDATE envelopes; the SAME codec trust chain parses them as the
        // HTTPS leg (backend signature verify + device seal open).
        viewModelScope.launch {
            bridge.incoming.collect { msg ->
                val session = rideSession ?: return@collect
                val sealing = session.sealing
                val backendSigning = session.backend.signingKeyRaw
                when (msg) {
                    is MeshBridgeChannel.Incoming.Quote -> {
                        // One quote per session: the FIRST QUOTE fills the timeline
                        // (a late rebroadcast duplicate must not re-render it).
                        if (lastQuote == null && meshRide.ride.value is OfflineRideState.RequestPending) {
                            when (val parsed = codec.parseQuote(msg.envelopeBytes, sealing, backendSigning)) {
                                is com.ridehailing.mesh.android.QuoteParse.Ok -> {
                                    lastQuote = parsed.quote
                                    meshRide.onQuoteReceived(
                                        rideType = pendingRideType,
                                        currency = parsed.quote.currency,
                                        amount = parsed.quote.amountMinor / 100.0,
                                        estimateLow = pendingEstimateLow,
                                        estimateHigh = pendingEstimateHigh,
                                        expiresAtMs = parsed.quote.validUntilEpochSec * 1000,
                                    )
                                }
                                is com.ridehailing.mesh.android.QuoteParse.Invalid ->
                                    meshRide.onRequestFailed(parsed.reason)
                            }
                        }
                    }
                    is MeshBridgeChannel.Incoming.TripUpdate -> {
                        when (val parsed = codec.parseTripUpdate(msg.envelopeBytes, sealing, backendSigning)) {
                            is com.ridehailing.mesh.android.TripUpdateParse.Ok ->
                                meshRide.onTripConfirmed(parsed.update.rideId)
                            is com.ridehailing.mesh.android.TripUpdateParse.Invalid ->
                                meshRide.onAcceptFailed(parsed.reason)
                        }
                    }
                }
            }
        }
    }

    /** Estimate range carried through the async bridge quote (UI honesty fields). */
    @Volatile private var pendingEstimateLow: Double = 0.0
    @Volatile private var pendingEstimateHigh: Double = 0.0
    @Volatile private var pendingRideType: String = "standard"

    /** On-device estimate from the cached signed bundle (works fully offline). */
    fun estimate(pickup: BookingPlace?, dropoff: BookingPlace?, rideType: String?) {
        bookingPickup = pickup
        bookingDropoff = dropoff
        bookingRideType = rideType
        viewModelScope.launch {
            if (pickup == null || dropoff == null) {
                _state.value = _state.value.copy(
                    estimateLoaded = false,
                    estimateError = "assign_pickup_dropoff",
                )
                return@launch
            }
            when (val out = estimator.estimate(
                pickupLat = pickup.lat, pickupLon = pickup.lng,
                dropoffLat = dropoff.lat, dropoffLon = dropoff.lng,
                city = MapConfig.DEFAULT_CITY, rideType = rideType,
            )) {
                is OfflineEstimateOutcome.Ok -> {
                    val est = out.result.estimates.firstOrNull()
                    if (est != null) {
                        // GATE 5 bridge leg: the quote returns ASYNCHRONOUSLY over the
                        // mesh - carry the estimate's honesty fields to that callback.
                        pendingRideType = est.rideType
                        pendingEstimateLow = est.lowTotal
                        pendingEstimateHigh = est.highTotal
                        meshRide.onEstimateReady(est.rideType, est.currency, est.lowTotal, est.highTotal)
                        _state.value = _state.value.copy(
                            estimateLoaded = true,
                            routeSource = out.result.routeSource,
                            staleConfig = out.result.staleConfig,
                            estimateError = null,
                        )
                    }
                }
                is OfflineEstimateOutcome.NoConfig -> _state.value = _state.value.copy(
                    estimateLoaded = false,
                    estimateError = "no_config",
                )
                else -> _state.value = _state.value.copy(estimateLoaded = false, estimateError = "unknown_city")
            }
        }
    }

    /**
     * M-4c timeline entry -> Stage 5 slice C-2: the REAL gateway leg. Consent-first
     * enforcement at the ACTION level too (the mesh never runs without the rider's
     * explicit opt-in); auth gate (the request payload binds the rider identity);
     * then register/rotate the device mesh keys (idempotent upsert), build+seal+sign
     * the RIDE_REQUEST, POST /v1/mesh/gateway, parse the QUOTE into the timeline.
     * Rejections land as verbatim reasons (consent_required / auth_required /
     * replay / signature_or_key_invalid / backend codes).
     *
     * GATE 5 bridge mode (S5-C): when the bridge channel is active the envelope
     * leaves over the MESH (BridgeMeshTransport -> host bridge -> forced relay
     * hop -> gateway node) and the QUOTE comes back ASYNCHRONOUSLY through
     * [bridge.incoming] - the same crypto, a simulated radio.
     */
    fun request() {
        viewModelScope.launch {
            val consented = runCatching { consent.consent.first().riderUseOfflineNetwork }.getOrDefault(false)
            if (!consented) {
                meshRide.onRequestFailed("consent_required")
                return@launch
            }
            val riderId = sessionStore.sessionFlow.first().userId
            if (riderId == null) {
                meshRide.onRequestFailed("auth_required")
                return@launch
            }
            val estimate = meshRide.ride.value as? OfflineRideState.EstimateReady
            meshRide.onRequestSent()
            try {
                val signing = identity.ensureIdentity()
                // v1: the sealing pair lives for the app session - the QUOTE returns
                // within seconds (gateway round-trip); a persisted sealing key is the
                // M-4d follow-up once the key store grows an X25519 blob.
                val sealing = MeshCrypto.newX25519KeyPair()
                val backend = gateway.backendKeys().let {
                    MeshBackendKeys(
                        signingKeyRaw = it.signingKey.unhexCompact(),
                        sealingKeyRaw = it.sealingKey.unhexCompact(),
                    )
                }
                val epoch = 1
                val signingHex = MeshCrypto.rawEd25519(signing.public).hexCompact()
                val sealingHex = MeshCrypto.rawX25519(sealing.public).hexCompact()
                gateway.registerOriginKeys(
                    bearer = gatewayBearer(),
                    signingKeyHex = signingHex,
                    sealingKeyHex = sealingHex,
                    epoch = epoch,
                )
                val originId = MeshCrypto.rotatingOriginId(MeshCrypto.rawEd25519(signing.public), epoch)
                rideSession = RideSession(signing, sealing, backend, originId, epoch, riderId)
                val payload = MeshRideRequestPayload(
                    riderId = riderId,
                    pickupLat = bookingPickup?.lat ?: 0.0,
                    pickupLon = bookingPickup?.lng ?: 0.0,
                    dropoffLat = bookingDropoff?.lat ?: 0.0,
                    dropoffLon = bookingDropoff?.lng ?: 0.0,
                    city = com.ridehailing.core.map.MapConfig.DEFAULT_CITY,
                    rideType = bookingRideType ?: "standard",
                    paymentMethod = "CASH",
                    nonce = java.util.UUID.randomUUID().toString(),
                    createdAtSec = System.currentTimeMillis() / 1000,
                )
                val build = codec.buildRideRequest(signing, sealing, backend, payload, originId, epoch)
                if (build !is com.ridehailing.mesh.android.GatewayRequestBuild.Ok) {
                    meshRide.onRequestFailed("build_${(build as com.ridehailing.mesh.android.GatewayRequestBuild.Invalid).reason}")
                    return@launch
                }
                if (bridge.active) {
                    // The mesh leg: the request floods to the gateway node; the QUOTE
                    // returns through [bridge.incoming] (parsed there).
                    // The flood is a SYNCHRONOUS TCP write (BridgeMeshTransport.broadcast
                    // -> SimBridgeFrames.writeFrame): run 46798022025's on-device stack
                    // named NetworkOnMainThreadException EXACTLY on this chain
                    // (request$1.invokeSuspend -> MeshBridgeChannel.send -> originate ->
                    // broadcast -> writeFrame) - the Ktor legs before it were fine, so
                    // only the write leaves the main thread; the QUOTE still returns
                    // asynchronously through [bridge.incoming].
                    val sent = withContext(Dispatchers.IO) { bridge.send(build.envelopeBytes) }
                    if (!sent) {
                        meshRide.onRequestFailed("mesh_send_failed")
                    }
                    return@launch
                }
                when (val result = gateway.forward(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), build.envelopeBytes)) {
                    is MeshGatewayResult.Quote -> {
                        val parsed = codec.parseQuote(
                            java.util.Base64.getDecoder().decode(result.envelopeBase64),
                            sealing,
                            backend.signingKeyRaw,
                        )
                        if (parsed is com.ridehailing.mesh.android.QuoteParse.Ok) {
                            lastQuote = parsed.quote
                            meshRide.onQuoteReceived(
                                rideType = estimate?.rideType ?: payload.rideType,
                                currency = parsed.quote.currency,
                                amount = parsed.quote.amountMinor / 100.0,
                                estimateLow = estimate?.lowTotal ?: 0.0,
                                estimateHigh = estimate?.highTotal ?: 0.0,
                                expiresAtMs = parsed.quote.validUntilEpochSec * 1000,
                            )
                        } else {
                            meshRide.onRequestFailed((parsed as com.ridehailing.mesh.android.QuoteParse.Invalid).reason)
                        }
                    }
                    is MeshGatewayResult.Accepted -> Unit // request left, no quote yet
                    is MeshGatewayResult.Rejected -> meshRide.onRequestFailed(result.reason)
                }
            } catch (e: com.ridehailing.core.data.network.ApiRequestException) {
                meshRide.onRequestFailed(e.error.code)
            } catch (e: Exception) {
                // The catch-all MUST name the failure (the r85 lesson one layer
                // deeper: 'gateway_unreachable' alone was undebuggable on CI -
                // the dump showed the reason but not WHICH leg threw). The class
                // + message ride the verbatim reason onto the screen (the test
                // probe prints it) and the stack goes to logcat (System.out -
                // the CI evidence grep window).
                println("[mesh] request transport failure: ${e.javaClass.name}: ${e.message}")
                e.printStackTrace()
                meshRide.onRequestFailed(
                    "gateway_unreachable:${e.javaClass.simpleName}:${e.message?.take(72) ?: "-"}",
                )
            }
        }
    }

    /**
     * GATE 5 accept leg: the rider confirms the quote. The QUOTE_ACCEPT
     * envelope rides the SAME channel the request used (bridge mesh leg or the
     * HTTPS gateway leg), and the backend answers with a TRIP_UPDATE (sealed to
     * the rider) - the trip is CONFIRMED and dispatch owns it.
     */
    fun accept() {
        viewModelScope.launch {
            val consented = runCatching { consent.consent.first().riderUseOfflineNetwork }.getOrDefault(false)
            if (!consented) {
                meshRide.onAcceptFailed("consent_required")
                return@launch
            }
            val quote = lastQuote ?: return@launch
            val session = rideSession ?: return@launch
            meshRide.onAcceptSent()
            try {
                val acceptPayload = MeshQuoteAcceptPayload(
                    riderId = session.riderId,
                    rideId = quote.rideId,
                    nonce = java.util.UUID.randomUUID().toString(),
                    createdAtSec = System.currentTimeMillis() / 1000,
                )
                val build = codec.buildQuoteAccept(
                    session.signing, session.sealing, session.backend,
                    acceptPayload, session.originId, session.epoch,
                )
                if (build !is com.ridehailing.mesh.android.GatewayRequestBuild.Ok) {
                    meshRide.onAcceptFailed("build_${(build as com.ridehailing.mesh.android.GatewayRequestBuild.Invalid).reason}")
                    return@launch
                }
                if (bridge.active) {
                    // Same main-thread hazard as request(): the flood write is
                    // synchronous TCP (NetworkOnMainThreadException on-device, run
                    // 46798022025) - the write runs on IO.
                    val sent = withContext(Dispatchers.IO) { bridge.send(build.envelopeBytes) }
                    if (!sent) {
                        meshRide.onAcceptFailed("mesh_send_failed")
                    }
                    return@launch
                }
                when (val result = gateway.forward(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), build.envelopeBytes)) {
                    is MeshGatewayResult.Quote -> {
                        val parsed = codec.parseTripUpdate(
                            java.util.Base64.getDecoder().decode(result.envelopeBase64),
                            session.sealing,
                            session.backend.signingKeyRaw,
                        )
                        if (parsed is com.ridehailing.mesh.android.TripUpdateParse.Ok) {
                            meshRide.onTripConfirmed(parsed.update.rideId)
                        } else {
                            meshRide.onAcceptFailed((parsed as com.ridehailing.mesh.android.TripUpdateParse.Invalid).reason)
                        }
                    }
                    is MeshGatewayResult.Accepted -> Unit // accept left, TRIP_UPDATE async
                    is MeshGatewayResult.Rejected -> meshRide.onAcceptFailed(result.reason)
                }
            } catch (e: com.ridehailing.core.data.network.ApiRequestException) {
                meshRide.onAcceptFailed(e.error.code)
            } catch (e: Exception) {
                println("[mesh] accept transport failure: ${e.javaClass.name}: ${e.message}")
                e.printStackTrace()
                meshRide.onAcceptFailed(
                    "gateway_unreachable:${e.javaClass.simpleName}:${e.message?.take(72) ?: "-"}",
                )
            }
        }
    }

    /** The booking inputs the card renders with (assigned by RiderMapScreen). */
    private var bookingPickup: com.ridehailing.core.map.BookingPlace? = null
    private var bookingDropoff: com.ridehailing.core.map.BookingPlace? = null
    private var bookingRideType: String? = null

    fun dismiss() {
        rideSession = null
        lastQuote = null
        meshRide.reset()
    }
}

/** Offline-ride surface for the rider map screen (below the booking card). */
@Composable
fun OfflineRideCard(
    pickup: BookingPlace?,
    dropoff: BookingPlace?,
    rideType: String?,
    viewModel: OfflineRideViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    LaunchedEffect(pickup, dropoff, rideType) {
        viewModel.estimate(pickup, dropoff, rideType)
    }
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.mesh_ride_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.mesh_ride_beacons, state.beaconsHeard),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { testTag = "mesh_beacon_count" },
                )
            }

            when (val ride = state.ride) {
                is OfflineRideState.Idle -> Text(
                    text = stringResource(R.string.mesh_ride_idle),
                    style = MaterialTheme.typography.bodySmall,
                )
                is OfflineRideState.EstimateReady -> {
                    Text(
                        text = stringResource(
                            R.string.mesh_ride_estimate,
                            ride.lowTotal, ride.highTotal, ride.currency,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.mesh_ride_not_final),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is OfflineRideState.RequestPending -> Text(
                    text = stringResource(R.string.mesh_ride_pending),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { testTag = "mesh_ride_pending" },
                )
                is OfflineRideState.QuoteReady -> {
                    val secondsLeft = QuoteCountdown.remainingSec(
                        ride.expiresAtMs, System.currentTimeMillis(),
                    )
                    Text(
                        text = stringResource(R.string.mesh_ride_quote, ride.amount, ride.currency),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.mesh_ride_quote_expiry, secondsLeft),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { testTag = "mesh_quote_countdown" },
                    )
                    // Difference note: what the final quote says about the estimate.
                    val bucket = QuoteDifference.bucket(ride.estimateLow, ride.estimateHigh, ride.amount)
                    Text(
                        text = stringResource(
                            when (bucket) {
                                QuoteDifference.Bucket.SAME -> R.string.mesh_ride_diff_same
                                QuoteDifference.Bucket.MINOR -> R.string.mesh_ride_diff_minor
                                QuoteDifference.Bucket.MAJOR -> R.string.mesh_ride_diff_major
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is OfflineRideState.QuoteExpired -> Text(
                    text = stringResource(R.string.mesh_ride_expired),
                    style = MaterialTheme.typography.bodyMedium,
                    // GATE 5 cell probe: the quote ARRIVED and the device clock sees
                    // its window as over (a skewed emulator renders this instead of
                    // the countdown) - the tag makes that state observable in tests.
                    modifier = Modifier.semantics { testTag = "mesh_ride_expired" },
                )
                is OfflineRideState.AcceptPending -> Text(
                    text = stringResource(R.string.mesh_ride_accepting),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { testTag = "mesh_ride_accepting" },
                )
                is OfflineRideState.TripConfirmed -> Text(
                    text = stringResource(R.string.mesh_ride_confirmed),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { testTag = "mesh_ride_confirmed" },
                )
                is OfflineRideState.Failed -> Text(
                    text = stringResource(R.string.mesh_ride_failed, ride.reason),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    // GATE 5 cell probe: the verbatim failure reason must be
                    // observable in tests (the r81/r84 runs failed BLIND because
                    // the r72 rewrite of this branch dropped the tag and a Failed
                    // state rendered the reset button with NO tagged node).
                    modifier = Modifier.semantics { testTag = "mesh_ride_failed" },
                )
            }

            // Status timeline - the offline lifecycle at a glance.
            Text(
                text = stringResource(
                    R.string.mesh_ride_timeline,
                    timelineLabel(state.ride),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (state.ride) {
                is OfflineRideState.EstimateReady, is OfflineRideState.Idle -> {
                    if (state.estimateError == "no_config") {
                        Text(
                            text = stringResource(R.string.mesh_ride_no_config),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = viewModel::request,
                        enabled = state.ride is OfflineRideState.EstimateReady,
                        modifier = Modifier.semantics { testTag = "mesh_ride_request" },
                    ) {
                        Text(stringResource(R.string.mesh_ride_request))
                    }
                }
                is OfflineRideState.QuoteReady -> {
                    // GATE 5 accept leg: confirm the quote - the QUOTE_ACCEPT rides
                    // the same channel the request used (mesh bridge or HTTPS leg).
                    OutlinedButton(
                        onClick = viewModel::accept,
                        modifier = Modifier.semantics { testTag = "mesh_ride_accept" },
                    ) {
                        Text(stringResource(R.string.mesh_ride_accept))
                    }
                    OutlinedButton(
                        onClick = viewModel::dismiss,
                        modifier = Modifier.semantics { testTag = "mesh_ride_reset" },
                    ) {
                        Text(stringResource(R.string.mesh_ride_reset))
                    }
                }
                is OfflineRideState.RequestPending, is OfflineRideState.AcceptPending,
                is OfflineRideState.QuoteExpired, is OfflineRideState.Failed -> {
                    OutlinedButton(
                        onClick = viewModel::dismiss,
                        modifier = Modifier.semantics { testTag = "mesh_ride_reset" },
                    ) {
                        Text(stringResource(R.string.mesh_ride_reset))
                    }
                }
                is OfflineRideState.TripConfirmed -> {
                    // Confirmed: dispatch owns the trip; no further local action.
                }
            }
        }
    }
}

private fun ByteArray.hexCompact(): String = joinToString("") { "%02x".format(it) }

private fun String.unhexCompact(): ByteArray {
    val out = ByteArray(length / 2)
    for (i in out.indices) out[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
    return out
}

/** Timeline step token for the current state (rendered with the step copy). */
private fun timelineLabel(ride: OfflineRideState): Int = when (ride) {
    is OfflineRideState.Idle -> R.string.mesh_ride_step_idle
    is OfflineRideState.EstimateReady -> R.string.mesh_ride_step_estimate
    is OfflineRideState.RequestPending -> R.string.mesh_ride_step_pending
    is OfflineRideState.QuoteReady -> R.string.mesh_ride_step_quote
    is OfflineRideState.AcceptPending -> R.string.mesh_ride_step_accepting
    is OfflineRideState.TripConfirmed -> R.string.mesh_ride_step_confirmed
    is OfflineRideState.QuoteExpired -> R.string.mesh_ride_step_expired
    is OfflineRideState.Failed -> R.string.mesh_ride_step_failed
}
