package com.ridehailing.core.map

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ridehailing.core.data.db.PlaceEntity
import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.data.network.MyRatingDto
import com.ridehailing.core.data.network.ReportCategory
import java.util.Locale

private fun money(major: Double, currency: String): String =
    String.format(Locale.US, "%.2f %s", major, currency)

private fun moneyMinor(minor: Long, currency: String): String =
    String.format(Locale.US, "%.2f %s", minor / 100.0, currency)

private fun rideTypeLabelRes(key: String): Int = when (key) {
    "standard" -> R.string.map_ride_standard
    "van" -> R.string.map_ride_van
    "lux" -> R.string.map_ride_lux
    else -> 0
}

@Composable
private fun breakdownLabel(key: String): String = when (key) {
    "base" -> stringResource(R.string.booking_breakdown_base)
    "distance" -> stringResource(R.string.booking_breakdown_distance)
    "time" -> stringResource(R.string.booking_breakdown_time)
    "booking_fee" -> stringResource(R.string.booking_breakdown_booking_fee)
    else -> key
}

/**
 * P4-4 rider booking card. PICKUP/DROP-OFF rows are tappable (they set the assign
 * target); tapping a SEARCH RESULT or RECENT row assigns it to the active target.
 * The estimate card shows the range + PERMANENT disclaimer (spec §pricing) + the fee
 * breakdown + route info; payment lists cash enabled and wallet/points disabled
 * (Phase 7). Server errors surface VERBATIM (B-04 policy).
 */
@Composable
fun BookingCard(
    state: BookingUiState,
    recents: List<PlaceEntity>,
    onPlace: (BookingPlace) -> Unit,
    onAssignTarget: (AssignTarget) -> Unit,
    onSelectRideType: (String) -> Unit,
    onNoteChange: (String) -> Unit,
    onPromoChange: (String) -> Unit,
    onBook: () -> Unit,
    onToggleSchedule: () -> Unit,
    onScheduleMinutes: (String) -> Unit,
    onSchedule: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        // Round-15l PRODUCT FIX: the map pane hosts this card in a non-scrolling
        // overlay Column, so a tall card (recents + estimate + note) overflowed the
        // pane's leftover height and the Book button measured 0x0 (bounds
        // (0,0,0,0) in the CI dump) - untappable for REAL users too. Scrolling the
        // card's interior gives every child unbounded max height so the button is
        // always laid out and reachable.
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.booking_title), style = MaterialTheme.typography.titleSmall)

            val pickupText = state.pickup?.let {
                stringResource(R.string.booking_pickup_label, it.name)
            } ?: stringResource(R.string.booking_pickup_empty)
            Text(
                text = pickupText,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onAssignTarget(AssignTarget.PICKUP) }
                    .semantics { testTag = "booking_pickup" },
            )
            val dropoffText = state.dropoff?.let {
                stringResource(R.string.booking_dropoff_label, it.name)
            } ?: stringResource(R.string.booking_dropoff_empty)
            Text(
                text = dropoffText,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onAssignTarget(AssignTarget.DROPOFF) }
                    .semantics { testTag = "booking_dropoff" },
            )
            Text(
                text = stringResource(
                    if (state.assigning == AssignTarget.PICKUP) {
                        R.string.booking_hint_pickup_next
                    } else {
                        R.string.booking_hint_dropoff_next
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "booking_assign_hint" },
            )

            if (recents.isNotEmpty()) {
                recents.take(3).forEach { place ->
                    Text(
                        text = place.name,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPlace(BookingPlace(place.name, place.lat, place.lng)) }
                            .semantics { testTag = "booking_recent_${place.placeId}" },
                    )
                }
            }

            if (state.estimating) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().semantics { testTag = "booking_estimating" },
                )
            }

            if (state.estimates.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.estimates.forEach { est ->
                        val res = rideTypeLabelRes(est.rideType)
                        FilterChip(
                            selected = state.selectedRideType == est.rideType,
                            onClick = { onSelectRideType(est.rideType) },
                            label = {
                                Text(if (res != 0) stringResource(res) else est.rideType)
                            },
                            modifier = Modifier.semantics { testTag = "booking_ride_${est.rideType}" },
                        )
                    }
                }

                val selected = state.estimates.firstOrNull { it.rideType == state.selectedRideType }
                    ?: state.estimates.first()
                Text(
                    text = stringResource(
                        R.string.booking_estimate_range,
                        money(selected.lowMajor, selected.currency),
                        money(selected.highMajor, selected.currency),
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { testTag = "booking_estimate_range" },
                )
                if (state.routeDistanceKm != null && state.routeDurationMin != null) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "%.1f km · %.0f min",
                            state.routeDistanceKm,
                            state.routeDurationMin,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "booking_route_info" },
                    )
                }
                Column(
                    modifier = Modifier.semantics { testTag = "booking_breakdown" },
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    selected.breakdown.forEach { line ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = breakdownLabel(line.key),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = money(line.amountMajor, selected.currency),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (selected.minimumApplied) {
                        Text(
                            text = stringResource(R.string.booking_breakdown_minimum),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    HorizontalDivider()
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = stringResource(R.string.booking_breakdown_total),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = money(selected.totalMajor, selected.currency),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                // PERMANENT rider-facing disclaimer (spec §pricing) - never conditional.
                Text(
                    text = stringResource(R.string.booking_disclaimer),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "booking_disclaimer" },
                )
                if (state.offlineEstimate) {
                    Text(
                        text = stringResource(R.string.booking_offline_badge),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.semantics { testTag = "booking_offline_badge" },
                    )
                }
            }

            if (state.estimateError != null) {
                Text(
                    text = stringResource(R.string.booking_estimate_error, state.estimateError),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "booking_estimate_error" },
                )
            }

            Text(
                text = stringResource(R.string.booking_payment_cash),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "booking_payment_cash" },
            )
            Text(
                text = stringResource(R.string.booking_wallet_disabled),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "booking_wallet_disabled" },
            )

            TextField(
                value = state.note,
                onValueChange = onNoteChange,
                singleLine = true,
                placeholder = { Text(stringResource(R.string.booking_note_hint)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "booking_note" },
            )

            // P7-6: optional promo code - the server validates and discounts the charge
            // (unknown/inactive/expired/limit codes surface verbatim in bookingError).
            TextField(
                value = state.promoCode,
                onValueChange = onPromoChange,
                singleLine = true,
                placeholder = { Text(stringResource(R.string.booking_promo_hint)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "booking_promo" },
            )

            // P8-3: "schedule for later" - a booking INTENT for a future pickup (no
            // quote, no hold: the dispatch poller materializes the real ride inside
            // the admin-configured lead window). Minutes-from-now entry, honest note
            // with the bundle's window when known, server errors VERBATIM.
            FilterChip(
                selected = state.scheduleLater,
                onClick = onToggleSchedule,
                label = { Text(stringResource(R.string.booking_schedule_later)) },
                modifier = Modifier.semantics { testTag = "booking_schedule_later" },
            )
            if (state.scheduleLater) {
                val sched = state.scheduling
                TextField(
                    value = state.scheduleMinutes,
                    onValueChange = onScheduleMinutes,
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.booking_schedule_minutes_hint)) },
                    modifier = Modifier.fillMaxWidth().semantics { testTag = "booking_schedule_minutes" },
                )
                Text(
                    text = if (sched != null) {
                        stringResource(
                            R.string.booking_schedule_note_window,
                            sched.minLeadTimeSec / 60,
                            sched.maxHorizonDays,
                            sched.dispatchLeadTimeSec / 60,
                        )
                    } else {
                        stringResource(R.string.booking_schedule_note_generic)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "booking_schedule_note" },
                )
                Button(
                    onClick = onSchedule,
                    enabled = state.pickup != null && state.dropoff != null &&
                        state.selectedRideType != null && !state.schedulingBusy &&
                        (state.scheduleMinutes.toLongOrNull() ?: 0L) > 0,
                    modifier = Modifier.semantics { testTag = "booking_schedule" },
                ) {
                    Text(stringResource(R.string.booking_schedule))
                }
                if (state.scheduleError != null) {
                    Text(
                        text = stringResource(R.string.booking_schedule_error, state.scheduleError),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "booking_schedule_error" },
                    )
                }
            }

            Button(
                onClick = onBook,
                enabled = state.pickup != null && state.dropoff != null &&
                    state.selectedRideType != null && !state.booking,
                modifier = Modifier.semantics { testTag = "booking_book" },
            ) {
                Text(stringResource(R.string.booking_book))
            }

            if (state.bookingError != null) {
                Text(
                    text = stringResource(R.string.booking_error, state.bookingError),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "booking_error" },
                )
            }
        }
    }
}

private fun statusLabelRes(status: RideStatus): Int = when (status) {
    RideStatus.REQUESTED -> R.string.trip_status_REQUESTED
    RideStatus.OFFERED -> R.string.trip_status_OFFERED
    RideStatus.ACCEPTED -> R.string.trip_status_ACCEPTED
    RideStatus.IN_PROGRESS -> R.string.trip_status_IN_PROGRESS
    RideStatus.COMPLETED -> R.string.trip_status_COMPLETED
    RideStatus.CANCELLED -> R.string.trip_status_CANCELLED
}

/**
 * P4-4 trip card: local status truth + the server-SIGNED final quote once synced
 * (amount vs the estimate delta, mode, validity window + expiry), and cancel for
 * REQUESTED (free inside the bundle's window, fee outside) and post-accept
 * (ACCEPTED/ARRIVED - fee applies). P8-1: tapping cancel opens the bundle's reason
 * step when the rider catalog is non-empty (catalog-only chips), otherwise cancels
 * directly; the honest fee note from the bundle sits next to the confirm; server
 * errors render VERBATIM.
 *
 * P8-2: the card also hosts the post-trip support flow - after COMPLETED a rate step
 * (5-star row, optional comment <= 200 code points with a counter, optional tip in
 * minor units with the honest "transfers immediately, commission-free" note) replaces
 * itself with the read-only myRating once submitted; a report action (category chips
 * + description) stays available on every non-terminal or COMPLETED ride. Errors
 * render VERBATIM (already_rated / rating_not_allowed / invalid_tip / report_not_allowed).
 */
@Composable
fun TripCard(
    state: BookingUiState,
    onCancelTapped: () -> Unit,
    onSelectReason: (String) -> Unit,
    onConfirmCancel: () -> Unit,
    onDismissReasonStep: () -> Unit,
    onDismissCancelError: () -> Unit,
    onRateTapped: () -> Unit,
    onRateStars: (Int) -> Unit,
    onRateComment: (String) -> Unit,
    onRateTip: (String) -> Unit,
    onRateSubmit: () -> Unit,
    onRateDismiss: () -> Unit,
    onReportTapped: () -> Unit,
    onReportCategory: (ReportCategory) -> Unit,
    onReportDescription: (String) -> Unit,
    onReportSubmit: () -> Unit,
    onReportDismiss: () -> Unit,
    // P8-5 live-trip comms
    onChatOpen: () -> Unit,
    onChatClose: () -> Unit,
    onChatInput: (String) -> Unit,
    onChatSend: () -> Unit,
    onShareTapped: () -> Unit,
    // P8-6 safety (SOS + check-in)
    onSafetyOpen: () -> Unit,
    onSafetyClose: () -> Unit,
    onSosArm: () -> Unit,
    onSosConfirm: () -> Unit,
    onSosDisarm: () -> Unit,
    onCheckinNote: (String) -> Unit,
    onCheckin: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val trip = state.trip ?: return
    val selected = state.estimates.firstOrNull { it.rideType == state.selectedRideType }
        ?: state.estimates.firstOrNull()
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.trip_title), style = MaterialTheme.typography.titleSmall)
            trip.status?.let {
                Text(
                    text = stringResource(statusLabelRes(it)),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { testTag = "trip_status" },
                )
            }
            if (!trip.syncedToServer && !trip.cancelled) {
                Text(
                    text = stringResource(R.string.trip_pending_sync),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "trip_pending_sync" },
                )
            }
            trip.fareMinor?.let { fare ->
                Text(
                    text = stringResource(
                        R.string.trip_fare,
                        moneyMinor(fare, trip.currency ?: ""),
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { testTag = "trip_fare" },
                )
                if (selected != null) {
                    val delta = fare / 100.0 - selected.totalMajor
                    Text(
                        text = stringResource(
                            R.string.trip_quote_vs_estimate,
                            String.format(Locale.US, "%+.2f %s", delta, selected.currency),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_quote_vs_estimate" },
                    )
                }
            }
            trip.quoteMode?.let { mode ->
                val modeText = if (mode == "metered_capped") {
                    stringResource(R.string.trip_quote_mode_metered)
                } else {
                    stringResource(R.string.trip_quote_mode_upfront)
                }
                Text(
                    text = modeText,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "trip_quote_mode" },
                )
            }
            trip.validUntilEpochSec?.let { until ->
                val minutesLeft = ((until - System.currentTimeMillis() / 1000) / 60).coerceAtLeast(0)
                Text(
                    text = stringResource(R.string.trip_valid_until, minutesLeft),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "trip_valid_until" },
                )
                if (trip.quoteExpired) {
                    Text(
                        text = stringResource(R.string.trip_quote_expired),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_quote_expired" },
                    )
                }
            }
            if (trip.cancelled) {
                Text(
                    text = stringResource(R.string.trip_cancelled),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { testTag = "trip_cancelled" },
                )
            } else {
                // P8-1 honest fee note (bundle-driven values, generic when the bundle
                // is absent) sits next to the cancel confirm in BOTH steps.
                Text(
                    text = cancelFeeNoteText(
                        BookingUiMapper.cancelFeeNote(
                            config = state.cancellation,
                            status = trip.status,
                            bookedAtEpochSec = trip.bookedAtEpochSec,
                            nowEpochSec = System.currentTimeMillis() / 1000,
                        ),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "trip_cancel_note" },
                )
                if (trip.reasonStepOpen) {
                    CancelReasonStep(
                        trip = trip,
                        onSelectReason = onSelectReason,
                        onConfirm = {
                            onDismissCancelError()
                            onConfirmCancel()
                        },
                        onDismiss = onDismissReasonStep,
                    )
                } else {
                    Button(
                        onClick = {
                            onDismissCancelError()
                            onCancelTapped()
                        },
                        enabled = cancelable(trip.status) && !trip.cancelling,
                        modifier = Modifier.semantics { testTag = "trip_cancel" },
                    ) {
                        Text(stringResource(R.string.trip_cancel))
                    }
                }
            }
            if (trip.cancelError != null) {
                Text(
                    text = stringResource(R.string.trip_cancel_error, trip.cancelError),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "trip_cancel_error" },
                )
            }

            // ---- P8-5 live-trip comms (pickup PIN + chat + share) ----
            if (!trip.cancelled) {
                HorizontalDivider()
                trip.pickupPin?.let { pin ->
                    Text(
                        text = stringResource(R.string.trip_pin_display, pin),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { testTag = "trip_pin" },
                    )
                    Text(
                        text = stringResource(R.string.trip_pin_note),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_pin_note" },
                    )
                }
                if (trip.chatOpen) {
                    ChatStep(
                        trip = trip,
                        onInput = onChatInput,
                        onSend = onChatSend,
                        onClose = onChatClose,
                    )
                } else {
                    OutlinedButton(
                        onClick = onChatOpen,
                        modifier = Modifier.semantics { testTag = "trip_chat_open" },
                    ) {
                        Text(stringResource(R.string.trip_chat_action))
                    }
                }
                if (trip.shareToken == null) {
                    OutlinedButton(
                        onClick = onShareTapped,
                        enabled = !trip.shareBusy,
                        modifier = Modifier.semantics { testTag = "trip_share_open" },
                    ) {
                        Text(
                            text = stringResource(
                                if (trip.shareBusy) R.string.trip_share_busy else R.string.trip_share_action,
                            ),
                        )
                    }
                } else {
                    Text(
                        text = trip.shareUrl ?: "/v1/share/${trip.shareToken}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_share_url" },
                    )
                    Text(
                        text = stringResource(R.string.trip_share_note),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_share_note" },
                    )
                }
                if (trip.shareError != null) {
                    Text(
                        text = stringResource(R.string.trip_share_error, trip.shareError),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_share_error" },
                    )
                }

                // ---- P8-6 safety (SOS double-tap confirm + check-in ok/alert) ----
                HorizontalDivider()
                if (trip.safetyStepOpen) {
                    SafetyStep(
                        trip = trip,
                        onSosArm = onSosArm,
                        onSosConfirm = onSosConfirm,
                        onSosDisarm = onSosDisarm,
                        onCheckinNote = onCheckinNote,
                        onCheckin = onCheckin,
                        onClose = onSafetyClose,
                    )
                } else {
                    OutlinedButton(
                        onClick = onSafetyOpen,
                        modifier = Modifier.semantics { testTag = "trip_safety_open" },
                    ) {
                        Text(stringResource(R.string.trip_safety_open))
                    }
                }
                if (trip.safetyError != null) {
                    Text(
                        text = stringResource(R.string.trip_safety_error, trip.safetyError),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_safety_error" },
                    )
                }
                if (trip.safetyNotice != null) {
                    Text(
                        text = safetyNoticeText(trip.safetyNotice),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_safety_notice" },
                    )
                }
            }

            // ---- P8-2 post-trip support flow (rating + report) ----
            if (!trip.cancelled) {
                HorizontalDivider()
                if (trip.myRating != null) {
                    MyRatingRow(rating = trip.myRating, currency = trip.currency ?: "")
                } else if (trip.status == RideStatus.COMPLETED) {
                    Button(
                        onClick = onRateTapped,
                        enabled = !trip.ratingSubmitting,
                        modifier = Modifier.semantics { testTag = "trip_rate_open" },
                    ) {
                        Text(stringResource(R.string.trip_rate_action))
                    }
                }
                if (trip.ratingStepOpen && trip.myRating == null && trip.status == RideStatus.COMPLETED) {
                    RateRideStep(
                        trip = trip,
                        currency = trip.currency ?: "",
                        onStars = onRateStars,
                        onComment = onRateComment,
                        onTip = onRateTip,
                        onSubmit = onRateSubmit,
                        onDismiss = onRateDismiss,
                    )
                }
                if (trip.reportStepOpen) {
                    ReportStep(
                        trip = trip,
                        onCategory = onReportCategory,
                        onDescription = onReportDescription,
                        onSubmit = onReportSubmit,
                        onDismiss = onReportDismiss,
                    )
                } else {
                    // Honest rule (server-owned): any NON-TERMINAL or COMPLETED ride is
                    // reportable - only cancelled/expired rides hide the action.
                    OutlinedButton(
                        onClick = onReportTapped,
                        enabled = !trip.reportSubmitting,
                        modifier = Modifier.semantics { testTag = "trip_report_open" },
                    ) {
                        Text(stringResource(R.string.trip_report_action))
                    }
                }
                if (trip.ratingError != null) {
                    Text(
                        text = stringResource(R.string.trip_rate_error, trip.ratingError),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_rate_error" },
                    )
                }
                if (trip.reportError != null) {
                    Text(
                        text = stringResource(R.string.trip_report_error, trip.reportError),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "trip_report_error" },
                    )
                }
            }
        }
    }
}

/** P8-1: the server's rider cancel gates - REQUESTED and post-accept (fee); IN_PROGRESS/terminal refused. */
private fun cancelable(status: RideStatus?): Boolean =
    status == RideStatus.REQUESTED || status == RideStatus.ACCEPTED

/** P8-1 reason step: catalog chips ONLY (no free text) + confirm + keep-ride. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CancelReasonStep(
    trip: TripUiState,
    onSelectReason: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Text(
        text = stringResource(R.string.cancel_reasons_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_cancel_reasons_title" },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        trip.reasons.forEachIndexed { index, reason ->
            FilterChip(
                selected = trip.selectedReason == reason,
                onClick = { onSelectReason(reason) },
                label = { Text(reason) },
                modifier = Modifier.semantics { testTag = "trip_cancel_reason_$index" },
            )
        }
    }
    Button(
        onClick = onConfirm,
        enabled = trip.selectedReason != null && !trip.cancelling,
        modifier = Modifier.semantics { testTag = "trip_cancel_confirm" },
    ) {
        Text(stringResource(R.string.cancel_confirm))
    }
    Button(
        onClick = onDismiss,
        enabled = !trip.cancelling,
        modifier = Modifier.semantics { testTag = "trip_cancel_dismiss" },
    ) {
        Text(stringResource(R.string.cancel_keep_ride))
    }
}

@Composable
private fun cancelFeeNoteText(note: CancelFeeNote): String = when (note) {
    is CancelFeeNote.FreeWindow -> stringResource(R.string.cancel_note_free, note.minutesLeft)
    CancelFeeNote.FeeApplies -> stringResource(R.string.cancel_note_fee)
    CancelFeeNote.RulesUnknown -> stringResource(R.string.cancel_note_unknown)
}

/** Star glyph for the 1..5 row (filled vs hollow by selection). */
private fun starGlyph(index: Int, stars: Int): String = if (index <= stars) "★" else "☆"

/**
 * P8-2 rider rating step: 5-star row (testTags rating_star_$i), optional comment
 * (<= 200 code points with an honest counter), optional tip in MINOR UNITS with the
 * honest "transfers immediately, commission-free" note. Submit -> verbatim errors.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RateRideStep(
    trip: TripUiState,
    currency: String,
    onStars: (Int) -> Unit,
    onComment: (String) -> Unit,
    onTip: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    Text(
        text = stringResource(R.string.trip_rate_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_rate_title" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (1..5).forEach { index ->
            Text(
                text = starGlyph(index, trip.ratingStars),
                style = MaterialTheme.typography.headlineSmall,
                color = if (index <= trip.ratingStars) {
                    MaterialTheme.colorScheme.primary
                } else {
                    Color.Gray
                },
                modifier = Modifier
                    .clickable { onStars(index) }
                    .semantics { testTag = "rating_star_$index" },
            )
        }
    }
    TextField(
        value = trip.ratingComment,
        onValueChange = onComment,
        singleLine = true,
        placeholder = { Text(stringResource(R.string.trip_rate_comment_hint)) },
        modifier = Modifier.fillMaxWidth().semantics { testTag = "rating_comment" },
    )
    Text(
        text = stringResource(
            R.string.trip_rate_comment_counter,
            BookingUiMapper.codePoints(trip.ratingComment),
        ),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { testTag = "rating_comment_counter" },
    )
    TextField(
        value = trip.ratingTip,
        onValueChange = onTip,
        singleLine = true,
        placeholder = { Text(stringResource(R.string.trip_rate_tip_hint, currency)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().semantics { testTag = "rating_tip" },
    )
    // HONEST tip note (spec P8-2): the tip is an immediate commission-free transfer.
    Text(
        text = stringResource(R.string.trip_rate_tip_note),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { testTag = "rating_tip_note" },
    )
    Button(
        onClick = onSubmit,
        enabled = trip.ratingStars in 1..5 && !trip.ratingSubmitting,
        modifier = Modifier.semantics { testTag = "rating_submit" },
    ) {
        Text(stringResource(R.string.trip_rate_submit))
    }
    OutlinedButton(
        onClick = onDismiss,
        enabled = !trip.ratingSubmitting,
        modifier = Modifier.semantics { testTag = "rating_dismiss" },
    ) {
        Text(stringResource(R.string.trip_rate_later))
    }
}

/** P8-2 read-only view of the rider's own stored rating (myRating round-trip). */
@Composable
private fun MyRatingRow(rating: MyRatingDto, currency: String) {
    Text(
        text = stringResource(R.string.trip_my_rating, rating.stars),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_my_rating" },
    )
    rating.comment?.let {
        Text(
            text = stringResource(R.string.trip_my_rating_comment, it),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { testTag = "trip_my_rating_comment" },
        )
    }
    if (rating.tipMinor > 0) {
        Text(
            text = stringResource(R.string.trip_my_rating_tip, moneyMinor(rating.tipMinor, currency)),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { testTag = "trip_my_rating_tip" },
        )
    }
}

/**
 * P8-2 report step: category chips (LOST_ITEM / ISSUE / OTHER) + required description
 * (<= 500 code points with a counter). Submit -> verbatim errors (report_not_allowed).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReportStep(
    trip: TripUiState,
    onCategory: (ReportCategory) -> Unit,
    onDescription: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    Text(
        text = stringResource(R.string.trip_report_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_report_title" },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ReportCategory.entries.forEach { category ->
            FilterChip(
                selected = trip.reportCategory == category,
                onClick = { onCategory(category) },
                label = { Text(stringResource(categoryLabelRes(category))) },
                modifier = Modifier.semantics { testTag = "report_category_${category.name}" },
            )
        }
    }
    TextField(
        value = trip.reportDescription,
        onValueChange = onDescription,
        placeholder = { Text(stringResource(R.string.trip_report_description_hint)) },
        modifier = Modifier.fillMaxWidth().semantics { testTag = "report_description" },
    )
    Text(
        text = stringResource(
            R.string.trip_report_description_counter,
            BookingUiMapper.codePoints(trip.reportDescription),
        ),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { testTag = "report_description_counter" },
    )
    Button(
        onClick = onSubmit,
        enabled = trip.reportCategory != null && trip.reportDescription.isNotBlank() &&
            !trip.reportSubmitting,
        modifier = Modifier.semantics { testTag = "report_send" },
    ) {
        Text(stringResource(R.string.trip_report_submit))
    }
    OutlinedButton(
        onClick = onDismiss,
        enabled = !trip.reportSubmitting,
        modifier = Modifier.semantics { testTag = "report_dismiss" },
    ) {
        Text(stringResource(R.string.trip_report_cancel))
    }
}

private fun categoryLabelRes(category: ReportCategory): Int = when (category) {
    ReportCategory.LOST_ITEM -> R.string.trip_report_category_lost_item
    ReportCategory.ISSUE -> R.string.trip_report_category_issue
    ReportCategory.OTHER -> R.string.trip_report_category_other
}

/**
 * P8-5 rider chat step: the persisted transcript (seq-ascending, honest reconnecting
 * note while the WS gateway is down - messages still send via REST) + the input with
 * the 500-code-point cap. The rider's own messages say "You"; the counterparty is the
 * driver. Errors render VERBATIM (chat_not_allowed / chat_too_long / not_your_ride).
 */
@Composable
private fun ChatStep(
    trip: TripUiState,
    onInput: (String) -> Unit,
    onSend: () -> Unit,
    onClose: () -> Unit,
) {
    Text(
        text = stringResource(R.string.trip_chat_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_chat_title" },
    )
    if (!trip.chatLive) {
        Text(
            text = stringResource(R.string.trip_chat_reconnecting),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { testTag = "trip_chat_reconnecting" },
        )
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 220.dp)
            .semantics { testTag = "trip_chat_messages" },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (trip.chatMessages.isEmpty()) {
            Text(
                text = stringResource(R.string.trip_chat_empty),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        trip.chatMessages.forEach { msg ->
            val sender = if (msg.senderRole == "RIDER") {
                stringResource(R.string.trip_chat_me)
            } else {
                stringResource(R.string.trip_chat_driver)
            }
            Text(
                text = "$sender: ${msg.body}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { testTag = "trip_chat_msg_${msg.seq}" },
            )
        }
    }
    TextField(
        value = trip.chatInput,
        onValueChange = onInput,
        label = { Text(stringResource(R.string.trip_chat_hint)) },
        modifier = Modifier
            .fillMaxWidth()
            .semantics { testTag = "trip_chat_input" },
    )
    Button(
        onClick = onSend,
        enabled = trip.chatInput.isNotBlank() && !trip.chatSending,
        modifier = Modifier.semantics { testTag = "trip_chat_send" },
    ) {
        Text(stringResource(R.string.trip_chat_send))
    }
    Button(
        onClick = onClose,
        modifier = Modifier.semantics { testTag = "trip_chat_close" },
    ) {
        Text(stringResource(R.string.trip_chat_close))
    }
    if (trip.chatError != null) {
        Text(
            text = stringResource(R.string.trip_chat_error, trip.chatError),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { testTag = "trip_chat_error" },
        )
    }
}

/** P8-6: local outcome token -> honest confirmation text (the server id stays internal). */
@Composable
private fun safetyNoticeText(notice: String): String = when (notice) {
    "sos" -> stringResource(R.string.trip_sos_opened)
    "checkin_ok" -> stringResource(R.string.trip_checkin_ok_notice)
    else -> stringResource(R.string.trip_checkin_alert_notice)
}

/**
 * P8-6 rider safety step: SOS with a DOUBLE-TAP confirm (arm -> confirm; the armed
 * state spells out what happens), the B-04 honesty note (no SMS/VoIP dispatch in this
 * self-hosted stack - the operator reads the contacts snapshot and follows up
 * offline), and the check-in fork (I am OK vs I need help) with an optional note
 * capped at 500 code points (live counter). Errors render VERBATIM
 * (sos_not_allowed / not_your_ride / checkin_not_allowed / checkin_note_too_long).
 */
@Composable
private fun SafetyStep(
    trip: TripUiState,
    onSosArm: () -> Unit,
    onSosConfirm: () -> Unit,
    onSosDisarm: () -> Unit,
    onCheckinNote: (String) -> Unit,
    onCheckin: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    Text(
        text = stringResource(R.string.trip_safety_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_safety_title" },
    )
    Text(
        text = stringResource(R.string.trip_safety_b04_note),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { testTag = "trip_safety_b04_note" },
    )
    if (!trip.sosConfirming) {
        Button(
            onClick = onSosArm,
            enabled = !trip.safetyBusy,
            modifier = Modifier.semantics { testTag = "trip_sos_arm" },
        ) {
            Text(stringResource(R.string.trip_sos_arm))
        }
    } else {
        Text(
            text = stringResource(R.string.trip_sos_confirm_note),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { testTag = "trip_sos_confirm_note" },
        )
        Button(
            onClick = onSosConfirm,
            enabled = !trip.safetyBusy,
            modifier = Modifier.semantics { testTag = "trip_sos_confirm" },
        ) {
            Text(stringResource(R.string.trip_sos_confirm))
        }
        OutlinedButton(
            onClick = onSosDisarm,
            enabled = !trip.safetyBusy,
            modifier = Modifier.semantics { testTag = "trip_sos_disarm" },
        ) {
            Text(stringResource(R.string.trip_sos_disarm))
        }
    }
    HorizontalDivider()
    Text(
        text = stringResource(R.string.trip_checkin_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_checkin_title" },
    )
    TextField(
        value = trip.checkinNote,
        onValueChange = onCheckinNote,
        label = { Text(stringResource(R.string.trip_checkin_note_hint)) },
        modifier = Modifier.fillMaxWidth().semantics { testTag = "trip_checkin_note" },
    )
    Text(
        text = stringResource(R.string.trip_checkin_counter, BookingUiMapper.codePoints(trip.checkinNote)),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { testTag = "trip_checkin_counter" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { onCheckin(true) },
            enabled = !trip.safetyBusy,
            modifier = Modifier.semantics { testTag = "trip_checkin_ok" },
        ) {
            Text(stringResource(R.string.trip_checkin_ok))
        }
        OutlinedButton(
            onClick = { onCheckin(false) },
            enabled = !trip.safetyBusy,
            modifier = Modifier.semantics { testTag = "trip_checkin_alert" },
        ) {
            Text(stringResource(R.string.trip_checkin_alert))
        }
    }
    OutlinedButton(
        onClick = onClose,
        modifier = Modifier.semantics { testTag = "trip_safety_close" },
    ) {
        Text(stringResource(R.string.trip_safety_close))
    }
}
