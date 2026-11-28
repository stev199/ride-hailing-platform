package com.ridehailing.core.map

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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
import com.ridehailing.core.data.rides.DriverAction
import java.util.Locale

private fun driverMoney(minor: Long, currency: String): String =
    String.format(Locale.US, "%.2f %s", minor / 100.0, currency)

private fun driverDistance(meters: Double?): String =
    meters?.let { String.format(Locale.US, "%.1f km", it / 1000.0) } ?: ""

/**
 * P5 duty card: server-backed online/offline toggle (the UI never lies - until the
 * backend acks, the switch stays off and the verbatim error shows).
 */
@Composable
fun DriverDutyCard(
    state: DriverUiState,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(
                    if (state.online) R.string.map_duty_online else R.string.map_duty_offline,
                ),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { testTag = "duty_state" },
            )
            Switch(
                checked = state.online,
                onCheckedChange = onToggle,
                enabled = !state.dutySyncing,
                modifier = Modifier.semantics { testTag = "duty_toggle" },
            )
            if (state.dutyError != null) {
                Text(
                    text = stringResource(R.string.driver_duty_error, state.dutyError),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "duty_error" },
                )
            }
            Text(
                text = stringResource(R.string.driver_signin_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "driver_signin_hint" },
            )
        }
    }
}

/**
 * P5 dispatch board (on duty): REQUESTED rides closest first; tap = single-winner
 * accept claim (409 already_accepted renders verbatim if another driver won).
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
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.driver_offers_title),
                style = MaterialTheme.typography.titleSmall,
            )
            if (state.offers.isEmpty()) {
                Text(
                    text = stringResource(R.string.driver_no_offers),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "driver_no_offers" },
                )
            }
            state.offers.forEach { offer ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onAccept(offer.id) }
                        .semantics { testTag = "offer_${offer.id}" },
                ) {
                    Text(
                        text = stringResource(R.string.driver_offer_pickup, offer.pickupName ?: "?"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = stringResource(
                                R.string.driver_offer_meta,
                                offer.rideType,
                                driverMoney(offer.quote.amountMinor, offer.quote.currency),
                                driverDistance(offer.distanceMeters),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(R.string.driver_offer_accept),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            if (state.offersError != null) {
                Text(
                    text = stringResource(R.string.driver_offers_error, state.offersError),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "driver_offers_error" },
                )
            }
        }
    }
}

/**
 * P5 active trip card: driver-owned actions per machine state
 * (ACCEPTED -> arrive, ARRIVED -> start, IN_PROGRESS -> complete, COMPLETED shown).
 * P8-1: cancel (ACCEPTED/ARRIVED, fee-free for the rider) opens the bundle's driver
 * reason step when the catalog is non-empty - a reason is REQUIRED then; with an empty
 * catalog the cancel sends no body. Errors render VERBATIM.
 *
 * P8-2: after COMPLETED a rate-the-rider step (stars + optional comment, NO tip field -
 * the server refuses driver tips with 400 invalid_tip) replaces itself with the
 * read-only myRating once submitted; rating errors render VERBATIM.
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
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.driver_trip_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = ride.status,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { testTag = "trip_status_driver" },
            )
            Text(
                text = stringResource(R.string.driver_trip_pickup, ride.pickupName ?: "?"),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { testTag = "driver_trip_pickup" },
            )
            Text(
                text = stringResource(R.string.driver_trip_dropoff, ride.dropoffName ?: "?"),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { testTag = "driver_trip_dropoff" },
            )
            Text(
                text = stringResource(
                    R.string.driver_trip_fare,
                    driverMoney(ride.quote.amountMinor, ride.quote.currency),
                    ride.quote.mode,
                ),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "driver_trip_fare" },
            )
            ride.note?.let {
                Text(
                    text = stringResource(R.string.driver_trip_note, it),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            HorizontalDivider()
            // P8-5: the server's deviation verdict from the mid-trip position ping.
            if (state.deviationNotice) {
                Text(
                    text = stringResource(R.string.driver_deviation_notice),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "driver_deviation_notice" },
                )
            }
            val cancelable = ride.status == "ACCEPTED" || ride.status == "ARRIVED"
            if (state.pinStepOpen && ride.status == "ARRIVED") {
                // P8-5 pickup-PIN gate: the server refused the plain start (pin_required).
                Text(
                    text = stringResource(R.string.driver_pin_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { testTag = "driver_pin_title" },
                )
                TextField(
                    value = state.pinInput,
                    onValueChange = onPinInput,
                    label = { Text(stringResource(R.string.driver_pin_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "driver_pin_input" },
                )
                Button(
                    onClick = onPinConfirm,
                    enabled = !state.acting && state.pinInput.length == 6,
                    modifier = Modifier.semantics { testTag = "driver_pin_confirm" },
                ) { Text(stringResource(R.string.driver_pin_confirm)) }
                Button(
                    onClick = onPinDismiss,
                    enabled = !state.acting,
                    modifier = Modifier.semantics { testTag = "driver_pin_dismiss" },
                ) { Text(stringResource(R.string.driver_pin_dismiss)) }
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
                        Button(
                            onClick = { onAction(DriverAction.ARRIVE) },
                            enabled = !state.acting,
                            modifier = Modifier.semantics { testTag = "trip_arrive" },
                        ) { Text(stringResource(R.string.driver_arrive)) }
                        DriverCancelButton(state = state, onCancelTapped = onCancelTapped)
                    }
                    "ARRIVED" -> {
                        Button(
                            onClick = { onAction(DriverAction.START) },
                            enabled = !state.acting,
                            modifier = Modifier.semantics { testTag = "trip_start" },
                        ) { Text(stringResource(R.string.driver_start)) }
                        DriverCancelButton(state = state, onCancelTapped = onCancelTapped)
                    }
                    "IN_PROGRESS" -> Button(
                        onClick = { onAction(DriverAction.COMPLETE) },
                        enabled = !state.acting,
                        modifier = Modifier.semantics { testTag = "trip_complete" },
                    ) { Text(stringResource(R.string.driver_complete)) }
                    "COMPLETED" -> Text(
                        text = stringResource(R.string.driver_completed),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { testTag = "driver_completed" },
                    )
                }
            }
            // ---- P8-5 chat + share (every non-terminal state; transcript stays readable) ----
            if (ride.status != "COMPLETED") {
                HorizontalDivider()
                if (state.chatOpen) {
                    DriverChatStep(
                        state = state,
                        onInput = onChatInput,
                        onSend = onChatSend,
                        onClose = onChatClose,
                    )
                } else {
                    OutlinedButton(
                        onClick = onChatOpen,
                        modifier = Modifier.semantics { testTag = "driver_chat_open" },
                    ) {
                        Text(stringResource(R.string.driver_chat_action))
                    }
                }
                if (state.shareToken == null) {
                    OutlinedButton(
                        onClick = onShareTapped,
                        enabled = !state.shareBusy,
                        modifier = Modifier.semantics { testTag = "driver_share_open" },
                    ) {
                        Text(
                            text = stringResource(
                                if (state.shareBusy) R.string.trip_share_busy else R.string.trip_share_action,
                            ),
                        )
                    }
                } else {
                    Text(
                        text = state.shareUrl ?: "/v1/share/${state.shareToken}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "driver_share_url" },
                    )
                    Text(
                        text = stringResource(R.string.trip_share_note),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "driver_share_note" },
                    )
                }
                if (state.shareError != null) {
                    Text(
                        text = stringResource(R.string.trip_share_error, state.shareError),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "driver_share_error" },
                    )
                }
            }
            // ---- P8-2 rate-the-rider (COMPLETED only; myRating read-only once rated) ----
            if (ride.status == "COMPLETED") {
                HorizontalDivider()
                val myRating = state.takeIf { it.ratedRideId == ride.id }?.myRating
                if (myRating != null) {
                    Text(
                        text = stringResource(R.string.driver_my_rating, myRating.stars),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.semantics { testTag = "driver_my_rating" },
                    )
                    myRating.comment?.let {
                        Text(
                            text = stringResource(R.string.driver_my_rating_comment, it),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { testTag = "driver_my_rating_comment" },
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
                    Button(
                        onClick = onRateTapped,
                        enabled = !state.ratingSubmitting,
                        modifier = Modifier.semantics { testTag = "driver_rate_open" },
                    ) {
                        Text(stringResource(R.string.driver_rate_action))
                    }
                }
                if (state.ratingError != null) {
                    Text(
                        text = stringResource(R.string.driver_rate_error, state.ratingError),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "driver_rating_error" },
                    )
                }
            }
            if (state.actionError != null) {
                Text(
                    text = stringResource(R.string.driver_action_error, state.actionError),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "driver_action_error" },
                )
            }
        }
    }
}

/** P8-1: secondary cancel affordance (ACCEPTED/ARRIVED) - opens the reason step when configured. */
@Composable
private fun DriverCancelButton(state: DriverUiState, onCancelTapped: () -> Unit) {
    OutlinedButton(
        onClick = onCancelTapped,
        enabled = !state.acting,
        modifier = Modifier.semantics { testTag = "trip_cancel_driver" },
    ) {
        Text(stringResource(R.string.driver_cancel))
    }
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
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "trip_cancel_reasons_title_driver" },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        state.cancelReasons.forEachIndexed { index, reason ->
            FilterChip(
                selected = state.selectedCancelReason == reason,
                onClick = { onSelectReason(reason) },
                label = { Text(reason) },
                modifier = Modifier.semantics { testTag = "trip_cancel_reason_$index" },
            )
        }
    }
    Button(
        onClick = onConfirm,
        enabled = state.selectedCancelReason != null && !state.acting,
        modifier = Modifier.semantics { testTag = "trip_cancel_confirm_driver" },
    ) {
        Text(stringResource(R.string.cancel_confirm))
    }
    OutlinedButton(
        onClick = onDismiss,
        enabled = !state.acting,
        modifier = Modifier.semantics { testTag = "trip_cancel_dismiss_driver" },
    ) {
        Text(stringResource(R.string.driver_cancel_back))
    }
}

/** Star glyph for the 1..5 row (filled vs hollow by selection). */
private fun driverStarGlyph(index: Int, stars: Int): String = if (index <= stars) "★" else "☆"

/**
 * P8-2 driver rate step: 5-star row + optional comment (<= 200 code points with a
 * counter). DELIBERATELY NO tip field - the server refuses driver tips (400
 * invalid_tip); the honest client never sends one. Submit -> verbatim errors.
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
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "driver_rate_title" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (1..5).forEach { index ->
            Text(
                text = driverStarGlyph(index, state.ratingStars),
                style = MaterialTheme.typography.headlineSmall,
                color = if (index <= state.ratingStars) {
                    MaterialTheme.colorScheme.primary
                } else {
                    Color.Gray
                },
                modifier = Modifier
                    .clickable { onStars(index) }
                    .semantics { testTag = "driver_rating_star_$index" },
            )
        }
    }
    TextField(
        value = state.ratingComment,
        onValueChange = onComment,
        singleLine = true,
        placeholder = { Text(stringResource(R.string.driver_rate_comment_hint)) },
        modifier = Modifier.fillMaxWidth().semantics { testTag = "driver_rating_comment" },
    )
    Text(
        text = stringResource(
            R.string.driver_rate_comment_counter,
            BookingUiMapper.codePoints(state.ratingComment),
        ),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { testTag = "driver_rating_comment_counter" },
    )
    Button(
        onClick = onSubmit,
        enabled = state.ratingStars in 1..5 && !state.ratingSubmitting,
        modifier = Modifier.semantics { testTag = "driver_rating_submit" },
    ) {
        Text(stringResource(R.string.driver_rate_submit))
    }
    OutlinedButton(
        onClick = onDismiss,
        enabled = !state.ratingSubmitting,
        modifier = Modifier.semantics { testTag = "driver_rating_dismiss" },
    ) {
        Text(stringResource(R.string.driver_rate_later))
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
 * P8-5 driver chat step (mirror of the rider's ChatStep): the persisted transcript
 * (seq-ascending, honest reconnecting note while the WS gateway is down - messages
 * still send via REST) + the input with the 500-code-point cap. The driver's own
 * messages say "You"; the counterparty is the rider. Errors render VERBATIM.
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
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { testTag = "driver_chat_title" },
    )
    if (!state.chatLive) {
        Text(
            text = stringResource(R.string.driver_chat_reconnecting),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { testTag = "driver_chat_reconnecting" },
        )
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 220.dp)
            .semantics { testTag = "driver_chat_messages" },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (state.chatMessages.isEmpty()) {
            Text(
                text = stringResource(R.string.driver_chat_empty),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        state.chatMessages.forEach { msg ->
            val sender = if (msg.senderRole == "DRIVER") {
                stringResource(R.string.driver_chat_me)
            } else {
                stringResource(R.string.driver_chat_rider)
            }
            Text(
                text = "$sender: ${msg.body}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { testTag = "driver_chat_msg_${msg.seq}" },
            )
        }
    }
    TextField(
        value = state.chatInput,
        onValueChange = onInput,
        label = { Text(stringResource(R.string.driver_chat_hint)) },
        modifier = Modifier
            .fillMaxWidth()
            .semantics { testTag = "driver_chat_input" },
    )
    Button(
        onClick = onSend,
        enabled = state.chatInput.isNotBlank() && !state.chatSending,
        modifier = Modifier.semantics { testTag = "driver_chat_send" },
    ) {
        Text(stringResource(R.string.driver_chat_send))
    }
    Button(
        onClick = onClose,
        modifier = Modifier.semantics { testTag = "driver_chat_close" },
    ) {
        Text(stringResource(R.string.driver_chat_close))
    }
    if (state.chatError != null) {
        Text(
            text = stringResource(R.string.driver_chat_error, state.chatError),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { testTag = "driver_chat_error" },
        )
    }
}
