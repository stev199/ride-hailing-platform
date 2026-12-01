package com.ridehailing.core.map

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.db.RideStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * P9-5 android history card (rider settings slot + driver settings slot): filterable
 * ride history over the local-first Room flow, PDF receipt re-download shared via
 * FileProvider (no storage permission), and the honest rebook prefill (the ride's
 * endpoints land in local recents; the card SAYS so instead of pretending a
 * cross-tab booking handoff).
 *
 * Driver mode ([HistoryCard] with driverMode = true): the sync rides
 * /v1/driver/rides/history (r52f), the rows are the driver's trips, and the rebook
 * column is hidden (a driver does not book).
 *
 * Honest v1 scope notes ride in the HistoryViewModel KDoc: status + date-window
 * filters (server-side, mirrored client-side), NO type chip (the Room row model
 * carries no rideType column - the type filter stays admin-side, r52b).
 */
@Composable
fun HistoryCard(
    modifier: Modifier = Modifier,
    driverMode: Boolean = false,
    viewModel: HistoryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val ctx = LocalContext.current

    // Draft chips (Apply commits them server-side + client-side).
    var draftStatus by remember { mutableStateOf<String?>(null) }
    var draftWindow by remember { mutableStateOf<Int?>(null) }

    Card(modifier = modifier.fillMaxWidth().semantics { testTag = "history_card" }) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(if (driverMode) R.string.history_title_driver else R.string.history_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "history_title" },
            )
            Text(
                text = stringResource(if (driverMode) R.string.history_scope_driver else R.string.history_scope),
                style = MaterialTheme.typography.bodySmall,
            )

            // Status chips: all / completed / cancelled.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = draftStatus == null,
                    onClick = { draftStatus = null },
                    label = { Text(stringResource(R.string.history_filter_all)) },
                    modifier = Modifier.semantics { testTag = "history_filter_all" },
                )
                HistoryViewModel.STATUS_CHIPS.forEach { chip ->
                    FilterChip(
                        selected = draftStatus == chip,
                        onClick = { draftStatus = chip },
                        label = {
                            Text(
                                stringResource(
                                    if (chip == "COMPLETED") R.string.history_filter_completed
                                    else R.string.history_filter_cancelled,
                                ),
                            )
                        },
                        modifier = Modifier.semantics { testTag = "history_filter_${chip.lowercase()}" },
                    )
                }
            }

            // Window chips: all time / 7d / 30d.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = draftWindow == null,
                    onClick = { draftWindow = null },
                    label = { Text(stringResource(R.string.history_window_all)) },
                    modifier = Modifier.semantics { testTag = "history_window_all" },
                )
                HistoryViewModel.WINDOW_CHIPS.forEach { days ->
                    FilterChip(
                        selected = draftWindow == days,
                        onClick = { draftWindow = days },
                        label = { Text(stringResource(R.string.history_window_days, days)) },
                        modifier = Modifier.semantics { testTag = "history_window_${days}d" },
                    )
                }
            }

            Button(
                onClick = {
                    viewModel.applyFilters(statusFilter = draftStatus, windowDays = draftWindow, driverMode = driverMode)
                },
                modifier = Modifier.semantics { testTag = "history_apply" },
            ) {
                Text(stringResource(R.string.history_apply))
            }

            if (state.syncing) {
                Text(
                    text = stringResource(R.string.history_syncing),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "history_syncing" },
                )
            }
            // Verbatim wire codes (receipt_not_ready / receipt_forbidden / network_error).
            if (state.receiptError != null) {
                Text(
                    text = stringResource(R.string.history_receipt_failed, state.receiptError ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "history_receipt_error" },
                )
            }
            if (state.rebookSeeded != null) {
                Text(
                    text = stringResource(R.string.history_rebook_seeded, state.rebookSeeded ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "history_rebook_note" },
                )
                LaunchedEffect(state.rebookSeeded) { viewModel.consumeRebookNotice() }
            }

            if (state.rows.isEmpty()) {
                Text(
                    text = stringResource(R.string.history_empty),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "history_empty" },
                )
            } else {
                state.rows.take(HISTORY_ROW_LIMIT).forEach { ride ->
                    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
                    HorizontalDivider()
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "${ride.pickupLabel} > ${ride.dropoffLabel}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = fmt.format(Date(ride.createdAtMs)) + " - " +
                                stringResource(R.string.history_status_prefix) + " " +
                                ride.status.name +
                                (ride.fareMinor?.let { fare ->
                                    " - " + (ride.currency ?: "") + " " + "%.2f".format(fare / 100.0)
                                } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Local val: serverId is a cross-module nullable - no smart cast.
                            val serverId = ride.serverId
                            if (serverId != null && ride.status == RideStatus.COMPLETED) {
                                OutlinedButton(
                                    onClick = { viewModel.requestReceipt(serverId) },
                                    enabled = state.receiptBusyFor == null,
                                    modifier = Modifier.semantics { testTag = "history_receipt_$serverId" },
                                ) {
                                    Text(stringResource(R.string.history_receipt))
                                }
                            }
                            if (!driverMode && (ride.status == RideStatus.COMPLETED || ride.status == RideStatus.CANCELLED)) {
                                OutlinedButton(
                                    onClick = { viewModel.rebookFromRide(ride) },
                                    modifier = Modifier.semantics { testTag = "history_rebook_${ride.rideId}" },
                                ) {
                                    Text(stringResource(R.string.history_rebook))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Receipt share sheet: the r52c contract - the VM wrote the cache file, the card
    // shares it via FileProvider (no storage permission anywhere in the flow).
    val ready = state.receiptReady
    if (ready != null) {
        LaunchedEffect(ready) {
            runCatching {
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", ready)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(Intent.createChooser(send, ctx.getString(R.string.history_receipt)))
            }
            viewModel.consumeReceiptReady()
        }
    }
}

private const val HISTORY_ROW_LIMIT = 8
