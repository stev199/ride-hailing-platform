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
import com.ridehailing.core.data.pricing.FareEstimator
import com.ridehailing.core.data.pricing.OfflineEstimateOutcome
import com.ridehailing.mesh.android.MeshRideSource
import com.ridehailing.mesh.android.OfflineRideState
import com.ridehailing.mesh.android.QuoteCountdown
import com.ridehailing.mesh.android.QuoteDifference
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
) : ViewModel() {

    /** Raw beacon markers passthrough (RiderMapScreen converts offsets to LatLng). */
    val meshBeacons: StateFlow<List<com.ridehailing.mesh.android.NearbyDriverMarker>> = meshRide.beacons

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
    }

    /** On-device estimate from the cached signed bundle (works fully offline). */
    fun estimate(pickup: BookingPlace?, dropoff: BookingPlace?, rideType: String?) {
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

    /** Move the local timeline to pending; the mesh leg goes live at Stage 5. */
    fun request() = meshRide.onRequestSent()

    fun dismiss() = meshRide.reset()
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
                )
                is OfflineRideState.Failed -> Text(
                    text = stringResource(R.string.mesh_ride_failed, ride.reason),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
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
                is OfflineRideState.RequestPending, is OfflineRideState.QuoteReady,
                is OfflineRideState.QuoteExpired, is OfflineRideState.Failed -> {
                    OutlinedButton(
                        onClick = viewModel::dismiss,
                        modifier = Modifier.semantics { testTag = "mesh_ride_reset" },
                    ) {
                        Text(stringResource(R.string.mesh_ride_reset))
                    }
                }
            }
        }
    }
}

/** Timeline step token for the current state (rendered with the step copy). */
private fun timelineLabel(ride: OfflineRideState): Int = when (ride) {
    is OfflineRideState.Idle -> R.string.mesh_ride_step_idle
    is OfflineRideState.EstimateReady -> R.string.mesh_ride_step_estimate
    is OfflineRideState.RequestPending -> R.string.mesh_ride_step_pending
    is OfflineRideState.QuoteReady -> R.string.mesh_ride_step_quote
    is OfflineRideState.QuoteExpired -> R.string.mesh_ride_step_expired
    is OfflineRideState.Failed -> R.string.mesh_ride_step_failed
}
