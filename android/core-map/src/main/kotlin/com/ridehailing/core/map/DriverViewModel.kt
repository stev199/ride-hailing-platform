package com.ridehailing.core.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.DeviceCancellationConfig
import com.ridehailing.core.data.network.DriverRideDto
import com.ridehailing.core.data.network.MyRatingDto
import com.ridehailing.core.data.rides.DriverAction
import com.ridehailing.core.data.rides.DriverRepository
import com.ridehailing.core.data.rides.RideRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class DriverUiState(
    val online: Boolean = false,
    val dutySyncing: Boolean = false,
    /** VERBATIM server error on the duty toggle (driver_role_required, invalid_coordinates, ...). */
    val dutyError: String? = null,
    val offers: List<DriverRideDto> = emptyList(),
    val offersError: String? = null,
    /** The driver's live trip (latest non-terminal assigned ride) - null when idle. */
    val activeRide: DriverRideDto? = null,
    val acting: Boolean = false,
    val actionError: String? = null,
    /** P8-1 cancel reason step: bundle catalog + picked reason (REQUIRED when non-empty). */
    val cancelReasons: List<String> = emptyList(),
    val cancelStepOpen: Boolean = false,
    val selectedCancelReason: String? = null,
    // ---- P8-2 rate-the-rider step (COMPLETED rides; NO tip field - the server
    // refuses driver tips with 400 invalid_tip, so the app never sends one) ----
    val ratingStepOpen: Boolean = false,
    val ratingStars: Int = 0,
    val ratingComment: String = "",
    val ratingSubmitting: Boolean = false,
    val ratingError: String? = null,
    /** The driver's own rating for the completed ride (read-only; keyed by ride id). */
    val ratedRideId: String? = null,
    val myRating: MyRatingDto? = null,
)

/**
 * P5 driver flow state machine: duty toggle (server-backed truth) -> dispatch board
 * polling (closest first) -> single-winner accept -> trip actions
 * (ARRIVED -> IN_PROGRESS -> COMPLETED). HONEST SCOPE v1: the duty position is the map
 * center constant (MapConfig.DEFAULT_CENTER) - real GPS fixes land with the location
 * permission work; the backend stores whatever position the app sends.
 */
@HiltViewModel
class DriverViewModel @Inject constructor(
    private val driver: DriverRepository,
    /** P8-1: the cancellation section (driver reason catalog) lives in the shared bundle. */
    private val rides: RideRepository,
    auth: AuthRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(DriverUiState())
    val state: StateFlow<DriverUiState> = _state.asStateFlow()

    /** Best-effort cached cancellation section (null until a bundle is parsed once). */
    private var cancelConfig: DeviceCancellationConfig? = null

    /** Signed-in visibility for the duty card (drivers must log in before going online). */
    val signedIn: StateFlow<Boolean> = auth.sessionFlow
        .map { it?.accessToken != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private var pollJob: Job? = null

    fun toggleDuty(online: Boolean) {
        if (_state.value.dutySyncing) return
        _state.update { it.copy(dutySyncing = true, dutyError = null) }
        viewModelScope.launch {
            val result = driver.setDuty(online, MapConfig.DEFAULT_CENTER_LAT, MapConfig.DEFAULT_CENTER_LNG)
            result
                .onSuccess { duty ->
                    _state.update { it.copy(dutySyncing = false, online = duty.online, dutyError = null) }
                    if (duty.online) startPolling() else stopPolling()
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(dutySyncing = false, online = false, dutyError = t.message ?: "duty_failed")
                    }
                }
        }
    }

    fun accept(rideId: String) {
        if (_state.value.acting) return
        _state.update { it.copy(acting = true, actionError = null) }
        viewModelScope.launch {
            driver.accept(rideId)
                .onSuccess { ride ->
                    _state.update { it.copy(acting = false, activeRide = ride, offers = emptyList()) }
                }
                .onFailure { t ->
                    _state.update { it.copy(acting = false, actionError = t.message ?: "accept_failed") }
                }
        }
    }

    fun tripAction(action: DriverAction) {
        val ride = _state.value.activeRide ?: return
        if (_state.value.acting) return
        _state.update { it.copy(acting = true, actionError = null) }
        viewModelScope.launch {
            driver.tripAction(ride.id, action)
                .onSuccess { updated ->
                    _state.update { it.copy(acting = false, activeRide = updated) }
                    // P8-2: once the trip completes, resolve myRating so the rate step
                    // can honestly swap to the read-only view when already rated.
                    if (updated.status == "COMPLETED") loadMyRating(updated.id)
                }
                .onFailure { t ->
                    _state.update { it.copy(acting = false, actionError = t.message ?: "action_failed") }
                }
        }
    }

    /**
     * P8-1 cancel tapped: with a NON-EMPTY driver catalog the reason step opens (the
     * server REQUIRES a reason from drivers then); with an empty catalog (or before the
     * bundle is parsed once) the cancel sends no body - the server accepts it.
     */
    fun cancelTapped() {
        if (_state.value.acting) return
        if (_state.value.cancelStepOpen) return
        if (_state.value.cancelReasons.isNotEmpty()) {
            _state.update { it.copy(cancelStepOpen = true, selectedCancelReason = null) }
        } else {
            viewModelScope.launch {
                if (cancelConfig == null) cancelConfig = rides.cancellationConfig()
                val reasons = cancelConfig?.driverReasons ?: emptyList()
                _state.update { it.copy(cancelReasons = reasons) }
                if (reasons.isNotEmpty()) {
                    _state.update { it.copy(cancelStepOpen = true, selectedCancelReason = null) }
                } else {
                    cancelRide(null)
                }
            }
        }
    }

    fun selectCancelReason(reason: String) =
        _state.update { it.copy(selectedCancelReason = reason) }

    fun dismissCancelStep() =
        _state.update { it.copy(cancelStepOpen = false, selectedCancelReason = null) }

    /** Confirm from the reason step: the picked catalog reason rides the body. */
    fun confirmCancelStep() {
        val reason = _state.value.selectedCancelReason ?: return
        cancelRide(reason)
    }

    /**
     * P8-1 driver cancel via the SHARED route; errors VERBATIM (cancel_not_allowed,
     * cancel_reason_required, cancel_reason_not_allowed, cancel_reason_too_long).
     * On success the ack flips the ride terminal - the next poll clears the trip card.
     */
    fun cancelRide(reason: String?) {
        val ride = _state.value.activeRide ?: return
        if (_state.value.acting) return
        _state.update {
            it.copy(
                acting = true,
                actionError = null,
                cancelStepOpen = false,
                selectedCancelReason = null,
            )
        }
        viewModelScope.launch {
            driver.cancel(ride.id, reason)
                .onSuccess { updated -> _state.update { it.copy(acting = false, activeRide = updated) } }
                .onFailure { t ->
                    _state.update { it.copy(acting = false, actionError = t.message ?: "cancel_failed") }
                }
        }
    }

    fun clearDutyError() = _state.update { it.copy(dutyError = null) }
    fun clearActionError() = _state.update { it.copy(actionError = null) }
    fun clearOffersError() = _state.update { it.copy(offersError = null) }

    // ---- P8-2 rate-the-rider step (NO tip field: the server refuses driver tips) ----

    /** Rate tapped on a COMPLETED ride: opens the step and best-effort resolves myRating. */
    fun rateTapped() {
        val ride = _state.value.activeRide ?: return
        if (ride.status != "COMPLETED") return
        if (_state.value.ratingSubmitting) return
        _state.update {
            it.copy(
                ratingStepOpen = true,
                ratingError = null,
                ratedRideId = ride.id,
                myRating = if (_state.value.ratedRideId == ride.id) _state.value.myRating else null,
            )
        }
        loadMyRating(ride.id)
    }

    fun dismissRatingStep() =
        _state.update { it.copy(ratingStepOpen = false, ratingError = null) }

    fun setRatingStars(stars: Int) =
        _state.update { it.copy(ratingStars = stars.coerceIn(1, 5)) }

    /** Comment capped at 200 CODE POINTS as the driver types (server round-37 bound). */
    fun setRatingComment(raw: String) =
        _state.update { it.copy(ratingComment = BookingUiMapper.truncateCodePoints(raw, 200)) }

    /**
     * SUBMIT the rider rating with tipMinor = 0 (a driver tip is 400 invalid_tip
     * server-side - the honest client never sends one). Errors VERBATIM
     * (already_rated / rating_not_allowed / invalid_stars / comment_too_long).
     */
    fun submitRating() {
        val ride = _state.value.activeRide ?: return
        if (_state.value.ratingSubmitting || _state.value.ratingStars !in 1..5) return
        _state.update { it.copy(ratingSubmitting = true, ratingError = null) }
        val stars = _state.value.ratingStars
        val comment = _state.value.ratingComment.trim().takeIf { it.isNotEmpty() }
        viewModelScope.launch {
            rides.rateRide(rideId = ride.id, stars = stars, comment = comment, tipMinor = 0)
                .onSuccess { rating ->
                    _state.update {
                        it.copy(
                            ratingSubmitting = false,
                            ratingStepOpen = false,
                            ratingError = null,
                            ratedRideId = ride.id,
                            // Honest round-trip: exactly what was stored (tip stays 0).
                            myRating = MyRatingDto(
                                stars = rating.stars,
                                comment = rating.comment,
                                tipMinor = rating.tipMinor,
                            ),
                        )
                    }
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(ratingSubmitting = false, ratingError = t.message ?: "rating_failed")
                    }
                }
        }
    }

    /** P8-2: best-effort myRating fetch from the ride detail (null = not rated yet). */
    private fun loadMyRating(serverRideId: String) {
        viewModelScope.launch {
            val mine = rides.remoteRideByServerId(serverRideId)?.myRating
            if (mine != null) {
                _state.update { it.copy(ratedRideId = serverRideId, myRating = mine) }
            }
        }
    }

    /** Board + active trip poll while on duty (cheap GET pair every 5s). */
    private fun startPolling() {
        stopPolling()
        pollJob = viewModelScope.launch {
            while (isActive && _state.value.online) {
                refreshOnce()
                delay(5_000)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun refreshOnce() {
        driver.availableRides()
            .onSuccess { offers -> _state.update { it.copy(offers = offers, offersError = null) } }
            .onFailure { t ->
                // A single failed poll must NOT drop the duty state - show it, retry next tick.
                _state.update { it.copy(offersError = (t as? ApiRequestException)?.error?.code ?: t.message) }
            }
        driver.myRides()
            .onSuccess { mine ->
                val active = mine.firstOrNull {
                    it.status == "ACCEPTED" || it.status == "ARRIVED" || it.status == "IN_PROGRESS"
                }
                _state.update { it.copy(activeRide = active) }
            }
    }
}
