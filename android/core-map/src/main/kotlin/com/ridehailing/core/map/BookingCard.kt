package com.ridehailing.core.map

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ridehailing.core.data.db.PlaceEntity
import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.data.network.MyRatingDto
import com.ridehailing.core.data.network.ReportCategory
import com.ridehailing.core.ui.Mono
import com.ridehailing.core.ui.MonoBanner
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoButtonVariant
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoInput
import com.ridehailing.core.ui.MonoTitle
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
 * P4-4 rider booking card (ux-overhaul board-05): mono sheet with tappable pickup /
 * drop-off rows (assign target), recents, ride-type CARDS (car silhouette + price range,
 * selected = 2dp black outline), route info, fee breakdown + the PERMANENT estimate
 * disclaimer, honest cash-only payment rows, note + promo fields, Now/Schedule segmented
 * toggle, black Book CTA. The estimate DTO carries NO eta/seats fields, so the board's
 * "3 min · 4 seats" line renders only what exists: the route-level distance/duration.
 * Server errors surface VERBATIM (B-04 policy).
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
        // Phone-fix (2026-12): the card's INTERNAL verticalScroll crashed with the
        // new sheet-level scroll (scroll-in-scroll = infinite max height, run
        // 47425763146). The rider sheet is now heightIn-bounded + scrollable ITSELF,
        // which gives this column the same unbounded measure the internal scroll
        // used to provide - the Book button is laid out and the SHEET scroll
        // reaches it. Keep the plain column + padding.
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.booking_title), style = MonoBodyStrong)

            AssignRow(
                text = state.pickup?.let {
                    stringResource(R.string.booking_pickup_label, it.name)
                } ?: stringResource(R.string.booking_pickup_empty),
                icon = MonoIcons.Pin,
                onAssign = { onAssignTarget(AssignTarget.PICKUP) },
                testTag = "booking_pickup",
            )
            AssignRow(
                text = state.dropoff?.let {
                    stringResource(R.string.booking_dropoff_label, it.name)
                } ?: stringResource(R.string.booking_dropoff_empty),
                icon = MonoIcons.Navigate,
                onAssign = { onAssignTarget(AssignTarget.DROPOFF) },
                testTag = "booking_dropoff",
            )
            Text(
                text = stringResource(
                    if (state.assigning == AssignTarget.PICKUP) {
                        R.string.booking_hint_pickup_next
                    } else {
                        R.string.booking_hint_dropoff_next
                    },
                ),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { testTag = "booking_assign_hint" },
            )

            if (recents.isNotEmpty()) {
                recents.take(3).forEach { place ->
                    Text(
                        text = place.name,
                        style = MonoBody,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPlace(BookingPlace(place.name, place.lat, place.lng)) }
                            .semantics { testTag = "booking_recent_${place.placeId}" },
                    )
                }
            }

            // Board-05: Now | Schedule segmented toggle ABOVE the ride cards (the
            // Schedule segment keeps the original booking_schedule_later tag so tests
            // stay untouched).
            SegmentedToggle(
                segments = listOf(
                    SegmentedOption(
                        text = stringResource(R.string.booking_now),
                        selected = !state.scheduleLater,
                        onClick = { if (state.scheduleLater) onToggleSchedule() },
                        testTag = "booking_now",
                    ),
                    SegmentedOption(
                        text = stringResource(R.string.booking_schedule_later),
                        selected = state.scheduleLater,
                        onClick = { if (!state.scheduleLater) onToggleSchedule() },
                        testTag = "booking_schedule_later",
                    ),
                ),
                modifier = Modifier.semantics { testTag = "booking_when_toggle" },
            )
            // P8-3: "schedule for later" - a booking INTENT for a future pickup (no
            // quote, no hold: the dispatch poller materializes the real ride inside
            // the admin-configured lead window). Minutes-from-now entry, honest note
            // with the bundle's window when known, server errors VERBATIM.
            if (state.scheduleLater) {
                val sched = state.scheduling
                MonoInput(
                    value = state.scheduleMinutes,
                    onValueChange = onScheduleMinutes,
                    label = stringResource(R.string.booking_schedule_minutes_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.semantics { testTag = "booking_schedule_minutes" },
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
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { testTag = "booking_schedule_note" },
                )
                MonoButton(
                    text = stringResource(R.string.booking_schedule),
                    onClick = onSchedule,
                    enabled = state.pickup != null && state.dropoff != null &&
                        state.selectedRideType != null && !state.schedulingBusy &&
                        (state.scheduleMinutes.toLongOrNull() ?: 0L) > 0,
                    variant = MonoButtonVariant.SECONDARY,
                    modifier = Modifier.semantics { testTag = "booking_schedule" },
                )
                if (state.scheduleError != null) {
                    Text(
                        text = stringResource(R.string.booking_schedule_error, state.scheduleError),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { testTag = "booking_schedule_error" },
                    )
                }
            }

            if (state.estimating) {
                LinearProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth().semantics { testTag = "booking_estimating" },
                )
            }

            if (state.estimates.isNotEmpty()) {
                // Board-05 ride cards: car silhouette + type + price range; the selected
                // card is white with a 2dp black outline, the rest sit on surface-2.
                val selectedEstimate = state.estimates.firstOrNull { it.rideType == state.selectedRideType }
                    ?: state.estimates.first()
                state.estimates.forEach { est ->
                    RideTypeCard(
                        estimate = est,
                        selected = selectedEstimate.rideType == est.rideType,
                        onSelect = { onSelectRideType(est.rideType) },
                        testTag = "booking_ride_${est.rideType}",
                    )
                }

                Text(
                    text = stringResource(
                        R.string.booking_estimate_range,
                        money(selectedEstimate.lowMajor, selectedEstimate.currency),
                        money(selectedEstimate.highMajor, selectedEstimate.currency),
                    ),
                    style = MonoTitle,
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
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { testTag = "booking_route_info" },
                    )
                }
                Column(
                    modifier = Modifier.semantics { testTag = "booking_breakdown" },
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    selectedEstimate.breakdown.forEach { line ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = breakdownLabel(line.key),
                                style = MonoBody,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = money(line.amountMajor, selectedEstimate.currency),
                                style = MonoBody,
                            )
                        }
                    }
                    if (selectedEstimate.minimumApplied) {
                        Text(
                            text = stringResource(R.string.booking_breakdown_minimum),
                            style = MonoCaption,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = stringResource(R.string.booking_breakdown_total),
                            style = MonoBodyStrong,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = money(selectedEstimate.totalMajor, selectedEstimate.currency),
                            style = MonoBodyStrong,
                        )
                    }
                }
                // PERMANENT rider-facing disclaimer (spec §pricing) - never conditional.
                Text(
                    text = stringResource(R.string.booking_disclaimer),
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { testTag = "booking_disclaimer" },
                )
                if (state.offlineEstimate) {
                    MonoBanner(
                        text = stringResource(R.string.booking_offline_badge),
                        leading = MonoIcons.Globe,
                        modifier = Modifier.semantics { testTag = "booking_offline_badge" },
                    )
                }
            }

            if (state.estimateError != null) {
                Text(
                    text = stringResource(R.string.booking_estimate_error, state.estimateError),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { testTag = "booking_estimate_error" },
                )
            }

            // Payment truth (defect D-UX-04): cash enabled, wallet disabled with an
            // honest note - no fake wallet charge.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(MonoIcons.Wallet, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = stringResource(R.string.booking_payment_cash),
                    style = MonoBodyStrong,
                    modifier = Modifier.semantics { testTag = "booking_payment_cash" },
                )
            }
            Text(
                text = stringResource(R.string.booking_wallet_disabled),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { testTag = "booking_wallet_disabled" },
            )

            MonoInput(
                value = state.note,
                onValueChange = onNoteChange,
                label = stringResource(R.string.booking_note_hint),
                modifier = Modifier.semantics { testTag = "booking_note" },
            )

            // P7-6: optional promo code - the server validates and discounts the charge
            // (unknown/inactive/expired/limit codes surface verbatim in bookingError).
            MonoInput(
                value = state.promoCode,
                onValueChange = onPromoChange,
                label = stringResource(R.string.booking_promo_hint),
                modifier = Modifier.semantics { testTag = "booking_promo" },
            )

            MonoButton(
                text = stringResource(R.string.booking_book),
                onClick = onBook,
                enabled = state.pickup != null && state.dropoff != null &&
                    state.selectedRideType != null && !state.booking,
                modifier = Modifier.semantics { testTag = "booking_book" },
            )

            if (state.bookingError != null) {
                Text(
                    text = stringResource(R.string.booking_error, state.bookingError),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { testTag = "booking_error" },
                )
            }
        }
    }
}

/** One segment of [SegmentedToggle]. */
private data class SegmentedOption(
    val text: String,
    val selected: Boolean,
    val onClick: () -> Unit,
    val testTag: String,
)

/**
 * Board-05 segmented control: surface-2 track, white pill on the selected segment
 * (Now | Schedule). Equal weights, 48dp+ touch floor, per-segment test tags preserved.
 */
@Composable
private fun SegmentedToggle(
    segments: List<SegmentedOption>,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(Mono.Radius.control.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            segments.forEach { segment ->
                Surface(
                    shape = RoundedCornerShape(Mono.Radius.control.dp),
                    color = if (segment.selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shadowElevation = if (segment.selected) 2.dp else 0.dp,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 44.dp)
                        .clip(RoundedCornerShape(Mono.Radius.control.dp))
                        .clickable { segment.onClick() }
                        .semantics { testTag = segment.testTag },
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Text(
                            segment.text,
                            style = MonoBodyStrong,
                            fontWeight = if (segment.selected) FontWeight.W800 else FontWeight.W500,
                        )
                    }
                }
            }
        }
    }
}

/** Mono pickup/drop-off row (board-05 tappable venue rows). */
@Composable
private fun AssignRow(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onAssign: () -> Unit,
    testTag: String,
) {    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onAssign() }
            .padding(vertical = 12.dp, horizontal = 4.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(38.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
        Text(
            text,
            style = MonoBodyStrong,
            // Tag ON the text node: unmerged-tree readers (firstNodeText) see only
            // this node's own config, and SemanticsProperties.Text lives here.
            modifier = Modifier.semantics { this.testTag = testTag },
        )
    }
}

/** Board-05 ride-type card: car silhouette, type name, price range (tabular). */
@Composable
private fun RideTypeCard(
    estimate: RideTypeEstimateUi,
    selected: Boolean,
    onSelect: () -> Unit,
    testTag: String,
) {
    val shape = RoundedCornerShape(20.dp)
    val borderMod = if (selected) {
        Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape)
    } else {
        Modifier
    }
    Surface(
        shape = shape,
        color = if (selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = if (selected) 6.dp else 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .then(borderMod)
            .clip(shape)
            .clickable { onSelect() }
            .semantics { this.testTag = testTag },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                MonoIcons.Car,
                contentDescription = null,
                modifier = Modifier.size(34.dp),
            )
            Column(Modifier.weight(1f)) {
                val res = rideTypeLabelRes(estimate.rideType)
                Text(
                    text = if (res != 0) stringResource(res) else estimate.rideType,
                    style = MonoBodyStrong,
                )
                if (estimate.surgeReason != null) {
                    Text(
                        text = estimate.surgeReason,
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = stringResource(
                    R.string.booking_estimate_range,
                    money(estimate.lowMajor, estimate.currency),
                    money(estimate.highMajor, estimate.currency),
                ),
                style = MonoBodyStrong,
            )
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

/** Board-11 headline: the status becomes the rider-facing sentence. */
private fun headlineRes(status: RideStatus): Int? = when (status) {
    RideStatus.REQUESTED -> R.string.trip_headline_REQUESTED
    RideStatus.OFFERED -> R.string.trip_headline_OFFERED
    RideStatus.ACCEPTED -> R.string.trip_headline_ACCEPTED
    RideStatus.IN_PROGRESS -> R.string.trip_headline_IN_PROGRESS
    RideStatus.COMPLETED -> R.string.trip_headline_COMPLETED
    RideStatus.CANCELLED -> null
}

/**
 * P4-4 trip card (ux-overhaul board-11): mono sheet with the status chip, the signed
 * final quote once synced (amount vs the estimate delta, mode, validity window + expiry),
 * the pickup-PIN block, Chat/Share/Safety action chips, cancel with the bundle's reason
 * step + honest fee note, and the P8-2 post-trip support flow (rating with mono star row,
 * tip, report). P8-1/P8-2/P8-5/P8-6 behavior unchanged; server errors VERBATIM.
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
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Board-11: the headline IS the status ("Driver is on the way"...) - no
            // separate chip + title stack. Tag stays trip_status.
            trip.status?.let {
                Text(
                    text = headlineRes(it)?.let { res -> stringResource(res) } ?: stringResource(R.string.trip_title),
                    style = MonoTitle,
                    modifier = Modifier.semantics { testTag = "trip_status" },
                )
            }
            if (!trip.syncedToServer && !trip.cancelled) {
                MonoBanner(
                    text = stringResource(R.string.trip_pending_sync),
                    testTag = "trip_pending_sync",
                )
            }
            trip.fareMinor?.let { fare ->
                Text(
                    text = stringResource(
                        R.string.trip_fare,
                        moneyMinor(fare, trip.currency ?: ""),
                    ),
                    style = MonoTitle,
                    modifier = Modifier.semantics { testTag = "trip_fare" },
                )
                if (selected != null) {
                    val delta = fare / 100.0 - selected.totalMajor
                    Text(
                        text = stringResource(
                            R.string.trip_quote_vs_estimate,
                            String.format(Locale.US, "%+.2f %s", delta, selected.currency),
                        ),
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { testTag = "trip_quote_mode" },
                )
            }
            trip.validUntilEpochSec?.let { until ->
                val minutesLeft = ((until - System.currentTimeMillis() / 1000) / 60).coerceAtLeast(0)
                Text(
                    text = stringResource(R.string.trip_valid_until, minutesLeft),
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { testTag = "trip_valid_until" },
                )
                if (trip.quoteExpired) {
                    Text(
                        text = stringResource(R.string.trip_quote_expired),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { testTag = "trip_quote_expired" },
                    )
                }
            }
            if (trip.cancelled) {
                Text(
                    text = stringResource(R.string.trip_cancelled),
                    style = MonoBodyStrong,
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
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    MonoButton(
                        text = stringResource(R.string.trip_cancel),
                        onClick = {
                            onDismissCancelError()
                            onCancelTapped()
                        },
                        enabled = cancelable(trip.status) && !trip.cancelling,
                        variant = MonoButtonVariant.SECONDARY,
                        modifier = Modifier.semantics { testTag = "trip_cancel" },
                    )
                }
            }
            if (trip.cancelError != null) {
                Text(
                    text = stringResource(R.string.trip_cancel_error, trip.cancelError),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { testTag = "trip_cancel_error" },
                )
            }

            // ---- P8-5 live-trip comms (pickup PIN + chat + share) ----
            if (!trip.cancelled) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                trip.pickupPin?.let { pin ->
                    // Board-11 PIN block: surface-2 row, label + big tabular digits.
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.trip_pin_note),
                                style = MonoCaption,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { testTag = "trip_pin_note" },
                            )
                            Text(
                                text = stringResource(R.string.trip_pin_display, pin),
                                style = MonoTitle,
                                modifier = Modifier.semantics { testTag = "trip_pin" },
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MonoChip(
                        text = stringResource(R.string.trip_chat_action),
                        onClick = onChatOpen,
                        testTag = "trip_chat_open",
                    )
                    if (trip.shareToken == null) {
                        MonoChip(
                            text = stringResource(
                                if (trip.shareBusy) R.string.trip_share_busy else R.string.trip_share_action,
                            ),
                            onClick = onShareTapped,
                            testTag = "trip_share_open",
                        )
                    }
                    MonoChip(
                        text = stringResource(R.string.trip_safety_open),
                        onClick = onSafetyOpen,
                        testTag = "trip_safety_open",
                    )
                }
                if (trip.shareToken != null) {
                    Text(
                        text = trip.shareUrl ?: "/v1/share/${trip.shareToken}",
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { testTag = "trip_share_url" },
                    )
                    Text(
                        text = stringResource(R.string.trip_share_note),
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { testTag = "trip_share_note" },
                    )
                }
                if (trip.shareError != null) {
                    Text(
                        text = stringResource(R.string.trip_share_error, trip.shareError),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { testTag = "trip_share_error" },
                    )
                }
                if (trip.chatOpen) {
                    ChatStep(
                        trip = trip,
                        onInput = onChatInput,
                        onSend = onChatSend,
                        onClose = onChatClose,
                    )
                }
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
                }
                if (trip.safetyError != null) {
                    Text(
                        text = stringResource(R.string.trip_safety_error, trip.safetyError),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { testTag = "trip_safety_error" },
                    )
                }
                if (trip.safetyNotice != null) {
                    Text(
                        text = safetyNoticeText(trip.safetyNotice),
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { testTag = "trip_safety_notice" },
                    )
                }
            }

            // ---- P8-2 post-trip support flow (rating + report) ----
            if (!trip.cancelled) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (trip.myRating != null) {
                    MyRatingRow(rating = trip.myRating, currency = trip.currency ?: "")
                } else if (trip.status == RideStatus.COMPLETED) {
                    MonoButton(
                        text = stringResource(R.string.trip_rate_action),
                        onClick = onRateTapped,
                        enabled = !trip.ratingSubmitting,
                        variant = MonoButtonVariant.SECONDARY,
                        modifier = Modifier.semantics { testTag = "trip_rate_open" },
                    )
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
                    MonoChip(
                        text = stringResource(R.string.trip_report_action),
                        onClick = onReportTapped,
                        testTag = "trip_report_open",
                    )
                }
                if (trip.ratingError != null) {
                    Text(
                        text = stringResource(R.string.trip_rate_error, trip.ratingError),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { testTag = "trip_rate_error" },
                    )
                }
                if (trip.reportError != null) {
                    Text(
                        text = stringResource(R.string.trip_report_error, trip.reportError),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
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
        style = MonoBodyStrong,
        modifier = Modifier.semantics { testTag = "trip_cancel_reasons_title" },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        trip.reasons.forEachIndexed { index, reason ->
            MonoChip(
                text = reason,
                selected = trip.selectedReason == reason,
                onClick = { onSelectReason(reason) },
                testTag = "trip_cancel_reason_$index",
            )
        }
    }
    MonoButton(
        text = stringResource(R.string.cancel_confirm),
        onClick = onConfirm,
        enabled = trip.selectedReason != null && !trip.cancelling,
        modifier = Modifier.semantics { testTag = "trip_cancel_confirm" },
    )
    MonoButton(
        text = stringResource(R.string.cancel_keep_ride),
        onClick = onDismiss,
        enabled = !trip.cancelling,
        variant = MonoButtonVariant.SECONDARY,
        modifier = Modifier.semantics { testTag = "trip_cancel_dismiss" },
    )
}

@Composable
private fun cancelFeeNoteText(note: CancelFeeNote): String = when (note) {
    is CancelFeeNote.FreeWindow -> stringResource(R.string.cancel_note_free, note.minutesLeft)
    CancelFeeNote.FeeApplies -> stringResource(R.string.cancel_note_fee)
    CancelFeeNote.RulesUnknown -> stringResource(R.string.cancel_note_unknown)
}

/**
 * P8-2 rider rating step (ux-overhaul): mono star row (per-star tags rating_star_$i
 * preserved), comment (<= 200 code points with an honest counter), tip in MINOR UNITS
 * with the honest "transfers immediately, commission-free" note. Submit -> verbatim errors.
 */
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
        style = MonoBodyStrong,
        modifier = Modifier.semantics { testTag = "trip_rate_title" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (1..5).forEach { index ->
            val filled = index <= trip.ratingStars
            Icon(
                Icons.Filled.Star,
                contentDescription = null,
                tint = if (filled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier
                    .size(32.dp)
                    .clickable { onStars(index) }
                    .semantics { testTag = "rating_star_$index" },
            )
        }
    }
    MonoInput(
        value = trip.ratingComment,
        onValueChange = onComment,
        label = stringResource(R.string.trip_rate_comment_hint),
        modifier = Modifier.semantics { testTag = "rating_comment" },
    )
    Text(
        text = stringResource(
            R.string.trip_rate_comment_counter,
            BookingUiMapper.codePoints(trip.ratingComment),
        ),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { testTag = "rating_comment_counter" },
    )
    MonoInput(
        value = trip.ratingTip,
        onValueChange = onTip,
        label = stringResource(R.string.trip_rate_tip_hint, currency),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.semantics { testTag = "rating_tip" },
    )
    // HONEST tip note (spec P8-2): the tip is an immediate commission-free transfer.
    Text(
        text = stringResource(R.string.trip_rate_tip_note),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { testTag = "rating_tip_note" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MonoButton(
            text = stringResource(R.string.trip_rate_submit),
            onClick = onSubmit,
            enabled = trip.ratingStars in 1..5 && !trip.ratingSubmitting,
            modifier = Modifier.semantics { testTag = "rating_submit" },
        )
        MonoButton(
            text = stringResource(R.string.trip_rate_later),
            onClick = onDismiss,
            enabled = !trip.ratingSubmitting,
            variant = MonoButtonVariant.SECONDARY,
            modifier = Modifier.semantics { testTag = "rating_dismiss" },
        )
    }
}

/** P8-2 read-only view of the rider's own stored rating (myRating round-trip). */
@Composable
private fun MyRatingRow(rating: MyRatingDto, currency: String) {
    Text(
        text = stringResource(R.string.trip_my_rating, rating.stars),
        style = MonoBodyStrong,
        modifier = Modifier.semantics { testTag = "trip_my_rating" },
    )
    rating.comment?.let {
        Text(
            text = stringResource(R.string.trip_my_rating_comment, it),
            style = MonoBody,
            modifier = Modifier.semantics { testTag = "trip_my_rating_comment" },
        )
    }
    if (rating.tipMinor > 0) {
        Text(
            text = stringResource(R.string.trip_my_rating_tip, moneyMinor(rating.tipMinor, currency)),
            style = MonoCaption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
        style = MonoBodyStrong,
        modifier = Modifier.semantics { testTag = "trip_report_title" },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ReportCategory.entries.forEach { category ->
            MonoChip(
                text = stringResource(categoryLabelRes(category)),
                selected = trip.reportCategory == category,
                onClick = { onCategory(category) },
                testTag = "report_category_${category.name}",
            )
        }
    }
    MonoInput(
        value = trip.reportDescription,
        onValueChange = onDescription,
        label = stringResource(R.string.trip_report_description_hint),
        modifier = Modifier.semantics { testTag = "report_description" },
    )
    Text(
        text = stringResource(
            R.string.trip_report_description_counter,
            BookingUiMapper.codePoints(trip.reportDescription),
        ),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { testTag = "report_description_counter" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MonoButton(
            text = stringResource(R.string.trip_report_submit),
            onClick = onSubmit,
            enabled = trip.reportCategory != null && trip.reportDescription.isNotBlank() &&
                !trip.reportSubmitting,
            modifier = Modifier.semantics { testTag = "report_send" },
        )
        MonoButton(
            text = stringResource(R.string.trip_report_cancel),
            onClick = onDismiss,
            enabled = !trip.reportSubmitting,
            variant = MonoButtonVariant.SECONDARY,
            modifier = Modifier.semantics { testTag = "report_dismiss" },
        )
    }
}

private fun categoryLabelRes(category: ReportCategory): Int = when (category) {
    ReportCategory.LOST_ITEM -> R.string.trip_report_category_lost_item
    ReportCategory.ISSUE -> R.string.trip_report_category_issue
    ReportCategory.OTHER -> R.string.trip_report_category_other
}

/**
 * P8-5 rider chat step (ux-overhaul): mono bubbles — the rider's own messages are ink
 * bubbles with white text, the driver's sit on surface-2; the honest reconnecting note
 * stays while the WS gateway is down (messages still send via REST); input with the
 * 500-code-point cap. Errors render VERBATIM (chat_not_allowed / chat_too_long / not_your_ride).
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
        style = MonoBodyStrong,
        modifier = Modifier.semantics { testTag = "trip_chat_title" },
    )
    if (!trip.chatLive) {
        MonoBanner(
            text = stringResource(R.string.trip_chat_reconnecting),
            testTag = "trip_chat_reconnecting",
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
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trip.chatMessages.forEach { msg ->
            val mine = msg.senderRole == "RIDER"
            val sender = if (mine) {
                stringResource(R.string.trip_chat_me)
            } else {
                stringResource(R.string.trip_chat_driver)
            }
            Box(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    shape = RoundedCornerShape(14.dp, 14.dp, if (mine) 4.dp else 14.dp, if (mine) 14.dp else 4.dp),
                    color = if (mine) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (mine) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.widthIn(max = 280.dp),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(sender, style = MonoCaption, fontWeight = FontWeight.W800)
                        Text(
                            msg.body,
                            style = MonoBody,
                            // Tag ON the body node: unmerged-tree readers (firstNodeText)
                            // see only this node's own config - a wrapper-level tag can
                            // never expose the message text (CI run 47184597053 lesson).
                            modifier = Modifier.semantics { testTag = "trip_chat_msg_${msg.seq}" },
                        )
                    }
                }
            }
        }
    }
    MonoInput(
        value = trip.chatInput,
        onValueChange = onInput,
        label = stringResource(R.string.trip_chat_hint),
        modifier = Modifier.semantics { testTag = "trip_chat_input" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MonoButton(
            text = stringResource(R.string.trip_chat_send),
            onClick = onSend,
            enabled = trip.chatInput.isNotBlank() && !trip.chatSending,
            modifier = Modifier.semantics { testTag = "trip_chat_send" },
        )
        MonoButton(
            text = stringResource(R.string.trip_chat_close),
            onClick = onClose,
            variant = MonoButtonVariant.SECONDARY,
            modifier = Modifier.semantics { testTag = "trip_chat_close" },
        )
    }
    if (trip.chatError != null) {
        Text(
            text = stringResource(R.string.trip_chat_error, trip.chatError),
            style = MonoBody,
            color = MaterialTheme.colorScheme.onSurface,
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
 * P8-6 rider safety step (ux-overhaul): SOS with a DOUBLE-TAP confirm (arm -> confirm;
 * the armed state spells out what happens), the B-04 honesty note (no SMS/VoIP dispatch
 * in this self-hosted stack - the operator reads the contacts snapshot and follows up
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
        style = MonoBodyStrong,
        modifier = Modifier.semantics { testTag = "trip_safety_title" },
    )
    Text(
        text = stringResource(R.string.trip_safety_b04_note),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { testTag = "trip_safety_b04_note" },
    )
    if (!trip.sosConfirming) {
        MonoButton(
            text = stringResource(R.string.trip_sos_arm),
            onClick = onSosArm,
            enabled = !trip.safetyBusy,
            modifier = Modifier.semantics { testTag = "trip_sos_arm" },
        )
    } else {
        Text(
            text = stringResource(R.string.trip_sos_confirm_note),
            style = MonoCaption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { testTag = "trip_sos_confirm_note" },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MonoButton(
                text = stringResource(R.string.trip_sos_confirm),
                onClick = onSosConfirm,
                enabled = !trip.safetyBusy,
                modifier = Modifier.semantics { testTag = "trip_sos_confirm" },
            )
            MonoButton(
                text = stringResource(R.string.trip_sos_disarm),
                onClick = onSosDisarm,
                enabled = !trip.safetyBusy,
                variant = MonoButtonVariant.SECONDARY,
                modifier = Modifier.semantics { testTag = "trip_sos_disarm" },
            )
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Text(
        text = stringResource(R.string.trip_checkin_title),
        style = MonoBodyStrong,
        modifier = Modifier.semantics { testTag = "trip_checkin_title" },
    )
    MonoInput(
        value = trip.checkinNote,
        onValueChange = onCheckinNote,
        label = stringResource(R.string.trip_checkin_note_hint),
        modifier = Modifier.semantics { testTag = "trip_checkin_note" },
    )
    Text(
        text = stringResource(R.string.trip_checkin_counter, BookingUiMapper.codePoints(trip.checkinNote)),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { testTag = "trip_checkin_counter" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MonoButton(
            text = stringResource(R.string.trip_checkin_ok),
            onClick = { onCheckin(true) },
            enabled = !trip.safetyBusy,
            modifier = Modifier.semantics { testTag = "trip_checkin_ok" },
        )
        MonoButton(
            text = stringResource(R.string.trip_checkin_alert),
            onClick = { onCheckin(false) },
            enabled = !trip.safetyBusy,
            variant = MonoButtonVariant.SECONDARY,
            modifier = Modifier.semantics { testTag = "trip_checkin_alert" },
        )
    }
    MonoButton(
        text = stringResource(R.string.trip_safety_close),
        onClick = onClose,
        variant = MonoButtonVariant.SECONDARY,
        modifier = Modifier.semantics { testTag = "trip_safety_close" },
    )
}
