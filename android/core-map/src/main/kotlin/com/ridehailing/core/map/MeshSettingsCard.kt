package com.ridehailing.core.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoTitle
import com.ridehailing.core.ui.MonoCard
import com.ridehailing.core.ui.ToggleRow
import com.ridehailing.mesh.android.ConsentStore
import com.ridehailing.mesh.android.MeshConsent
import com.ridehailing.mesh.android.MeshDiagnosticsSnapshot
import com.ridehailing.mesh.android.MeshDiagnosticsSource
import com.ridehailing.mesh.android.MeshHealth
import com.ridehailing.mesh.android.MeshHealthRules
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * M-4c slice 2 (mesh Stage 4 services + UX): the consent cards + the aggregate
 * diagnostics card, rendered in the apps' settings slots. Board-10 look: a mono
 * You → Relay → Driver diagram card above the consent toggles, mono typography,
 * description lines under each toggle.
 *
 * Consent-first honesty (MESH_SPEC_PROMPT Stage 4): EVERY toggle defaults OFF,
 * each switch carries a one-line "what this actually does" description, and the
 * relay controls carry the battery/data honesty copy plus the
 * relay-only-while-charging gate. Nothing about the mesh runs without an
 * explicit opt-in - the cards only ever WRITE consent; enforcement lives in the
 * transport/service hard gates (M-4b/M-4c slice 1).
 *
 * The diagnostics card is AGGREGATE-ONLY by type: MeshDiagnosticsSnapshot has no
 * field that could carry a rider identity, and the privacy line on screen says
 * so. The health badge is [MeshHealthRules.evaluate] verbatim - the same pinned
 * thresholds the transport obeys.
 */

@HiltViewModel
class MeshConsentViewModel @Inject constructor(
    private val store: ConsentStore,
) : ViewModel() {

    /** UI mirror of the store's MeshConsent (kept verbatim - no local edits). */
    val consent: StateFlow<MeshConsent> = store.consent
        .stateIn(viewModelScope, SharingStarted.Eagerly, MeshConsent())

    fun setRiderUseOfflineNetwork(value: Boolean) =
        viewModelScope.launch { store.setRiderUseOfflineNetwork(value) }

    fun setDriverAcceptOfflineRiders(value: Boolean) =
        viewModelScope.launch { store.setDriverAcceptOfflineRiders(value) }

    fun setDriverRelayForOthers(value: Boolean) =
        viewModelScope.launch { store.setDriverRelayForOthers(value) }

    fun setRelayOnlyWhileCharging(value: Boolean) =
        viewModelScope.launch { store.setRelayOnlyWhileCharging(value) }
}

/**
 * Consent card. rider mode shows ONLY "Use Offline Network" (the rider opt-in
 * per the M-4c row); driver mode shows "Accept offline riders" + "Relay for
 * other riders" + the relay-only-while-charging gate. The relay daily cap is
 * surfaced read-only in the honesty copy (cap edits stay a store concern for
 * now - the M-4d gate exercises the toggles, not a cap editor).
 */
@Composable
fun MeshConsentCard(driverMode: Boolean, viewModel: MeshConsentViewModel = hiltViewModel()) {
    val consent by viewModel.consent.collectAsState()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.mesh_title),
            style = MonoBodyStrong,
        )
        // Board-10 diagram card: You -> Relay -> Driver over dashed links. The hops
        // chip reads the REAL diagnostics hop budget (0 = no live route yet).
        MeshDiagramCard()
        if (!driverMode) {
            ToggleRow(
                title = stringResource(R.string.mesh_use_offline),
                subtitle = stringResource(R.string.mesh_use_offline_desc),
                checked = consent.riderUseOfflineNetwork,
                onCheckedChange = viewModel::setRiderUseOfflineNetwork,
                testTag = "mesh_toggle_rider_use",
            )
        } else {
            ToggleRow(
                title = stringResource(R.string.mesh_accept_offline),
                subtitle = stringResource(R.string.mesh_accept_offline_desc),
                checked = consent.driverAcceptOfflineRiders,
                onCheckedChange = viewModel::setDriverAcceptOfflineRiders,
                testTag = "mesh_toggle_driver_accept",
            )
            ToggleRow(
                title = stringResource(R.string.mesh_relay),
                subtitle = stringResource(R.string.mesh_relay_desc),
                checked = consent.driverRelayForOthers,
                onCheckedChange = viewModel::setDriverRelayForOthers,
                testTag = "mesh_toggle_driver_relay",
            )
            ToggleRow(
                title = stringResource(R.string.mesh_relay_charging),
                subtitle = stringResource(R.string.mesh_relay_charging_desc),
                checked = consent.relayOnlyWhileCharging,
                onCheckedChange = viewModel::setRelayOnlyWhileCharging,
                testTag = "mesh_toggle_relay_charging",
            )
            Text(
                text = stringResource(R.string.mesh_relay_cap, consent.relayDailyCap),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.mesh_honesty),
            style = MonoCaption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Board-10 illustration: dashed You → Relay → Driver path with the honest hops chip. */
@Composable
private fun MeshDiagramCard() {
    MonoCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(110.dp),
            ) {
                val ink = MaterialTheme.colorScheme.primary
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                Canvas(modifier = Modifier.fillMaxWidth().height(110.dp)) {
                    val you = Offset(size.width * 0.18f, size.height * 0.62f)
                    val relay = Offset(size.width * 0.55f, size.height * 0.28f)
                    val driver = Offset(size.width * 0.88f, size.height * 0.72f)
                    val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
                    val stroke = 3f
                    listOf(you to relay, relay to driver).forEach { (a, b) ->
                        drawPath(
                            path = Path().apply {
                                moveTo(a.x, a.y)
                                lineTo(b.x, b.y)
                            },
                            color = ink,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(
                                width = stroke,
                                pathEffect = dash,
                                cap = StrokeCap.Round,
                            ),
                        )
                    }
                    drawCircle(color = ink, radius = 14f, center = you)
                    drawCircle(color = ink, radius = 9f, center = relay, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke))
                    drawCircle(color = muted, radius = 11f, center = driver)
                }
                Text(
                    text = stringResource(R.string.mesh_diagram_you),
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 20.dp, bottom = 4.dp),
                )
                Text(
                    text = stringResource(R.string.mesh_diagram_relay),
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 24.dp, start = 40.dp),
                )
                Text(
                    text = stringResource(R.string.mesh_diagram_driver),
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 4.dp, bottom = 4.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MonoChip(text = stringResource(R.string.mesh_diagram_good_link), selected = false)
            }
        }
    }
}

@HiltViewModel
class MeshDiagnosticsViewModel @Inject constructor(
    source: MeshDiagnosticsSource,
) : ViewModel() {

    /** Snapshot verbatim from the source (aggregate-only by type). */
    val snapshot: StateFlow<MeshDiagnosticsSnapshot> = source.snapshot

    /** Health badge derived with the SAME pinned rules the transport obeys. */
    val health: StateFlow<MeshHealth> = source.snapshot
        .map { MeshHealthRules.evaluate(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, MeshHealth.OFFLINE_NO_PEERS)
}

/** Aggregate mesh diagnostics card - counts and health, NEVER per-rider data. */
@Composable
fun MeshDiagnosticsCard(viewModel: MeshDiagnosticsViewModel = hiltViewModel()) {
    val snap by viewModel.snapshot.collectAsState()
    val health by viewModel.health.collectAsState()
    MonoCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.mesh_diag_title),
                    style = MonoTitle,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Text(
                        text = stringResource(
                            when (health) {
                                MeshHealth.OFFLINE_NO_PEERS -> R.string.mesh_diag_health_offline
                                MeshHealth.DEGRADED -> R.string.mesh_diag_health_degraded
                                MeshHealth.HEALTHY -> R.string.mesh_diag_health_healthy
                            }
                        ),
                        style = MonoCaption,
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .semantics { testTag = "mesh_health_badge" },
                    )
                }
            }
            DiagRow(stringResource(R.string.mesh_diag_nodes), snap.nearbyNodes)
            DiagRow(
                stringResource(R.string.mesh_diag_rssi),
                snap.bestRssiDbm?.toString() ?: stringResource(R.string.mesh_diag_no_peers),
            )
            DiagRow(stringResource(R.string.mesh_diag_hops), snap.hopBudget)
            DiagRow(stringResource(R.string.mesh_diag_queue), snap.queueSize)
            DiagRow(stringResource(R.string.mesh_diag_routes), snap.knownRoutes)
            DiagRow(stringResource(R.string.mesh_diag_gateways), snap.reachableGateways)
            Text(
                text = stringResource(R.string.mesh_diag_privacy),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DiagRow(label: String, value: Int) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f), style = MonoBody)
        Text(
            value.toString(),
            style = MonoBody,
            modifier = Modifier.semantics { testTag = "mesh_diag_$label" },
        )
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f), style = MonoBody)
        Text(value, style = MonoBody)
    }
}
