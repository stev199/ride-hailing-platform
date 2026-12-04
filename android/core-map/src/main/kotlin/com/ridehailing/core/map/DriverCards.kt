package com.ridehailing.core.map

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ridehailing.core.data.rides.DriverAction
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
import com.ridehailing.core.ui.MonoSectionLabel
import com.ridehailing.core.ui.MonoTitle
import com.ridehailing.core.ui.ToggleRow
import java.util.Locale

private fun driverMoney(minor: Long, currency: String): String =
    String.format(Locale.US, "%.2f %s", minor / 100.0, currency)

private fun driverDistance(meters: Double?): String =
    meters?.let { String.format(Locale.US, "%.1f km", it / 1000.0) } ?: ""

/**
 * P5 duty card (ux-overhaul board-12 top pill): mono status pill (You're online /
 * offline) + the server-backed online/offline toggle in ONE compact card (the UI never
 * lies - until the backend acks, the switch stays off and the verbatim error shows).
 */
@Composable
fun DriverDutyCard(
    state: DriverUiState,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        // Board-12 floating status pill: dot + "You're online", duty switch at the end.
        Surface(
            shape = RoundedCornerShape(Mono.Radius.chip.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .semantics { this.testTag = "duty_state" },
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (state.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.size(10.dp),
                ) {}
                Text(
                    text = stringResource(
                        if (state.online) R.string.map_duty_online else R.string.map_duty_offline,
                    ),
                    style = MonoBodyStrong,
                    modifier = Modifier.weight(1f),
                )
                ToggleRow(
                    title = "",
                    checked = state.online,
                    onCheckedChange = onToggle,
                    testTag = "duty_toggle",
                )
            }
        }
        if (state.dutyError != null) {
            Text(
                text = stringResource(R.string.driver_duty_error, state.dutyError),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .semantics { this.testTag = "duty_error" },
            )
        }
        Text(
            text = stringResource(R.string.driver_signin_hint),
            style = MonoCaption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(top = 4.dp)
                .semantics { this.testTag = "driver_signin_hint" },
        )
    }
}

/**
 * P5 dispatch board (on duty; ux-overhaul board-12): REQUESTED rides closest first,
 * each as a mono request card - "NEW REQUEST" eyebrow, big tabular price, real
 * countdown from the signed quote's validity, ride type + distance, pickup/dropoff
 * venue rows. NO rider PII, NO origin hint beyond the served pickup venue + distance
 * (driver-blindness parity, D-cap-22). Tap = single-winner accept claim (409
 * already_accepted renders verbatim if another driver won). There is no decline
 * endpoint in the client, so the board ships no fake Decline button.
 */
@Composable
fun DriverOffersCard(
    state: DriverUiState,
    onAccept: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.driver_offers_title),
                style = MonoBodyStrong,
            )
            if (state.offers.isEmpty()) {
                Text(
                    text = stringResource(R.string.driver_no_offers),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { this.testTag = "driver_no_offers" },
                )
            }
            state.offers.forEach { offer ->
                val minutesLeft = ((offer.quote.validUntilEpochSec - System.currentTimeMillis() / 1000) / 60)
                    .coerceAtLeast(0)
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onAccept(offer.id) }
                        .semantics { this.testTag = "offer_${offer.id}" },
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(verticalAlignment = Alignment.Top) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.driver_new_request),
                                    style = MonoSectionLabel,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = driverMoney(offer.quote.amountMinor, offer.quote.currency),
                                    style = MonoTitle,
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                if (offer.distanceMeters != null) {
                                    Text(driverDistance(offer.distanceMeters), style = MonoBodyStrong)
                                }
                                Text(
                                    text = stringResource(R.string.driver_offer_valid, minutesLeft),
                                    style = MonoCaption,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        OfferVenueRow(
                            icon = MonoIcons.Pin,
                            text = stringResource(R.string.driver_offer_pickup, offer.pickupName ?: "?"),
                        )
                        OfferVenueRow(
                            icon = MonoIcons.Navigate,
                            text = stringResource(R.string.driver_offer_dropoff, offer.dropoffName ?: "?"),
                        )
                        // Board-12: black ACCEPT button, ride type caption at the end.
                        // NO decline button exists - the client has no decline endpoint
                        // (the countdown simply expires the offer; honest by design).
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MonoButton(
                                text = stringResource(R.string.driver_offer_accept),
                                onClick = { onAccept(offer.id) },
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics { this.testTag = "driver_offer_accept_${offer.id}" },
                            )
                            Text(offer.rideType, style = MonoCaption, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (state.offersError != null) {
                Text(
                    text = stringResource(R.string.driver_offers_error, state.offersError),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { this.testTag = "driver_offers_error" },
                )
            }
        }
    }
}

@Composable
private fun OfferVenueRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
        Text(text, style = MonoBody, maxLines = 1)
    }
}

/**
 * P5 active trip card (ux-overhaul): mono card with the status chip, pickup/dropoff
 * venue rows, tabular fare, deviation banner, the pickup-PIN gate (mono number input),
 * driver actions per machine state (ACCEPTED -> arrive, ARRIVED -> start,
 * IN_PROGRESS -> complete, COMPLETED shown), cancel with the bundle's REQUIRED reason
 * step, and the P8-2 rate-the-rider step (NO tip field - the server refuses driver
 * tips with 400 invalid_tip). Errors render VERBATIM.
 */
@Composable
fun DriverTripCard(
    state: DriverUiState,
    onAction: (DriverAction) -> Unit,
    onCancelTapped: () -> Unit,
    onSelectReason: (String) -> Unit,
    onConfirmCancel: () -> Unit,
    onDismissReasonStep: () -> Unit,
    onRateTapped: () -> Unit,
    onRateStars: (Int) -> Unit,
    onRateComment: (String) -> Unit,
    onRateSubmit: () -> Unit,
    onRateDismiss: () -> Unit,
    // P8-5 live-trip comms
    onPinInput: (String) -> Unit,
    onPinConfirm: () -> Unit,
    onPinDismiss: () -> Unit,
    onChatOpen: () -> Unit,
    onChatClose: () -> Unit,
    onChatInput: (String) -> Unit,
    onChatSend: () -> Unit,
    onShareTapped: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ride = state.activeRide ?: return
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.driver_trip_title),
                style = MonoBodyStrong,
            )
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Text(
                    text = ride.status,
                    style = MonoCaption,
                    fontWeight = FontWeight.W800,
                    modifier = Modifier
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .semantics { this.testTag = "trip_status_driver" },
                )
            }
            OfferVenueRow(
                icon = MonoIcons.Pin,
                text = stringResource(R.string.driver_trip_pickup, ride.pickupName ?: "?"),
                modifier = Modifier.semantics { this.testTag = "driver_trip_pickup" },
            )
            OfferVenueRow(
                icon = MonoIcons.Navigate,
                text = stringResource(R.string.driver_trip_dropoff, ride.dropoffName ?: "?"),
                modifier = Modifier.semantics { this.testTag = "driver_trip_dropoff" },
            )
            Text(
                text = stringResource(
                    R.string.driver_trip_fare,
                    driverMoney(ride.quote.amountMinor, ride.quote.currency),
                    ride.quote.mode,
                ),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { this.testTag = "driver_trip_fare" },
            )
            ride.note?.let {
                Text(
                    text = stringResource(R.string.driver_trip_note, it),
                    style = MonoBody,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // P8-5: the server's deviation verdict from the mid-trip position ping.
            if (state.deviationNotice) {
                MonoBanner(
                    text = stringResource(R.string.driver_deviation_notice),
                    leading = MonoIcons.Shield,
                    modifier = Modifier.semantics { this.testTag = "driver_deviation_notice" },
                )
            }
            val cancelable = ride.status == "ACCEPTED" || ride.status == "ARRIVED"
            if (state.pinStepOpen && ride.status == "ARRIVED") {
                // P8-5 pickup-PIN gate: the server refused the plain start (pin_required).
                Text(
                    text = stringResource(R.string.driver_pin_title),
                    style = MonoBodyStrong,
                    modifier = Modifier.semantics { this.testTag = "driver_pin_title" },
                )
                MonoInput(
                    value = state.pinInput,
                    onValueChange = onPinInput,
                    label = stringResource(R.string.driver_pin_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.semantics { this.testTag = "driver_pin_input" },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MonoButton(
                        text = stringResource(R.string.driver_pin_confirm),
                        onClick = onPinConfirm,
                        enabled = !state.acting && state.pinInput.length == 6,
                        modifier = Modifier.semantics { this.testTag = "driver_pin_confirm" },
                    )
                    MonoButton(
                        text = stringResource(R.string.driver_pin_dismiss),
                        onClick = onPinDismiss,
                        enabled = !state.acting,
                        variant = MonoButtonVariant.SECONDARY,
                        modifier = Modifier.semantics { this.testTag = "driver_pin_dismiss" },
                    )
                }
            } else if (state.cancelStepOpen && cancelable) {
                DriverCancelReasonStep(
                    state = state,
                    onSelectReason = onSelectReason,
                    onConfirm = onConfirmCancel,
                    onDismiss = onDismissReasonStep,
                )
            } else {
                when (ride.status) {
                    "ACCEPTED" -> {
                        MonoButton(
                            text = stringResource(R.string.driver_arrive),
                            onClick = { onAction(DriverAction.ARRIVE) },
                            enabled = !state.acting,
                            modifier = Modifier.semantics { this.testTag = "trip_arrive" },
                        )
                        DriverCancelButton(state = state, onCancelTapped = onCancelTapped)
                    }
                    "ARRIVED" -> {
                        MonoButton(
                            text = stringResource(R.string.driver_start),
                            onClick = { onAction(DriverAction.START) },
                            enabled = !state.acting,
                            modifier = Modifier.semantics { this.testTag = "trip_start" },
                        )
                        DriverCancelButton(state = state, onCancelTapped = onCancelTapped)
                    }
                    "IN_PROGRESS" -> MonoButton(
                        text = stringResource(R.string.driver_complete),
                        onClick = { onAction(DriverAction.COMPLETE) },
                        enabled = !state.acting,
                        modifier = Modifier.semantics { this.testTag = "trip_complete" },
                    )
                    "COMPLETED" -> Text(
                        text = stringResource(R.string.driver_completed),
                        style = MonoBodyStrong,
                        modifier = Modifier.semantics { this.testTag = "driver_completed" },
                    )
                }
            }
            // ---- P8-5 chat + share (every non-terminal state; transcript stays readable) ----
            if (ride.status != "COMPLETED") {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (state.chatOpen) {
                    DriverChatStep(
                        state = state,
                        onInput = onChatInput,
                        onSend = onChatSend,
                        onClose = onChatClose,
                    )
                } else {
                    MonoChip(
                        text = stringResource(R.string.driver_chat_action),
                        onClick = onChatOpen,
                        testTag = "driver_chat_open",
                    )
                }
                if (state.shareToken == null) {
                    MonoChip(
                        text = stringResource(
                            if (state.shareBusy) R.string.trip_share_busy else R.string.trip_share_action,
                        ),
                        onClick = onShareTapped,
                        testTag = "driver_share_open",
                    )
                } else {
                    Text(
                        text = state.shareUrl ?: "/v1/share/${state.shareToken}",
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { this.testTag = "driver_share_url" },
                    )
                    Text(
                        text = stringResource(R.string.trip_share_note),
                        style = MonoCaption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { this.testTag = "driver_share_note" },
                    )
                }
                if (state.shareError != null) {
                    Text(
                        text = stringResource(R.string.trip_share_error, state.shareError),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { this.testTag = "driver_share_error" },
                    )
                }
            }
            // ---- P8-2 rate-the-rider (COMPLETED only; myRating read-only once rated) ----
            if (ride.status == "COMPLETED") {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val myRating = state.takeIf { it.ratedRideId == ride.id }?.myRating
                if (myRating != null) {
                    Text(
                        text = stringResource(R.string.driver_my_rating, myRating.stars),
                        style = MonoBodyStrong,
                        modifier = Modifier.semantics { this.testTag = "driver_my_rating" },
                    )
                    myRating.comment?.let {
                        Text(
                            text = stringResource(R.string.driver_my_rating_comment, it),
                            style = MonoBody,
                            modifier = Modifier.semantics { this.testTag = "driver_my_rating_comment" },
                        )
                    }
                } else if (state.ratingStepOpen) {
                    DriverRateStep(
                        state = state,
                        onStars = onRateStars,
                        onComment = onRateComment,
                        onSubmit = onRateSubmit,
                        onDismiss = onRateDismiss,
                    )
                } else {
                    MonoButton(
                        text = stringResource(R.string.driver_rate_action),
                        onClick = onRateTapped,
                        enabled = !state.ratingSubmitting,
                        variant = MonoButtonVariant.SECONDARY,
                        modifier = Modifier.semantics { this.testTag = "driver_rate_open" },
                    )
                }
                if (state.ratingError != null) {
                    Text(
                        text = stringResource(R.string.driver_rate_error, state.ratingError),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { this.testTag = "driver_rating_error" },
                    )
                }
            }
            if (state.actionError != null) {
                Text(
                    text = stringResource(R.string.driver_action_error, state.actionError),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { this.testTag = "driver_action_error" },
                )
            }
        }
    }
}

/** P8-1: secondary cancel affordance (ACCEPTED/ARRIVED) - opens the reason step when configured. */
@Composable
private fun DriverCancelButton(state: DriverUiState, onCancelTapped: () -> Unit) {
    MonoButton(
        text = stringResource(R.string.driver_cancel),
        onClick = onCancelTapped,
        enabled = !state.acting,
        variant = MonoButtonVariant.SECONDARY,
        modifier = Modifier.semantics { this.testTag = "trip_cancel_driver" },
    )
}

/** P8-1 driver reason step: catalog chips ONLY + confirm (reason REQUIRED when shown) + back. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DriverCancelReasonStep(
    state: DriverUiState,
    onSelectReason: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Text(
        text = stringResource(R.string.cancel_reasons_title),
        style = MonoBodyStrong,
        modifier = Modifier.semantics { this.testTag = "trip_cancel_reasons_title_driver" },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        state.cancelReasons.forEachIndexed { index, reason ->
            MonoChip(
                text = reason,
                selected = state.selectedCancelReason == reason,
                onClick = { onSelectReason(reason) },
                testTag = "trip_cancel_reason_$index",
            )
        }
    }
    MonoButton(
        text = stringResource(R.string.cancel_confirm),
        onClick = onConfirm,
        enabled = state.selectedCancelReason != null && !state.acting,
        modifier = Modifier.semantics { this.testTag = "trip_cancel_confirm_driver" },
    )
    MonoButton(
        text = stringResource(R.string.driver_cancel_back),
        onClick = onDismiss,
        enabled = !state.acting,
        variant = MonoButtonVariant.SECONDARY,
        modifier = Modifier.semantics { this.testTag = "trip_cancel_dismiss_driver" },
    )
}

/**
 * P8-2 driver rate step (ux-overhaul): mono star row (per-star tags kept) + optional
 * comment (<= 200 code points with a counter). DELIBERATELY NO tip field - the server
 * refuses driver tips (400 invalid_tip); the honest client never sends one.
 */
@Composable
private fun DriverRateStep(
    state: DriverUiState,
    onStars: (Int) -> Unit,
    onComment: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    Text(
        text = stringResource(R.string.driver_rate_title),
        style = MonoBodyStrong,
        modifier = Modifier.semantics { this.testTag = "driver_rate_title" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (1..5).forEach { index ->
            val filled = index <= state.ratingStars
            Icon(
                Icons.Filled.Star,
                contentDescription = null,
                tint = if (filled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier
                    .size(32.dp)
                    .clickable { onStars(index) }
                    .semantics { this.testTag = "driver_rating_star_$index" },
            )
        }
    }
    MonoInput(
        value = state.ratingComment,
        onValueChange = onComment,
        label = stringResource(R.string.driver_rate_comment_hint),
        modifier = Modifier.semantics { this.testTag = "driver_rating_comment" },
    )
    Text(
        text = stringResource(
            R.string.driver_rate_comment_counter,
            BookingUiMapper.codePoints(state.ratingComment),
        ),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { this.testTag = "driver_rating_comment_counter" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MonoButton(
            text = stringResource(R.string.driver_rate_submit),
            onClick = onSubmit,
            enabled = state.ratingStars in 1..5 && !state.ratingSubmitting,
            modifier = Modifier.semantics { this.testTag = "driver_rating_submit" },
        )
        MonoButton(
            text = stringResource(R.string.driver_rate_later),
            onClick = onDismiss,
            enabled = !state.ratingSubmitting,
            variant = MonoButtonVariant.SECONDARY,
            modifier = Modifier.semantics { this.testTag = "driver_rating_dismiss" },
        )
    }
}

/** Composed driver bottom card: duty, then trip (takes precedence), then the board. */
@Composable
fun DriverBottomCard(
    state: DriverUiState,
    onToggle: (Boolean) -> Unit,
    onAccept: (String) -> Unit,
    onAction: (DriverAction) -> Unit,
    onCancelTapped: () -> Unit,
    onSelectReason: (String) -> Unit,
    onConfirmCancel: () -> Unit,
    onDismissReasonStep: () -> Unit,
    onRateTapped: () -> Unit,
    onRateStars: (Int) -> Unit,
    onRateComment: (String) -> Unit,
    onRateSubmit: () -> Unit,
    onRateDismiss: () -> Unit,
    // P8-5 live-trip comms
    onPinInput: (String) -> Unit,
    onPinConfirm: () -> Unit,
    onPinDismiss: () -> Unit,
    onChatOpen: () -> Unit,
    onChatClose: () -> Unit,
    onChatInput: (String) -> Unit,
    onChatSend: () -> Unit,
    onShareTapped: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (state.activeRide != null) {
            DriverTripCard(
                state = state,
                onAction = onAction,
                onCancelTapped = onCancelTapped,
                onSelectReason = onSelectReason,
                onConfirmCancel = onConfirmCancel,
                onDismissReasonStep = onDismissReasonStep,
                onRateTapped = onRateTapped,
                onRateStars = onRateStars,
                onRateComment = onRateComment,
                onRateSubmit = onRateSubmit,
                onRateDismiss = onRateDismiss,
                onPinInput = onPinInput,
                onPinConfirm = onPinConfirm,
                onPinDismiss = onPinDismiss,
                onChatOpen = onChatOpen,
                onChatClose = onChatClose,
                onChatInput = onChatInput,
                onChatSend = onChatSend,
                onShareTapped = onShareTapped,
            )
        } else if (state.online) {
            DriverOffersCard(state = state, onAccept = onAccept)
        } else {
            DriverDutyCard(state = state, onToggle = onToggle)
        }
    }
}

/**
 * P8-5 driver chat step (ux-overhaul, mirror of the rider's ChatStep): mono bubbles —
 * the driver's own messages are ink bubbles with white text, the rider's sit on
 * surface-2; the honest reconnecting note stays while the WS gateway is down (messages
 * still send via REST); input with the 500-code-point cap. Errors render VERBATIM.
 */
@Composable
private fun DriverChatStep(
    state: DriverUiState,
    onInput: (String) -> Unit,
    onSend: () -> Unit,
    onClose: () -> Unit,
) {
    Text(
        text = stringResource(R.string.driver_chat_title),
        style = MonoBodyStrong,
        modifier = Modifier.semantics { this.testTag = "driver_chat_title" },
    )
    if (!state.chatLive) {
        MonoBanner(
            text = stringResource(R.string.driver_chat_reconnecting),
            testTag = "driver_chat_reconnecting",
        )
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 220.dp)
            .semantics { this.testTag = "driver_chat_messages" },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (state.chatMessages.isEmpty()) {
            Text(
                text = stringResource(R.string.driver_chat_empty),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.chatMessages.forEach { msg ->
            val mine = msg.senderRole == "DRIVER"
            val sender = if (mine) {
                stringResource(R.string.driver_chat_me)
            } else {
                stringResource(R.string.driver_chat_rider)
            }
            Box(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    shape = RoundedCornerShape(14.dp, 14.dp, if (mine) 4.dp else 14.dp, if (mine) 14.dp else 4.dp),
                    color = if (mine) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (mine) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .semantics { this.testTag = "driver_chat_msg_${msg.seq}" },
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(sender, style = MonoCaption, fontWeight = FontWeight.W800)
                        Text(msg.body, style = MonoBody)
                    }
                }
            }
        }
    }
    MonoInput(
        value = state.chatInput,
        onValueChange = onInput,
        label = stringResource(R.string.driver_chat_hint),
        modifier = Modifier.semantics { this.testTag = "driver_chat_input" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MonoButton(
            text = stringResource(R.string.driver_chat_send),
            onClick = onSend,
            enabled = state.chatInput.isNotBlank() && !state.chatSending,
            modifier = Modifier.semantics { this.testTag = "driver_chat_send" },
        )
        MonoButton(
            text = stringResource(R.string.driver_chat_close),
            onClick = onClose,
            variant = MonoButtonVariant.SECONDARY,
            modifier = Modifier.semantics { this.testTag = "driver_chat_close" },
        )
    }
    if (state.chatError != null) {
        Text(
            text = stringResource(R.string.driver_chat_error, state.chatError),
            style = MonoBody,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { this.testTag = "driver_chat_error" },
        )
    }
}
