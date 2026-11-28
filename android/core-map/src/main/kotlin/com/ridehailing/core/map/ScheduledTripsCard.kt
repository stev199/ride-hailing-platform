package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * P8-3 scheduled-rides card: the rider's booking INTENTs (SCHEDULED now, plus
 * DISPATCHED/terminal history rows) with the two before-dispatch actions - fee-free
 * cancel and inline reschedule (minutes-from-now; the server re-validates the
 * window and errors surface VERBATIM: scheduled_not_editable /
 * scheduled_not_cancellable / scheduled_too_soon / scheduled_too_far). Honest scope
 * notes render in the card: a DISPATCHED row links the real ride; DISPATCH_FAILED
 * rows say the trip never entered the pool.
 */
private val pickupFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d HH:mm").withZone(ZoneOffset.UTC)

private fun statusLabelRes(status: String): Int = when (status) {
    "SCHEDULED" -> R.string.scheduled_status_SCHEDULED
    "DISPATCHED" -> R.string.scheduled_status_DISPATCHED
    "CANCELLED_BY_RIDER" -> R.string.scheduled_status_CANCELLED
    "CANCELLED_BY_ADMIN" -> R.string.scheduled_status_CANCELLED
    "DISPATCH_FAILED" -> R.string.scheduled_status_DISPATCH_FAILED
    else -> R.string.scheduled_status_SCHEDULED
}

@Composable
fun ScheduledTripsCard(
    state: BookingUiState,
    onCancel: (String) -> Unit,
    onReschedule: (String) -> Unit,
    onEditMinutes: (String) -> Unit,
    onApplyReschedule: () -> Unit,
    onDismissEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.scheduledList.isEmpty() && state.scheduledActionError == null) return
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.scheduled_title), style = MaterialTheme.typography.titleSmall)

            state.scheduledActionError?.let { err ->
                Text(
                    text = stringResource(R.string.scheduled_action_error, err),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "scheduled_action_error" },
                )
            }

            state.scheduledList.take(5).forEach { sr ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(
                            R.string.scheduled_row,
                            pickupFormatter.format(Instant.ofEpochSecond(sr.scheduledForEpochSec)),
                            sr.city,
                            sr.rideType,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { testTag = "scheduled_row_${sr.id}" },
                    )
                    Text(
                        text = stringResource(statusLabelRes(sr.status)),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "scheduled_status_${sr.id}" },
                    )
                    if (sr.status == "DISPATCHED" && sr.rideId != null) {
                        Text(
                            text = stringResource(R.string.scheduled_dispatched_note),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (sr.status == "DISPATCH_FAILED") {
                        Text(
                            text = stringResource(R.string.scheduled_failed_note, sr.attempts),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (sr.status == "SCHEDULED") {
                        if (state.editingScheduledId == sr.id) {
                            TextField(
                                value = state.editMinutes,
                                onValueChange = onEditMinutes,
                                singleLine = true,
                                placeholder = { Text(stringResource(R.string.scheduled_edit_minutes_hint)) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics { testTag = "scheduled_edit_minutes_${sr.id}" },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = onApplyReschedule,
                                    enabled = (state.editMinutes.toLongOrNull() ?: 0L) > 0,
                                    modifier = Modifier.semantics { testTag = "scheduled_apply_${sr.id}" },
                                ) {
                                    Text(stringResource(R.string.scheduled_apply))
                                }
                                OutlinedButton(
                                    onClick = onDismissEdit,
                                    modifier = Modifier.semantics { testTag = "scheduled_dismiss_${sr.id}" },
                                ) {
                                    Text(stringResource(R.string.scheduled_dismiss))
                                }
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { onReschedule(sr.id) },
                                    modifier = Modifier.semantics { testTag = "scheduled_reschedule_${sr.id}" },
                                ) {
                                    Text(stringResource(R.string.scheduled_reschedule))
                                }
                                OutlinedButton(
                                    onClick = { onCancel(sr.id) },
                                    modifier = Modifier.semantics { testTag = "scheduled_cancel_${sr.id}" },
                                ) {
                                    Text(stringResource(R.string.scheduled_cancel))
                                }
                            }
                        }
                    }
                }
            }

            if (state.scheduledList.isEmpty() && state.scheduledActionError != null) {
                Text(
                    text = stringResource(R.string.scheduled_empty),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "scheduled_empty" },
                )
            }
        }
    }
}
