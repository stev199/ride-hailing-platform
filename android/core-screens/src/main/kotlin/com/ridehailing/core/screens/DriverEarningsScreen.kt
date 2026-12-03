package com.ridehailing.core.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.wallet.EarningsAggregator
import com.ridehailing.core.ui.MonoBanner
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoCard
import com.ridehailing.core.ui.MonoDisplay
import com.ridehailing.core.ui.MonoTitle

/**
 * Driver earnings tab (P7-4; ux-overhaul board-07 card language): today/week summary on
 * an ink card split CASH vs WALLET, per-trip breakdown with derived commission (fare -
 * capture credit; pending rides show an honest "not credited yet" line), payout v1 =
 * read-only note (the payout queue is admin/provider work, no payout API exists yet).
 */
@Composable
fun DriverEarningsScreen(modifier: Modifier = Modifier) {
    val vm: DriverEarningsViewModel = hiltViewModel()
    val state by vm.state.collectAsState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .semantics { testTag = "earnings_screen" },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.earnings_title), style = MonoTitle)

        if (!state.signedIn) {
            MonoCard {
                Text(
                    text = stringResource(R.string.earnings_sign_in_prompt),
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
                    .semantics { testTag = "earnings_busy" },
            )
        }

        state.error?.let { e ->
            Text(
                text = "${e.code}: ${e.message}",
                style = MonoBody,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "earnings_error" },
            )
        }

        val s = state.summary
        if (s != null) {
            SummaryCard(s)

            MonoCard(
                modifier = Modifier.semantics { testTag = "earnings_breakdown" },
            ) {
                Text(stringResource(R.string.earnings_breakdown_title), style = MonoBodyStrong)
                Spacer(Modifier.height(6.dp))
                if (s.trips.isEmpty()) {
                    Text(stringResource(R.string.earnings_empty), style = MonoBody, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    s.trips.forEachIndexed { index, t ->
                        if (index > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 6.dp))
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { testTag = "earnings_row" },
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${t.city}/${t.rideType} · ${t.paymentMethod}",
                                    style = MonoBodyStrong,
                                )
                                Text(
                                    text = when {
                                        t.paymentMethod == "CASH" -> stringResource(R.string.earnings_cash_label)
                                        t.walletCreditMinor == null -> stringResource(R.string.earnings_credit_pending)
                                        t.commissionMinor > 0 ->
                                            stringResource(R.string.earnings_trip_commission, t.commissionMinor.toString())
                                        else -> stringResource(R.string.earnings_no_commission)
                                    },
                                    style = com.ridehailing.core.ui.MonoCaption,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = "${t.walletCreditMinor ?: t.fareMinor}",
                                style = MonoBodyStrong,
                            )
                        }
                    }
                }
            }

            MonoBanner(text = stringResource(R.string.earnings_payout_note), testTag = "earnings_payout_note")
        }
    }
}

/** Board-07: ink summary card — Today prominent with the tabular cash/wallet split, Week beneath. */
@Composable
private fun SummaryCard(s: EarningsAggregator.Summary) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shadowElevation = 6.dp,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { testTag = "earnings_summary" },
    ) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.earnings_today), style = MonoBody)
            Text(
                text = "${stringResource(R.string.earnings_cash)} ${s.todayCashMinor} · ${stringResource(R.string.earnings_wallet)} ${s.todayWalletMinor}",
                style = MonoDisplay,
                fontWeight = FontWeight.W800,
            )
            Text(
                text = stringResource(R.string.earnings_trips_count, s.todayTrips.toString()),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.72f),
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.24f))
            SummaryRow(stringResource(R.string.earnings_week), s.weekCashMinor, s.weekWalletMinor, s.weekTrips)
        }
    }
}

@Composable
private fun SummaryRow(period: String, cashMinor: Long, walletMinor: Long, trips: Int) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(period, style = MonoBodyStrong)
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = "${stringResource(R.string.earnings_cash)} $cashMinor · ${stringResource(R.string.earnings_wallet)} $walletMinor",
                style = MonoBodyStrong,
            )
            Text(
                text = stringResource(R.string.earnings_trips_count, trips.toString()),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.72f),
            )
        }
    }
}
