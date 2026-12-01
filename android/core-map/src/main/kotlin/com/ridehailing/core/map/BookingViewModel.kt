package com.ridehailing.core.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.db.RideEntity
import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.data.di.ClockMs
import com.ridehailing.core.data.network.ChatMessageDto
import com.ridehailing.core.data.network.DeviceCancellationConfig
import com.ridehailing.core.data.network.DeviceSchedulingConfig
import com.ridehailing.core.data.network.MyRatingDto
import com.ridehailing.core.data.network.ReportCategory
import com.ridehailing.core.data.network.RideTypeEstimateDto
import com.ridehailing.core.data.network.ScheduledRideDto
import com.ridehailing.core.data.rides.ChatFrame
import com.ridehailing.core.data.rides.ChatRepository
import com.ridehailing.core.data.rides.ChatSocket
import com.ridehailing.core.data.safety.SafetyRepository
import com.ridehailing.core.data.rides.EstimateOutcome
import com.ridehailing.core.data.rides.RideDraft
import com.ridehailing.core.data.rides.RideRepository
import com.ridehailing.core.data.rides.ScheduledRideRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A place the rider assigned to pickup/dropoff (from search results, recents or saved). */
data class BookingPlace(val name: String, val lat: Double, val lng: Double)

/** Which slot the next tapped place fills. */
enum class AssignTarget { PICKUP, DROPOFF }

/** One breakdown line - STABLE key, the composable renders the localized label. */
data class BreakdownLineUi(val key: String, val amountMajor: Double)

/** Normalized per-ride-type estimate (identical shape for online and offline sources). */
data class RideTypeEstimateUi(
    val rideType: String,
    val currency: String,
    val lowMajor: Double,
    val highMajor: Double,
    val surgeReason: String?,
    val totalMajor: Double,
    val minimumApplied: Boolean,
    val breakdown: List<BreakdownLineUi>,
)

/**
 * P8-1: which fee note the trip card shows next to the cancel confirm (pure, unit-tested
 * without Android; the composable maps the variant to a localized string):
 * - FreeWindow: REQUESTED inside freeCancelWindowSec from booking (fee-free).
 * - FeeApplies: outside the window or post-accept (ACCEPTED covers ARRIVED) - the
 *   configured cancel fee applies.
 * - RulesUnknown: bundle absent (no cancellation section cached) - honest generic text,
 *   never guessed numbers.
 */
sealed class CancelFeeNote {
    data class FreeWindow(val minutesLeft: Long) : CancelFeeNote()
    data object FeeApplies : CancelFeeNote()
    data object RulesUnknown : CancelFeeNote()
}

/**
 * Pure mapping from wire/offline estimates to UI rows (unit-tested without Android).
 * The PERMANENT disclaimer is rendered unconditionally by the composable (spec §pricing:
 * the estimate is never the final price), so it carries no state here.
 */
object BookingUiMapper {

    fun fromOnline(dto: RideTypeEstimateDto): RideTypeEstimateUi = RideTypeEstimateUi(
        rideType = dto.rideType,
        currency = dto.currency,
        lowMajor = dto.lowTotal,
        highMajor = dto.highTotal,
        surgeReason = dto.surgeReason,
        totalMajor = dto.breakdown.total,
        minimumApplied = dto.breakdown.minimumApplied,
        breakdown = listOf(
            BreakdownLineUi("base", dto.breakdown.base),
            BreakdownLineUi("distance", dto.breakdown.distanceCost),
            BreakdownLineUi("time", dto.breakdown.timeCost),
            BreakdownLineUi("booking_fee", dto.breakdown.bookingFee),
        ),
    )

    fun fromOffline(row: com.ridehailing.core.data.pricing.RideTypeEstimate): RideTypeEstimateUi =
        RideTypeEstimateUi(
            rideType = row.rideType,
            currency = row.currency,
            lowMajor = row.lowTotal,
            highMajor = row.highTotal,
            surgeReason = row.surgeReason,
            totalMajor = row.breakdown.total,
            minimumApplied = row.breakdown.minimumApplied,
            breakdown = listOf(
                BreakdownLineUi("base", row.breakdown.base),
                BreakdownLineUi("distance", row.breakdown.distanceCost),
                BreakdownLineUi("time", row.breakdown.timeCost),
                BreakdownLineUi("booking_fee", row.breakdown.bookingFee),
            ),
        )

    /** P8-1 fee note for the cancel confirm (bundle-driven; minutes rounded UP). */
    fun cancelFeeNote(
        config: DeviceCancellationConfig?,
        status: RideStatus?,
        bookedAtEpochSec: Long?,
        nowEpochSec: Long,
    ): CancelFeeNote = when {
        config == null -> CancelFeeNote.RulesUnknown
        status == RideStatus.REQUESTED && bookedAtEpochSec != null -> {
            val elapsedSec = (nowEpochSec - bookedAtEpochSec).coerceAtLeast(0)
            val leftSec = config.freeCancelWindowSec - elapsedSec
            if (leftSec > 0) {
                CancelFeeNote.FreeWindow(((leftSec + 59) / 60).coerceAtLeast(1))
            } else {
                CancelFeeNote.FeeApplies
            }
        }
        // Post-accept cancels (ACCEPTED/ARRIVED) have NO free window: fee always applies.
        else -> CancelFeeNote.FeeApplies
    }

    // ---- P8-2 code-point helpers (round-37 rule: ALL API length bounds count CODE
    // POINTS - a surrogate pair counts once - and the tip is an int64 minor amount) ----

    /** Code-point length of [raw] (surrogate pairs count ONCE, matching the server). */
    fun codePoints(raw: String): Int = raw.codePointCount(0, raw.length)

    /** Truncate to at most [max] CODE POINTS, never splitting a surrogate pair. */
    fun truncateCodePoints(raw: String, max: Int): String {
        if (codePoints(raw) <= max) return raw
        var i = 0
        var count = 0
        while (i < raw.length && count < max) {
            i += Character.charCount(Character.codePointAt(raw, i))
            count++
        }
        return raw.substring(0, i)
    }

    // ---- P8-5 live-trip comms helpers ----

    /**
     * Merge chat rows by SEQ (REST history + send acks + WS replay all overlap on the
     * same per-ride seq space) - distinct + seq-ascending, the transcript invariant.
     */
    fun mergeChat(
        existing: List<ChatMessageDto>,
        incoming: List<ChatMessageDto>,
    ): List<ChatMessageDto> =
        (existing + incoming).distinctBy { it.seq }.sortedBy { it.seq }

    /** The public PII-free snapshot link the share sheet shows (GET /v1/share/{token}). */
    fun shareUrl(baseUrl: String, token: String): String =
        baseUrl.trimEnd('/') + "/v1/share/" + token

    /** Tip entry parse: minor units as a non-negative integer; null = invalid entry. */
    fun parseTipMinor(raw: String): Long? =
        raw.trim().toLongOrNull()?.takeIf { it >= 0 }
}

data class BookingUiState(
    val pickup: BookingPlace? = null,
    val dropoff: BookingPlace? = null,
    val assigning: AssignTarget = AssignTarget.PICKUP,
    val estimates: List<RideTypeEstimateUi> = emptyList(),
    val selectedRideType: String? = null,
    /** True when the displayed estimate came from the on-device estimator (offline path). */
    val offlineEstimate: Boolean = false,
    val estimating: Boolean = false,
    val estimateError: String? = null,
    /** Live route measurement behind the estimate (route preview v1, km + minutes). */
    val routeDistanceKm: Double? = null,
    val routeDurationMin: Double? = null,
    val note: String = "",
    /** P7-6: optional promo code typed by the rider (server validates at booking). */
    val promoCode: String = "",
    val booking: Boolean = false,
    val bookingError: String? = null,
    /** Booking accepted locally but NOT yet acked by the backend (outbox pending). */
    val bookingOfflineQueued: Boolean = false,
    val bookedRideId: String? = null,
    val trip: TripUiState? = null,
    /** P8-4: the rider's active (non-terminal) trips, newest first. */
    val activeTrips: List<ActiveTripUi> = emptyList(),
    /** P8-1: cancellation section of the signed bundle (null = older bundle / offline). */
    val cancellation: DeviceCancellationConfig? = null,
    // ---- P8-3 scheduled rides (booking INTENTs; the dispatch poller owns them) ----
    /** Scheduling section of the bundle (null = older bundle / offline -> generic text). */
    val scheduling: DeviceSchedulingConfig? = null,
    /** "Schedule for later" toggle in the booking step. */
    val scheduleLater: Boolean = false,
    /** Minutes-from-now entry as TEXT (parsed on submit; server re-validates the window). */
    val scheduleMinutes: String = "",
    val schedulingBusy: Boolean = false,
    val scheduleError: String? = null,
    /** Upcoming intents (SCHEDULED + DISPATCHED/failed history), newest first. */
    val scheduledList: List<ScheduledRideDto> = emptyList(),
    /** Id of the intent currently in the inline reschedule edit, else null. */
    val editingScheduledId: String? = null,
    /** Reschedule minutes entry (same text parsing as the schedule step). */
    val editMinutes: String = "",
    val scheduledActionError: String? = null,
)

data class TripUiState(
    val rideId: String,
    val status: RideStatus? = null,
    val syncedToServer: Boolean = false,
    val fareMinor: Long? = null,
    val currency: String? = null,
    val quoteMode: String? = null,
    val validUntilEpochSec: Long? = null,
    val quoteExpired: Boolean = false,
    val cancelling: Boolean = false,
    val cancelError: String? = null,
    /** Local truth flipped to CANCELLED (server ack or local cancel). */
    val cancelled: Boolean = false,
    /** Booking time (epoch sec) - anchors the P8-1 free-cancel window note. */
    val bookedAtEpochSec: Long? = null,
    /** P8-1 reason step (shown ONLY when the bundle's rider catalog is non-empty). */
    val reasons: List<String> = emptyList(),
    val reasonStepOpen: Boolean = false,
    val selectedReason: String? = null,
    // ---- P8-2 rating step (COMPLETED rides only; ONE rating per rater per ride) ----
    val ratingStepOpen: Boolean = false,
    val ratingStars: Int = 0,
    val ratingComment: String = "",
    /** Tip entry as TEXT (minor units) - parsed on submit, empty = no tip. */
    val ratingTip: String = "",
    val ratingSubmitting: Boolean = false,
    val ratingError: String? = null,
    // ---- P8-2 report step (non-terminal + COMPLETED rides) ----
    val reportStepOpen: Boolean = false,
    val reportCategory: ReportCategory? = null,
    val reportDescription: String = "",
    val reportSubmitting: Boolean = false,
    val reportError: String? = null,
    /** The rider's own rating for THIS ride (read-only once submitted; null = unrated). */
    val myRating: MyRatingDto? = null,
    // ---- P8-5 live-trip comms (chat + pickup PIN + share) ----
    /** 6-digit pickup PIN (RIDER-ONLY ride-GET detail field; null = not resolved yet). */
    val pickupPin: String? = null,
    val chatOpen: Boolean = false,
    /** Persisted messages seq-ascending (REST history + send acks + WS live merged). */
    val chatMessages: List<ChatMessageDto> = emptyList(),
    /** Chat input as TEXT (500-code-point cap as the rider types). */
    val chatInput: String = "",
    /** True while the WS gateway is connected (honest live/reconnecting note). */
    val chatLive: Boolean = false,
    val chatSending: Boolean = false,
    val chatError: String? = null,
    /** Minted share token (idempotent server-side; null = not minted this session). */
    val shareToken: String? = null,
    /** The public PII-free snapshot link (built at mint time from the API base URL). */
    val shareUrl: String? = null,
    val shareBusy: Boolean = false,
    val shareError: String? = null,
    // ---- P8-6 safety (SOS + check-in; T-06 snapshot / B-04 honest notes) ----
    val safetyStepOpen: Boolean = false,
    /** First SOS tap arms the action; the SECOND tap (confirm) fires the request. */
    val sosConfirming: Boolean = false,
    /** Check-in note as TEXT (500-code-point cap as the rider types, server rule). */
    val checkinNote: String = "",
    val safetyBusy: Boolean = false,
    /** Verbatim server error ("code: message") or the typed auth_required one. */
    val safetyError: String? = null,
    /** Local outcome token: "sos" | "checkin_ok" | "checkin_alert" (UI maps to text). */
    val safetyNotice: String? = null,
)

/** P8-4: one row of the rider's active-trips list (the list is the trip selector). */
data class ActiveTripUi(
    val rideId: String,
    val status: RideStatus,
    val syncedToServer: Boolean,
    val pickupLabel: String,
    val dropoffLabel: String,
    val fareMinor: Long?,
    val currency: String?,
)

/**
 * Pure P8-4 mapping (unit-tested without Android): local rows -> active-trip rows.
 * The active set mirrors the SERVER's concurrent-trip count (RiderLimitsConfig:
 * REQUESTED/ACCEPTED/ARRIVED/IN_PROGRESS; ARRIVED collapses onto ACCEPTED via
 * statusFromServer) plus the local OFFERED dispatch state - terminal rides never
 * appear. Newest first is the DAO's ORDER BY; this mapper preserves it.
 */
object ActiveTripsMapper {

    fun isActive(status: RideStatus): Boolean = when (status) {
        RideStatus.REQUESTED,
        RideStatus.OFFERED,
        RideStatus.ACCEPTED,
        RideStatus.IN_PROGRESS,
        -> true
        RideStatus.COMPLETED,
        RideStatus.CANCELLED,
        -> false
    }

    fun rows(rides: List<RideEntity>): List<ActiveTripUi> =
        rides.filter { isActive(it.status) }.map { r ->
            ActiveTripUi(
                rideId = r.rideId,
                status = r.status,
                syncedToServer = r.serverId != null,
                pickupLabel = r.pickupLabel,
                dropoffLabel = r.dropoffLabel,
                fareMinor = r.fareMinor,
                currency = r.currency,
            )
        }
}

/**
 * P4-4 rider booking state machine (booking + trip in one VM: the trip screen is a
 * state of the same flow, no nav-arg plumbing). Flow: assign pickup -> assign dropoff
 * (tap search results / recents) -> estimate card (server-first, offline fallback) ->
 * ride-type chip -> book -> trip card (signed quote vs estimate, cancel REQUESTED-only).
 */
@HiltViewModel
class BookingViewModel @Inject constructor(
    private val rides: RideRepository,
    private val scheduledRides: ScheduledRideRepository,
    /** P8-5: chat send/history/share (REST) + the self-hosted WS gateway client. */
    private val chat: ChatRepository,
    private val chatSocket: ChatSocket,
    /** P8-6: emergency contacts CRUD + SOS + check-in (T-06 snapshot, B-04 surface). */
    private val safety: SafetyRepository,
    /** P8-5: the API base URL the public share link is built from. */
    @Named("apiBaseUrl") private val apiBaseUrl: String,
    @ClockMs private val clockMs: () -> Long,
) : ViewModel() {

    private val _state = MutableStateFlow(BookingUiState())
    val state: StateFlow<BookingUiState> = _state.asStateFlow()

    /** P8-4: the current trip observer - rebound (and the old one cancelled) by openTrip. */
    private var tripObserverJob: kotlinx.coroutines.Job? = null

    /** P8-5: the open trip's chat socket collector - rebound with the trip, cancelled on close. */
    private var chatSocketJob: kotlinx.coroutines.Job? = null

    /**
     * r49l: the REQUESTED-state server poll - the trip screen's WS-independent live
     * channel. Rebound with the trip, cancelled on close/rebind, self-terminating once
     * the status leaves REQUESTED/OFFERED.
     */
    private var requestedPollJob: kotlinx.coroutines.Job? = null

    init {
        // P8-3: the schedule UI needs the bundle's window section; the scheduled list
        // shows the rider's upcoming intents. Both best-effort (offline stays empty).
        refreshScheduled()
        // P8-4: live active-trips list (Room flow re-emits on every local write).
        observeActiveTrips()
        refreshActiveTrips()
    }

    /** P8-4: collect the local active-trip rows into the UI list. */
    private fun observeActiveTrips() {
        viewModelScope.launch {
            rides.activeTrips().collect { rows ->
                _state.update { it.copy(activeTrips = ActiveTripsMapper.rows(rows)) }
            }
        }
    }

    /**
     * P8-4: pull SERVER-side transitions (driver accept, completion, admin cancel)
     * into the local store - best-effort, never throws (offline keeps local rows).
     * Called on init, after a booking, after a cancel; UI refresh actions reuse it.
     */
    fun refreshActiveTrips() {
        viewModelScope.launch { rides.refreshHistory() }
    }

    // ------------------------- P8-4 multi-trip -------------------------

    /**
     * Bind one active trip into the trip screen (the list's "open" action). The
     * signed-quote fetch reuses the observeTrip flow: the fresh TripUiState
     * re-triggers the one-shot quote fetch once the row is synced.
     *
     * HONEST SCOPE (per the P8-4 note): ONE trip screen at a time - the trip screen
     * is a state of this VM (no nav-arg plumbing), so opening another trip rebinds
     * it; the active-trips list is one tap away (close-trip action).
     */
    fun openTrip(rideId: String) {
        if (_state.value.trip?.rideId == rideId) return
        chatSocketJob?.cancel() // P8-5: a different trip's socket must never leak in
        chatSocketJob = null
        requestedPollJob?.cancel() // r49l: the rebind owns its own poller
        requestedPollJob = null
        _state.update { it.copy(trip = TripUiState(rideId = rideId)) }
        observeTrip(rideId)
        loadCancellationConfig()
    }

    /** Leave the trip screen back to the booking card + active-trips list. */
    fun closeTrip() {
        chatSocketJob?.cancel()
        chatSocketJob = null
        requestedPollJob?.cancel() // r49l: no trip screen, no poll
        requestedPollJob = null
        _state.update { it.copy(trip = null) }
    }

    /** A place card (search result, recent, saved) was tapped. */
    fun onPlaceTapped(place: BookingPlace) {
        val target = _state.value.assigning
        _state.update {
            if (target == AssignTarget.PICKUP) {
                it.copy(pickup = place, assigning = AssignTarget.DROPOFF)
            } else {
                it.copy(dropoff = place, assigning = AssignTarget.PICKUP)
            }
        }
        if (_state.value.pickup != null && _state.value.dropoff != null) refreshEstimate()
    }

    fun setAssignTarget(target: AssignTarget) = _state.update { it.copy(assigning = target) }

    fun setNote(raw: String) = _state.update { it.copy(note = raw.take(240)) }

    /** P7-6: promo codes are uppercase A-Z0-9 3..24 - normalize as the rider types. */
    fun setPromo(raw: String) = _state.update { it.copy(promoCode = raw.uppercase().filter { c -> c.isLetterOrDigit() }.take(24)) }

    fun selectRideType(rideType: String) = _state.update { it.copy(selectedRideType = rideType) }

    fun clearEstimateError() = _state.update { it.copy(estimateError = null) }

    fun clearBookingError() = _state.update { it.copy(bookingError = null) }

    fun clearCancelError() = _state.update { it.copy(trip = it.trip?.copy(cancelError = null)) }

    /** Server-first estimate; ANY failure falls back to the on-device estimator. */
    fun refreshEstimate() {
        val pickup = _state.value.pickup ?: return
        val dropoff = _state.value.dropoff ?: return
        _state.update { it.copy(estimating = true, estimateError = null) }
        viewModelScope.launch {
            when (val out = rides.estimate(
                pickupLat = pickup.lat, pickupLon = pickup.lng,
                dropoffLat = dropoff.lat, dropoffLon = dropoff.lng,
                city = MapConfig.DEFAULT_CITY, rideType = null,
            )) {
                is EstimateOutcome.Online -> {
                    val rows = out.response.estimates.map(BookingUiMapper::fromOnline)
                    _state.update { s ->
                        s.copy(
                            estimating = false,
                            offlineEstimate = false,
                            estimates = rows,
                            routeDistanceKm = out.response.distanceMeters / 1000.0,
                            routeDurationMin = out.response.durationSeconds / 60.0,
                            selectedRideType = resolveSelection(s.selectedRideType, rows),
                        )
                    }
                }
                is EstimateOutcome.Offline -> {
                    val rows = out.result.estimates.map(BookingUiMapper::fromOffline)
                    _state.update { s ->
                        s.copy(
                            estimating = false,
                            offlineEstimate = true,
                            estimates = rows,
                            routeDistanceKm = out.result.distanceMeters / 1000.0,
                            routeDurationMin = out.result.durationSeconds / 60.0,
                            selectedRideType = resolveSelection(s.selectedRideType, rows),
                        )
                    }
                }
                is EstimateOutcome.Unavailable ->
                    _state.update { it.copy(estimating = false, estimateError = out.error) }
            }
        }
    }

    private fun resolveSelection(current: String?, rows: List<RideTypeEstimateUi>): String? =
        current?.takeIf { sel -> rows.any { it.rideType == sel } } ?: rows.firstOrNull()?.rideType

    /** BOOK: local truth first, outbox drain immediately; offline bookings queue. */
    fun book() {
        val pickup = _state.value.pickup ?: return
        val dropoff = _state.value.dropoff ?: return
        val rideType = _state.value.selectedRideType
            ?: _state.value.estimates.firstOrNull()?.rideType
            ?: return
        if (_state.value.booking) return
        _state.update { it.copy(booking = true, bookingError = null, bookingOfflineQueued = false) }
        viewModelScope.launch {
            try {
                val rideId = rides.book(
                    RideDraft(
                        pickupLabel = pickup.name, pickupLat = pickup.lat, pickupLng = pickup.lng,
                        dropoffLabel = dropoff.name, dropoffLat = dropoff.lat, dropoffLng = dropoff.lng,
                        city = MapConfig.DEFAULT_CITY, rideType = rideType,
                        note = _state.value.note.ifBlank { null },
                        promoCode = _state.value.promoCode.trim().takeIf { it.isNotEmpty() },
                    ),
                )
                val entity = rides.observe(rideId).first()
                _state.update {
                    it.copy(
                        booking = false,
                        bookedRideId = rideId,
                        bookingOfflineQueued = entity?.serverId == null,
                        trip = TripUiState(rideId = rideId),
                    )
                }
                observeTrip(rideId)
                loadCancellationConfig()
                // P8-4: the new trip must show up in the active list (server truth too).
                refreshActiveTrips()
            } catch (t: Throwable) {
                _state.update {
                    it.copy(booking = false, bookingError = t.message ?: "booking_failed")
                }
            }
        }
    }

    // ------------------------- P8-3 scheduled rides -------------------------

    /** The booking draft shared by book() and schedule() (same fields, same trims). */
    private fun draftOrNull(): RideDraft? {
        val s = _state.value
        val pickup = s.pickup ?: return null
        val dropoff = s.dropoff ?: return null
        val rideType = s.selectedRideType ?: s.estimates.firstOrNull()?.rideType ?: return null
        return RideDraft(
            pickupLabel = pickup.name, pickupLat = pickup.lat, pickupLng = pickup.lng,
            dropoffLabel = dropoff.name, dropoffLat = dropoff.lat, dropoffLng = dropoff.lng,
            city = MapConfig.DEFAULT_CITY, rideType = rideType,
            note = s.note.ifBlank { null },
            promoCode = s.promoCode.trim().takeIf { it.isNotEmpty() },
        )
    }

    /** "Schedule for later" chip in the booking step. */
    fun toggleScheduleLater() = _state.update {
        it.copy(scheduleLater = !it.scheduleLater, scheduleError = null)
    }

    /** Minutes-from-now entry (digits only; the server re-validates the window). */
    fun setScheduleMinutes(raw: String) = _state.update {
        it.copy(scheduleMinutes = raw.filter { c -> c.isDigit() }.take(5))
    }

    fun clearScheduleError() = _state.update { it.copy(scheduleError = null) }

    /**
     * SCHEDULE the current booking draft for later (online-only v1): target =
     * now + entered minutes; the SERVER re-validates against the admin scheduling
     * config and errors surface VERBATIM (scheduled_too_soon / scheduled_too_far /
     * unknown_city / booking_role_required...). Success refreshes the intent list.
     */
    fun schedule() {
        val draft = draftOrNull() ?: return
        val minutes = parseMinutes(_state.value.scheduleMinutes) ?: return
        if (_state.value.schedulingBusy) return
        _state.update { it.copy(schedulingBusy = true, scheduleError = null) }
        viewModelScope.launch {
            val result = scheduledRides.schedule(
                draft,
                clockMs() / 1000 + minutes * 60,
            )
            _state.update {
                when {
                    result.isSuccess -> it.copy(
                        schedulingBusy = false,
                        scheduleLater = false,
                        scheduleMinutes = "",
                    )
                    else -> it.copy(
                        schedulingBusy = false,
                        scheduleError = result.exceptionOrNull()?.message ?: "schedule_failed",
                    )
                }
            }
            refreshScheduled()
        }
    }

    /** Best-effort intent list + scheduling section refresh (offline stays as-is). */
    fun refreshScheduled() {
        viewModelScope.launch {
            val cfg = scheduledRides.schedulingConfig()
            _state.update { it.copy(scheduling = cfg ?: it.scheduling) }
            scheduledRides.list()
                .onSuccess { list -> _state.update { it.copy(scheduledList = list) } }
                .onFailure { t ->
                    // Auth required (signed out) is the quiet normal case - no banner.
                    if (t.message != "auth_required") {
                        _state.update { it.copy(scheduledActionError = t.message) }
                    }
                }
        }
    }

    /** Begin the inline reschedule edit on one intent row. */
    fun startReschedule(id: String) = _state.update { it.copy(editingScheduledId = id, editMinutes = "") }

    fun cancelReschedule() = _state.update { it.copy(editingScheduledId = null, editMinutes = "") }

    fun setEditMinutes(raw: String) = _state.update {
        it.copy(editMinutes = raw.filter { c -> c.isDigit() }.take(5))
    }

    /** Apply the inline reschedule: target = now + entered minutes (server re-checks). */
    fun applyReschedule() {
        val id = _state.value.editingScheduledId ?: return
        val minutes = parseMinutes(_state.value.editMinutes) ?: return
        _state.update { it.copy(editingScheduledId = null, editMinutes = "", scheduledActionError = null) }
        viewModelScope.launch {
            scheduledRides.reschedule(id, clockMs() / 1000 + minutes * 60)
                .onFailure { t ->
                    _state.update { it.copy(scheduledActionError = t.message ?: "reschedule_failed") }
                }
            refreshScheduled()
        }
    }

    /** Fee-free owner cancel BEFORE dispatch (nothing was ever held). */
    fun cancelScheduled(id: String) {
        _state.update { it.copy(scheduledActionError = null) }
        viewModelScope.launch {
            scheduledRides.cancel(id)
                .onFailure { t ->
                    _state.update { it.copy(scheduledActionError = t.message ?: "cancel_failed") }
                }
            refreshScheduled()
        }
    }

    /** Minutes text -> positive minutes (null = empty/zero: the button stays disabled). */
    private fun parseMinutes(raw: String): Long? = raw.trim().toLongOrNull()?.takeIf { it > 0 }

    /** Long-lived local-truth observation + one-shot signed-quote fetch once synced. */
    private fun observeTrip(rideId: String) {
        // P8-4: rebind-safe - the previous collector is cancelled so a stale ride's
        // row updates can never patch a DIFFERENT trip's screen.
        tripObserverJob?.cancel()
        startRequestedPoll(rideId)
        tripObserverJob = viewModelScope.launch {
            // P8-2: the ride detail (myRating) is fetched ONCE per completed transition.
            var myRatingFetched = false
            rides.observe(rideId).collect { entity ->
                if (entity == null) return@collect
                val syncedNow = entity.serverId != null && _state.value.trip?.quoteMode == null
                _state.update {
                    it.copy(
                        trip = (it.trip ?: TripUiState(rideId = rideId)).copy(
                            status = entity.status,
                            syncedToServer = entity.serverId != null,
                            fareMinor = entity.fareMinor,
                            currency = entity.currency,
                            cancelled = entity.status == RideStatus.CANCELLED,
                            bookedAtEpochSec = entity.createdAtMs / 1000,
                        ),
                    )
                }
                if (syncedNow) {
                    val remote = rides.remoteRide(rideId)
                    if (remote != null) {
                        val nowSec = clockMs() / 1000
                        _state.update {
                            it.copy(
                                trip = it.trip?.copy(
                                    quoteMode = remote.quote.mode,
                                    validUntilEpochSec = remote.quote.validUntilEpochSec,
                                    quoteExpired = nowSec >= remote.quote.validUntilEpochSec &&
                                        remote.status == "REQUESTED",
                                    // P8-5: the rider-only PIN rides the same detail fetch.
                                    pickupPin = remote.riderPickupPin,
                                ),
                            )
                        }
                    }
                }
                // P8-2: once COMPLETED, resolve myRating (additive ride-GET field) so the
                // trip card can show it read-only and hide the rate step when already rated.
                if (!myRatingFetched && entity.status == RideStatus.COMPLETED) {
                    myRatingFetched = true
                    loadMyRating(rideId)
                }
            }
        }
    }

    /** P8-2: best-effort myRating fetch from the ride detail (null = not rated yet). */
    private fun loadMyRating(rideId: String) {
        viewModelScope.launch {
            val mine = rides.remoteRide(rideId)?.myRating
            if (mine != null) {
                _state.update { it.copy(trip = it.trip?.copy(myRating = mine)) }
            }
        }
    }

    /**
     * r49l: while the bound trip waits for a driver (REQUESTED/OFFERED), the UI's ONLY
     * live channel for the accept is the WS - a missed ride.accepted event left the
     * trip card stuck on "Requested - waiting for a driver" FOREVER (run 46495101941,
     * ChatShareInstrumentedTest: the driver's REST accept succeeded, the rider's card
     * never flipped, the chat step starved). Poll the server history every 5s while
     * the trip is non-terminal-pre-accept: refreshHistory writes the server truth
     * through to Room, the observe flow re-emits, the card flips to Accepted and the
     * chat/share/safety rows land. Best-effort (offline stays silent, never throws);
     * self-terminates on status transition, trip close or rebind.
     */
    private fun startRequestedPoll(rideId: String) {
        requestedPollJob?.cancel()
        requestedPollJob = viewModelScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(5_000)
                val trip = _state.value.trip
                if (trip == null || trip.rideId != rideId) return@launch
                // null status = the local row has not landed yet (offline queue) - keep
                // polling; REQUESTED/OFFERED = waiting for the driver; anything else
                // (ACCEPTED/ARRIVED/IN_PROGRESS/COMPLETED/CANCELLED) stops the poll.
                val status = trip.status
                if (status != null && status != RideStatus.REQUESTED && status != RideStatus.OFFERED) {
                    return@launch
                }
                runCatching { rides.refreshHistory() }
            }
        }
    }

    /**
     * P8-1: load the cancellation section once per trip (WalletRepository pattern,
     * best-effort - never throws). The rider reason catalog lives in the bundle; until
     * it arrives the cancel flow falls back to the plain no-body cancel.
     */
    private fun loadCancellationConfig() {
        if (_state.value.cancellation != null) return
        viewModelScope.launch {
            val cfg = rides.cancellationConfig()
            _state.update {
                it.copy(
                    cancellation = cfg,
                    trip = it.trip?.copy(reasons = cfg?.riderReasons ?: emptyList()),
                )
            }
        }
    }

    /** Cancel button tapped: catalog step when configured, plain cancel otherwise. */
    fun cancelTapped() {
        if (_state.value.trip?.cancelling == true) return
        val trip = _state.value.trip ?: return
        if (trip.reasonStepOpen) return
        if (trip.reasons.isNotEmpty()) {
            _state.update {
                it.copy(trip = it.trip?.copy(reasonStepOpen = true, selectedReason = null))
            }
        } else if (_state.value.cancellation == null) {
            // Catalog not loaded yet (fresh trip / offline): fetch best-effort, then decide.
            viewModelScope.launch {
                val cfg = rides.cancellationConfig()
                _state.update {
                    it.copy(
                        cancellation = cfg,
                        trip = it.trip?.copy(reasons = cfg?.riderReasons ?: emptyList()),
                    )
                }
                decideCancel(cfg?.riderReasons ?: emptyList())
            }
        } else {
            cancelTrip()
        }
    }

    private fun decideCancel(reasons: List<String>) {
        if (_state.value.trip?.cancelling == true) return
        if (reasons.isNotEmpty()) {
            _state.update {
                it.copy(trip = it.trip?.copy(reasonStepOpen = true, selectedReason = null))
            }
        } else {
            cancelTrip()
        }
    }

    fun selectCancelReason(reason: String) =
        _state.update { it.copy(trip = it.trip?.copy(selectedReason = reason)) }

    fun dismissCancelStep() =
        _state.update { it.copy(trip = it.trip?.copy(reasonStepOpen = false, selectedReason = null)) }

    /** Confirm from the reason step: the picked catalog reason rides the body. */
    fun confirmCancelStep() {
        val reason = _state.value.trip?.selectedReason ?: return
        cancelTrip(reason)
    }

    /**
     * Cancel is online-only v1 (server owns the fee rules). P8-1: the catalog reason
     * (when configured and picked) rides the optional body; empty-catalog cancels send
     * no body. Errors surface VERBATIM (cancel_not_allowed, cancel_reason_not_allowed,
     * cancel_reason_too_long).
     */
    fun cancelTrip(reason: String? = null) {
        val rideId = _state.value.trip?.rideId ?: return
        if (_state.value.trip?.cancelling == true) return
        _state.update {
            it.copy(
                trip = it.trip?.copy(
                    cancelling = true,
                    cancelError = null,
                    reasonStepOpen = false,
                ),
            )
        }
        viewModelScope.launch {
            rides.cancel(rideId, reason)
                .onFailure { t ->
                    _state.update {
                        it.copy(
                            trip = it.trip?.copy(
                                cancelling = false,
                                cancelError = t.message ?: "cancel_failed",
                            ),
                        )
                    }
                }
            // On success the local-truth flow flips status -> CANCELLED (cancelled flag).
            // P8-4: sync server transitions so the active list drops the row either way.
            refreshActiveTrips()
        }
    }

    // ---- P8-2 rating step (COMPLETED rides; ONE rating per rater per ride) ----

    fun openRatingStep() =
        _state.update {
            it.copy(
                trip = it.trip?.copy(
                    ratingStepOpen = true,
                    ratingError = null,
                    reportStepOpen = false,
                ),
            )
        }

    fun dismissRatingStep() =
        _state.update { it.copy(trip = it.trip?.copy(ratingStepOpen = false, ratingError = null)) }

    fun setRatingStars(stars: Int) =
        _state.update { it.copy(trip = it.trip?.copy(ratingStars = stars.coerceIn(1, 5))) }

    /** Comment capped at 200 CODE POINTS as the rider types (server round-37 bound). */
    fun setRatingComment(raw: String) =
        _state.update {
            it.copy(trip = it.trip?.copy(ratingComment = BookingUiMapper.truncateCodePoints(raw, 200)))
        }

    /** Tip entry (minor units) kept as typed text; parsed on submit. */
    fun setRatingTip(raw: String) =
        _state.update { it.copy(trip = it.trip?.copy(ratingTip = raw.trim())) }

    /**
     * SUBMIT the rating (tip optional, RIDER->DRIVER only - the driver app has no tip
     * field and sends 0). A non-empty but unparseable tip surfaces the documented
     * invalid_tip code client-side; server refusals render VERBATIM
     * (already_rated / rating_not_allowed / invalid_stars / comment_too_long).
     */
    fun submitRating() {
        val trip = _state.value.trip ?: return
        if (trip.ratingSubmitting || trip.ratingStars !in 1..5) return
        val tipMinor = if (trip.ratingTip.isBlank()) {
            0L
        } else {
            BookingUiMapper.parseTipMinor(trip.ratingTip) ?: run {
                _state.update { it.copy(trip = it.trip?.copy(ratingError = "invalid_tip")) }
                return
            }
        }
        _state.update {
            it.copy(trip = it.trip?.copy(ratingSubmitting = true, ratingError = null))
        }
        viewModelScope.launch {
            rides.rateRide(
                rideId = trip.rideId,
                stars = trip.ratingStars,
                comment = trip.ratingComment.trim().takeIf { it.isNotEmpty() },
                tipMinor = tipMinor,
            ).onSuccess {
                // Honest round-trip: show exactly what was stored, read-only.
                _state.update {
                    it.copy(
                        trip = it.trip?.copy(
                            ratingSubmitting = false,
                            ratingStepOpen = false,
                            ratingError = null,
                            myRating = MyRatingDto(
                                stars = trip.ratingStars,
                                comment = trip.ratingComment.trim().takeIf { c -> c.isNotEmpty() },
                                tipMinor = tipMinor,
                            ),
                        ),
                    )
                }
            }.onFailure { t ->
                _state.update {
                    it.copy(
                        trip = it.trip?.copy(
                            ratingSubmitting = false,
                            ratingError = t.message ?: "rating_failed",
                        ),
                    )
                }
            }
        }
    }

    // ---- P8-2 report step (non-terminal + COMPLETED rides) ----

    fun openReportStep() =
        _state.update {
            it.copy(
                trip = it.trip?.copy(
                    reportStepOpen = true,
                    reportError = null,
                    ratingStepOpen = false,
                ),
            )
        }

    fun dismissReportStep() =
        _state.update { it.copy(trip = it.trip?.copy(reportStepOpen = false, reportError = null)) }

    fun setReportCategory(category: ReportCategory) =
        _state.update { it.copy(trip = it.trip?.copy(reportCategory = category)) }

    /** Description capped at 500 CODE POINTS as the rider types (server round-37 bound). */
    fun setReportDescription(raw: String) =
        _state.update {
            it.copy(trip = it.trip?.copy(reportDescription = BookingUiMapper.truncateCodePoints(raw, 500)))
        }

    /** SUBMIT the report (category + description REQUIRED; errors VERBATIM). */
    fun submitReport() {
        val trip = _state.value.trip ?: return
        if (trip.reportSubmitting || trip.reportCategory == null || trip.reportDescription.isBlank()) return
        _state.update {
            it.copy(trip = it.trip?.copy(reportSubmitting = true, reportError = null))
        }
        viewModelScope.launch {
            rides.reportRide(
                rideId = trip.rideId,
                category = trip.reportCategory!!,
                description = trip.reportDescription,
            ).onSuccess { report ->
                // The report landed OPEN in the admin support queue (ReportDto.status).
                _state.update {
                    it.copy(
                        trip = it.trip?.copy(
                            reportSubmitting = false,
                            reportStepOpen = false,
                            reportError = null,
                            reportDescription = "",
                            reportCategory = null,
                        ),
                    )
                }
                if (report.status != "OPEN") {
                    _state.update { it.copy(trip = it.trip?.copy(reportError = report.status)) }
                }
            }.onFailure { t ->
                _state.update {
                    it.copy(
                        trip = it.trip?.copy(
                            reportSubmitting = false,
                            reportError = t.message ?: "report_failed",
                        ),
                    )
                }
            }
        }
    }

    // ---- P8-5 live-trip comms: chat (WS live read + REST send), pickup PIN, share ----

    /** Chat step opened: seed history, best-effort load the rider-only PIN, go live. */
    fun openChat() {
        val trip = _state.value.trip ?: return
        if (trip.chatOpen) return
        _state.update { it.copy(trip = it.trip?.copy(chatOpen = true, chatError = null)) }
        if (trip.pickupPin == null && trip.syncedToServer) loadPickupPin(trip.rideId)
        loadTranscript(trip.rideId)
        startChatSocket(trip.rideId)
    }

    /** Chat step closed: the socket goes down with it (reopened = reconnect + replay). */
    fun closeChat() {
        chatSocketJob?.cancel()
        chatSocketJob = null
        _state.update { it.copy(trip = it.trip?.copy(chatOpen = false, chatLive = false)) }
    }

    /** Input capped at 500 CODE POINTS as the rider types (server round-42 bound). */
    fun setChatInput(raw: String) =
        _state.update {
            it.copy(trip = it.trip?.copy(chatInput = BookingUiMapper.truncateCodePoints(raw, 500)))
        }

    /**
     * SEND via REST (the server owns seq assignment + persistence and answers the
     * canonical message; the WS push of the same seq is absorbed by the merge).
     * Errors VERBATIM (chat_not_allowed / chat_empty / chat_too_long / not_your_ride).
     */
    fun sendChat() {
        val trip = _state.value.trip ?: return
        val body = trip.chatInput.trim()
        if (body.isEmpty() || trip.chatSending) return
        _state.update { it.copy(trip = it.trip?.copy(chatSending = true, chatError = null)) }
        viewModelScope.launch {
            chat.send(trip.rideId, body)
                .onSuccess { msg ->
                    _state.update { s ->
                        s.copy(
                            trip = s.trip?.copy(
                                chatSending = false,
                                chatInput = "",
                                chatMessages = BookingUiMapper.mergeChat(
                                    s.trip?.chatMessages ?: emptyList(),
                                    listOf(msg),
                                ),
                            ),
                        )
                    }
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(
                            trip = it.trip?.copy(
                                chatSending = false,
                                chatError = t.message ?: "chat_send_failed",
                            ),
                        )
                    }
                }
        }
    }

    /** SHARE mint (idempotent): the token becomes the public PII-free snapshot link. */
    fun mintShare() {
        val trip = _state.value.trip ?: return
        if (trip.shareBusy) return
        _state.update { it.copy(trip = it.trip?.copy(shareBusy = true, shareError = null)) }
        viewModelScope.launch {
            chat.mintShare(trip.rideId)
                .onSuccess { minted ->
                    _state.update {
                        it.copy(
                            trip = it.trip?.copy(
                                shareBusy = false,
                                shareToken = minted.shareToken,
                                shareUrl = BookingUiMapper.shareUrl(apiBaseUrl, minted.shareToken),
                            ),
                        )
                    }
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(
                            trip = it.trip?.copy(
                                shareBusy = false,
                                shareError = t.message ?: "share_failed",
                            ),
                        )
                    }
                }
        }
    }

    /** P8-5: best-effort rider-only PIN fetch (null keeps the PIN row hidden). */
    private fun loadPickupPin(rideId: String) {
        viewModelScope.launch {
            val pin = rides.remoteRide(rideId)?.riderPickupPin
            if (pin != null) {
                _state.update { it.copy(trip = it.trip?.copy(pickupPin = pin)) }
            }
        }
    }

    private fun loadTranscript(rideId: String) {
        viewModelScope.launch {
            chat.transcript(rideId)
                .onSuccess { t ->
                    _state.update { s ->
                        s.copy(
                            trip = s.trip?.copy(
                                chatMessages = BookingUiMapper.mergeChat(
                                    s.trip?.chatMessages ?: emptyList(),
                                    t.messages,
                                ),
                            ),
                        )
                    }
                }
        }
    }

    /**
     * LIVE read path: the self-hosted WS gateway (after=lastSeq; replay is exact).
     * One connection per open chat; on a drop the flow completes and this loop
     * reconnects after a short backoff - persistence is truth, the seq merge keeps
     * one copy, and the UI shows an honest reconnecting note while offline.
     */
    private fun startChatSocket(rideId: String) {
        chatSocketJob?.cancel()
        chatSocketJob = viewModelScope.launch {
            val serverId = chat.resolveServerId(rideId)
            while (isActive) {
                chatSocket.frames(serverId, after = lastChatSeq()).collect { frame ->
                    if (frame is ChatFrame.Message) {
                        _state.update { s ->
                            s.copy(
                                trip = s.trip?.copy(
                                    chatLive = true,
                                    chatMessages = BookingUiMapper.mergeChat(
                                        s.trip?.chatMessages ?: emptyList(),
                                        listOf(frame.message),
                                    ),
                                ),
                            )
                        }
                    }
                }
                _state.update { it.copy(trip = it.trip?.copy(chatLive = false)) }
                if (!isActive) return@launch
                delay(3_000)
            }
        }
    }

    private fun lastChatSeq(): Long =
        _state.value.trip?.chatMessages?.maxOfOrNull { it.seq } ?: 0L

    // ---- P8-6 safety: SOS (double-tap confirm) + check-in (I-am-OK vs alert) ----

    fun openSafety() = _state.update {
        it.copy(trip = it.trip?.copy(safetyStepOpen = true, sosConfirming = false, safetyError = null, safetyNotice = null))
    }

    fun closeSafety() = _state.update {
        it.copy(trip = it.trip?.copy(safetyStepOpen = false, sosConfirming = false))
    }

    /** First tap ARMS the SOS (no request yet - the confirm step prevents pocket taps). */
    fun armSos() = _state.update {
        it.copy(trip = it.trip?.copy(sosConfirming = true, safetyError = null, safetyNotice = null))
    }

    fun disarmSos() = _state.update {
        it.copy(trip = it.trip?.copy(sosConfirming = false))
    }

    /** Check-in note capped at 500 CODE POINTS as the rider types (server round rule). */
    fun setCheckinNote(raw: String) = _state.update {
        it.copy(trip = it.trip?.copy(checkinNote = BookingUiMapper.truncateCodePoints(raw, 500)))
    }

    /**
     * CONFIRMED SOS (second tap): 201 opens the incident with the contacts snapshot
     * baked in server-side (T-06). Errors VERBATIM (sos_not_allowed / not_your_ride /
     * ride_not_found). B-04: nothing is texted - the admin queue + snapshot is the
     * notify surface, and the UI says so.
     */
    fun confirmSos() {
        val trip = _state.value.trip ?: return
        if (trip.safetyBusy || !trip.sosConfirming) return
        _state.update { it.copy(trip = it.trip?.copy(safetyBusy = true, safetyError = null, safetyNotice = null)) }
        viewModelScope.launch {
            safety.sos(trip.rideId)
                .onSuccess {
                    _state.update {
                        it.copy(trip = it.trip?.copy(safetyBusy = false, sosConfirming = false, safetyNotice = "sos"))
                    }
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(trip = it.trip?.copy(safetyBusy = false, safetyError = t.message ?: "sos_failed"))
                    }
                }
        }
    }

    /**
     * Check-in fork: ok=true -> 200 with NO incident (all-well); ok=false -> 201 with
     * the opened CHECKIN_ALERT. The optional note rides along only when non-blank
     * (400 checkin_note_too_long beyond 500 cp - the input is already capped).
     */
    fun checkin(ok: Boolean) {
        val trip = _state.value.trip ?: return
        if (trip.safetyBusy) return
        _state.update { it.copy(trip = it.trip?.copy(safetyBusy = true, safetyError = null, safetyNotice = null)) }
        viewModelScope.launch {
            safety.checkin(trip.rideId, ok = ok, note = trip.checkinNote.trim().takeIf { it.isNotEmpty() })
                .onSuccess { incident ->
                    _state.update {
                        it.copy(
                            trip = it.trip?.copy(
                                safetyBusy = false,
                                checkinNote = "",
                                safetyNotice = if (incident == null) "checkin_ok" else "checkin_alert",
                            ),
                        )
                    }
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(trip = it.trip?.copy(safetyBusy = false, safetyError = t.message ?: "checkin_failed"))
                    }
                }
        }
    }
}
