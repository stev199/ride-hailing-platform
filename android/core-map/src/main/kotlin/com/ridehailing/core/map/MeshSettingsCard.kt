package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
 * diagnostics card, rendered in the apps' settings slots.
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.mesh_title),
                style = MaterialTheme.typography.titleMedium,
            )
            if (!driverMode) {
                ToggleRow(
                    label = stringResource(R.string.mesh_use_offline),
                    description = stringResource(R.string.mesh_use_offline_desc),
                    checked = consent.riderUseOfflineNetwork,
                    tag = "mesh_toggle_rider_use",
                    onChange = viewModel::setRiderUseOfflineNetwork,
                )
            } else {
                ToggleRow(
                    label = stringResource(R.string.mesh_accept_offline),
                    description = stringResource(R.string.mesh_accept_offline_desc),
                    checked = consent.driverAcceptOfflineRiders,
                    tag = "mesh_toggle_driver_accept",
                    onChange = viewModel::setDriverAcceptOfflineRiders,
                )
                ToggleRow(
                    label = stringResource(R.string.mesh_relay),
                    description = stringResource(R.string.mesh_relay_desc),
                    checked = consent.driverRelayForOthers,
                    tag = "mesh_toggle_driver_relay",
                    onChange = viewModel::setDriverRelayForOthers,
                )
                ToggleRow(
                    label = stringResource(R.string.mesh_relay_charging),
                    description = stringResource(R.string.mesh_relay_charging_desc),
                    checked = consent.relayOnlyWhileCharging,
                    tag = "mesh_toggle_relay_charging",
                    onChange = viewModel::setRelayOnlyWhileCharging,
                )
                Text(
                    text = stringResource(R.string.mesh_relay_cap, consent.relayDailyCap),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(R.string.mesh_honesty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ToggleRow(
    label: String,
    description: String,
    checked: Boolean,
    tag: String,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { testTag = tag },
        )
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.mesh_diag_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(
                        when (health) {
                            MeshHealth.OFFLINE_NO_PEERS -> R.string.mesh_diag_health_offline
                            MeshHealth.DEGRADED -> R.string.mesh_diag_health_degraded
                            MeshHealth.HEALTHY -> R.string.mesh_diag_health_healthy
                        }
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = when (health) {
                        MeshHealth.OFFLINE_NO_PEERS -> MaterialTheme.colorScheme.onSurfaceVariant
                        MeshHealth.DEGRADED -> MaterialTheme.colorScheme.error
                        MeshHealth.HEALTHY -> MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.semantics { testTag = "mesh_health_badge" },
                )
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
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DiagRow(label: String, value: Int) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(
            value.toString(),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { testTag = "mesh_diag_$label" },
        )
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
