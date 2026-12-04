package com.ridehailing.core.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.network.WalletHistoryItemDto
import com.ridehailing.core.ui.MonoBanner
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoCard
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoDisplay
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoInput
import com.ridehailing.core.ui.MonoTitle
import java.util.Locale

/**
 * Rider wallet tab (P7-3; ux-overhaul board-07): black balance card (POINTS + held),
 * limits/fees from the signed config bundle (P7-1 wallet section), points transfer by
 * phone ("Send"), ledger history as Recent-activity rows. Top-up v1 is admin credit
 * only - the honest note stays on screen until vouchers/cash agents land with the
 * provider work; the board's "Request"/"Scan QR" actions have NO backend client and are
 * therefore not faked as dead buttons.
 *
 * Money is minor units (integral points); server errors surface VERBATIM (code +
 * message) exactly like the auth surface - the backend is the authority.
 */
@Composable
fun WalletScreen(modifier: Modifier = Modifier) {
    val vm: WalletViewModel = hiltViewModel()
    val state by vm.state.collectAsState()
    var showTransfer by rememberSaveable { mutableStateOf(true) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .semantics { testTag = "wallet_screen" },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.wallet_title), style = MonoTitle)

        if (!state.signedIn) {
            MonoCard {
                Text(
                    text = stringResource(R.string.wallet_sign_in_prompt),
                    style = MonoBody,
                )
            }
            return@Column
        }

        if (state.loading) {
            LinearProgressIndicator(
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "wallet_busy" },
            )
        }

        // Board-07 order: title -> black balance card -> action chips -> limits/fees
        // -> the active form (Send / Top up explainer) -> recent activity.
        BalanceCard(state.balances?.balances?.get("POINTS"), state.balances?.heldMinor ?: 0L)

        // Board-07 action chips: "Send" toggles the transfer form; "Top up" reveals the
        // honest top-up explainer. No dead buttons - both drive real, existing surfaces.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MonoChip(
                text = stringResource(R.string.wallet_topup_title),
                selected = !showTransfer,
                onClick = { showTransfer = false },
                testTag = "wallet_action_topup",
            )
            MonoChip(
                text = stringResource(R.string.wallet_transfer_title),
                selected = showTransfer,
                onClick = { showTransfer = true },
                testTag = "wallet_action_send",
            )
        }

        LimitsCard(state.config)

        state.error?.let { e ->
            Text(
                text = "${e.code}: ${e.message}",
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "wallet_error" },
            )
        }

        if (showTransfer) {
            TransferCard(vm, state.transferInFlight, state.lastTransfer)
        } else {
            MonoBanner(
                text = stringResource(R.string.wallet_topup_note),
                testTag = "wallet_topup_banner",
            )
        }

        HistoryCard(state.history)
    }
}

/** Board-07: ink card, tabular balance, held line beneath. */
@Composable
private fun BalanceCard(pointsMinor: Long?, heldMinor: Long) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shadowElevation = 6.dp,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { testTag = "wallet_balance" },
    ) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.wallet_balance), style = MonoBody)
            Text(
                text = "${pointsMinor ?: 0L} ${stringResource(R.string.wallet_points)}",
                style = MonoDisplay,
                fontWeight = FontWeight.W800,
            )
            if (heldMinor > 0L) {
                Text(
                    text = "${stringResource(R.string.wallet_held)}: $heldMinor ${stringResource(R.string.wallet_points)}",
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.72f),
                    modifier = Modifier.semantics { testTag = "wallet_held" },
                )
            }
        }
    }
}

@Composable
private fun LimitsCard(config: com.ridehailing.core.data.network.DeviceWalletConfig?) {
    MonoCard(modifier = Modifier.semantics { testTag = "wallet_limits" }) {
        Text(stringResource(R.string.wallet_limits_title), style = MonoBodyStrong)
        Spacer(Modifier.height(4.dp))
        if (config == null) {
            Text(stringResource(R.string.wallet_limits_unavailable), style = MonoBody, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text(
                text = stringResource(R.string.wallet_transfer_fee, percentLabel(config.transferFeeBps)),
                style = MonoBody,
            )
            Text(
                text = stringResource(R.string.wallet_min_transfer, config.minTransferMinor.toString()),
                style = MonoBody,
            )
            Text(
                text = stringResource(R.string.wallet_daily_limit, config.dailyTransferLimitMinor.toString()),
                style = MonoBody,
            )
        }
    }
}

@Composable
private fun TransferCard(
    vm: WalletViewModel,
    inFlight: Boolean,
    last: com.ridehailing.core.data.network.WalletTransferResultDto?,
) {
    var phone by rememberSaveable { mutableStateOf("") }
    var amount by rememberSaveable { mutableStateOf("") }
    var note by rememberSaveable { mutableStateOf("") }

    MonoCard {
        Text(stringResource(R.string.wallet_transfer_title), style = MonoBodyStrong)
        Spacer(Modifier.height(8.dp))
        MonoInput(
            value = phone,
            onValueChange = { phone = it },
            label = stringResource(R.string.wallet_transfer_to),
            modifier = Modifier.semantics { testTag = "wallet_transfer_phone" },
        )
        MonoInput(
            value = amount,
            onValueChange = { amount = it.filter { c -> c.isDigit() } },
            label = stringResource(R.string.wallet_transfer_amount),
            modifier = Modifier.semantics { testTag = "wallet_transfer_amount" },
        )
        MonoInput(
            value = note,
            onValueChange = { note = it },
            label = stringResource(R.string.wallet_transfer_note),
            modifier = Modifier.semantics { testTag = "wallet_transfer_note" },
        )
        Spacer(Modifier.height(6.dp))
        MonoButton(
            text = stringResource(R.string.wallet_transfer_do),
            onClick = {
                val minor = amount.toLongOrNull() ?: 0L
                vm.transfer(phone, minor, note)
            },
            enabled = !inFlight && phone.isNotBlank() && (amount.toLongOrNull() ?: 0L) > 0,
            modifier = Modifier.semantics { testTag = "wallet_transfer_submit" },
        )
        last?.let {
            Text(
                text = stringResource(
                    R.string.wallet_transfer_ok,
                    it.receiverGotMinor.toString(),
                    it.feeMinor.toString(),
                    it.balanceMinor.toString(),
                ),
                style = MonoBody,
                modifier = Modifier
                    .semantics { testTag = "wallet_transfer_ok" }
                    .padding(top = 6.dp),
            )
        }
    }
}

/** Board-07 Recent activity: icon tile (arrow up/down/neutral), reason, amount tabular. */
@Composable
private fun HistoryCard(items: List<WalletHistoryItemDto>) {
    MonoCard(modifier = Modifier.semantics { testTag = "wallet_history" }) {
        Text(stringResource(R.string.wallet_history_title), style = MonoBodyStrong)
        Spacer(Modifier.height(6.dp))
        if (items.isEmpty()) {
            Text(stringResource(R.string.wallet_history_empty), style = MonoBody, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            items.forEachIndexed { index, item ->
                if (index > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 6.dp))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "wallet_history_row" },
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            val glyph = when (item.direction) {
                                "DEBIT" -> com.ridehailing.core.ui.MonoIcons.Navigate
                                else -> com.ridehailing.core.ui.MonoIcons.Download
                            }
                            androidx.compose.material3.Icon(
                                glyph,
                                contentDescription = item.reason,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.reason, style = MonoBodyStrong, maxLines = 1)
                        Text(
                            text = formatWhen(item.createdAtEpochSec),
                            style = com.ridehailing.core.ui.MonoCaption,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val sign = if (item.direction == "DEBIT") "-" else "+"
                    Text(
                        text = "$sign${item.amountMinor}",
                        style = MonoBodyStrong,
                    )
                }
            }
        }
    }
}

/** bps -> a plain percent label (250 bps -> "2.5%", 0 -> "0%"). */
private fun percentLabel(bps: Int): String {
    val percent = bps / 100.0
    val raw = if (percent == percent.toLong().toDouble()) {
        percent.toLong().toString()
    } else {
        String.format(Locale.US, "%.1f", percent)
    }
    return "$raw%"
}

/** Epoch-sec -> "2026-11-28 12:34" UTC-ish label (locale-stable, no timezone surprises). */
private fun formatWhen(epochSec: Long): String =
    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        .format(java.util.Date(epochSec * 1000))
