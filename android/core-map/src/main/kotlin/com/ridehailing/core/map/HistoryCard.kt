package com.ridehailing.core.map

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoButtonVariant
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoTitle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * P9-5 ride history (ux-overhaul board-06 Activity tab): filterable ride history over
 * the local-first Room flow, PDF receipt re-download shared via FileProvider (no
 * storage permission), and the honest rebook prefill (the ride's endpoints land in
 * local recents; the card SAYS so instead of pretending a cross-tab booking handoff).
 *
 * Board-06 look: filter chip rows (mono pills), then one card per ride — "A → B"
 * strong route line, date · status caption, tabular price + status chip right, and the
 * Rebook / Receipt actions as mono chips.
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

    Column(modifier = modifier.fillMaxWidth().semantics { testTag = "history_card" }) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            Text(
                text = stringResource(if (driverMode) R.string.history_title_driver else R.string.history_title),
                style = MonoTitle,
                modifier = Modifier.semantics { testTag = "history_title" },
            )
        }

        // Status chips: all / completed / cancelled.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 16.dp)) {
            MonoChip(
                text = stringResource(R.string.history_filter_all),
                selected = draftStatus == null,
                onClick = { draftStatus = null },
                testTag = "history_filter_all",
            )
            HistoryViewModel.STATUS_CHIPS.forEach { chip ->
                MonoChip(
                    text = stringResource(
                        if (chip == "COMPLETED") R.string.history_filter_completed
                        else R.string.history_filter_cancelled,
                    ),
                    selected = draftStatus == chip,
                    onClick = { draftStatus = chip },
                    testTag = "history_filter_${chip.lowercase()}",
                )
            }
        }

        // Window chips: all time / 7d / 30d.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            MonoChip(
                text = stringResource(R.string.history_window_all),
                selected = draftWindow == null,
                onClick = { draftWindow = null },
                testTag = "history_window_all",
            )
            HistoryViewModel.WINDOW_CHIPS.forEach { days ->
                MonoChip(
                    text = stringResource(R.string.history_window_days, days),
                    selected = draftWindow == days,
                    onClick = { draftWindow = days },
                    testTag = "history_window_${days}d",
                )
            }
        }

        if (state.syncing) {
            Text(
                text = stringResource(R.string.history_syncing),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .semantics { testTag = "history_syncing" },
            )
        }
        // Verbatim wire codes (receipt_not_ready / receipt_forbidden / network_error).
        if (state.receiptError != null) {
            Text(
                text = stringResource(R.string.history_receipt_failed, state.receiptError ?: ""),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .semantics { testTag = "history_receipt_error" },
            )
        }
        if (state.rebookSeeded != null) {
            Text(
                text = stringResource(R.string.history_rebook_seeded, state.rebookSeeded ?: ""),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .semantics { testTag = "history_rebook_note" },
            )
            LaunchedEffect(state.rebookSeeded) { viewModel.consumeRebookNotice() }
        }

        if (state.rows.isEmpty()) {
            Text(
                text = stringResource(R.string.history_empty),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .semantics { testTag = "history_empty" },
            )
        } else {
            state.rows.take(HISTORY_ROW_LIMIT).forEach { ride ->
                val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${ride.pickupLabel} → ${ride.dropoffLabel}",
                                style = MonoBodyStrong,
                                fontWeight = FontWeight.W700,
                            )
                            Text(
                                text = fmt.format(Date(ride.createdAtMs)) + " · " + ride.status.name,
                                style = MonoCaption,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            ride.fareMinor?.let { fare ->
                                Text(
                                    text = (ride.currency ?: "") + " " + "%.2f".format(fare / 100.0),
                                    style = MonoBodyStrong,
                                )
                            }
                            StatusPill(status = ride.status)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                        // Local val: serverId is a cross-module nullable - no smart cast.
                        val serverId = ride.serverId
                        if (serverId != null && ride.status == RideStatus.COMPLETED) {
                            MonoChip(
                                text = stringResource(R.string.history_receipt),
                                onClick = { viewModel.requestReceipt(serverId) },
                                testTag = "history_receipt_$serverId",
                            )
                        }
                        if (!driverMode && (ride.status == RideStatus.COMPLETED || ride.status == RideStatus.CANCELLED)) {
                            MonoChip(
                                text = stringResource(R.string.history_rebook),
                                onClick = { viewModel.rebookFromRide(ride) },
                                testTag = "history_rebook_${ride.rideId}",
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }

        // Apply commits the draft filters server-side + client-side (kept explicit -
        // the filters are server queries, not client-only list filters).
        MonoButton(
            text = stringResource(R.string.history_apply),
            onClick = {
                viewModel.applyFilters(statusFilter = draftStatus, windowDays = draftWindow, driverMode = driverMode)
            },
            variant = MonoButtonVariant.SECONDARY,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .semantics { testTag = "history_apply" },
        )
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

/** Mono status pill (board-06): surface-2 block, caption W700. */
@Composable
private fun StatusPill(status: RideStatus) {
    androidx.compose.material3.Surface(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text(
            text = status.name,
            style = MonoCaption,
            fontWeight = FontWeight.W700,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

private const val HISTORY_ROW_LIMIT = 8
