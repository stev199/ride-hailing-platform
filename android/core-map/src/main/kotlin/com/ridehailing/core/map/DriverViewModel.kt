package com.ridehailing.core.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.DeviceCancellationConfig
import com.ridehailing.core.data.network.DriverRideDto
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
