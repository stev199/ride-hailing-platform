package com.ridehailing.mesh.android

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Mesh Stage 4 consent surface (MESH_SPEC_PROMPT: separate toggles, data-use
 * honesty, per-day relay cap). The spec names FOUR independent consent switches
 * plus a cap:
 *
 * - rider: "Use Offline Network" - the rider opts INTO mesh discovery/requests.
 * - driver: "Accept offline riders" - the driver app participates as an
 *   OFFLINE-BOOKABLE driver (beacons answered, quotes served over mesh).
 * - driver: "Relay for other riders" - the driver (or rider) forwards OTHER
 *   users' envelopes (GATEWAY_RELAY/RIDE_REQUEST) - the spec says rider relay is
 *   a rider opt-in, hence the toggle lives in this shared store too.
 * - "Relay only while charging" - a battery-honesty gate on the relay duty.
 * - relayDailyCap - per-day relay cap (0 = unlimited); the service stops
 *   relaying for the day when the cap is spent (counted elsewhere, enforced here
 *   by exposing the cap).
 *
 * ALL toggles default FALSE (consent-first: the mesh NEVER runs without an
 * explicit opt-in, and the rider-facing UX strings must say what each switch
 * actually does - no bundled consent).
 */
data class MeshConsent(
    val riderUseOfflineNetwork: Boolean = false,
    val driverAcceptOfflineRiders: Boolean = false,
    val driverRelayForOthers: Boolean = false,
    val relayOnlyWhileCharging: Boolean = false,
    val relayDailyCap: Int = 50,
) {
    /** The relay duty may run at all only when the driver opted in. */
    val relayEligible: Boolean get() = driverRelayForOthers
}

class ConsentStore(private val store: DataStore<Preferences>) {

    private object Keys {
        val RIDER_USE = booleanPreferencesKey("mesh_consent_rider_use_offline")
        val DRIVER_ACCEPT = booleanPreferencesKey("mesh_consent_driver_accept_offline")
        val DRIVER_RELAY = booleanPreferencesKey("mesh_consent_driver_relay_others")
        val RELAY_ONLY_CHARGING = booleanPreferencesKey("mesh_consent_relay_only_charging")
        val RELAY_DAILY_CAP = intPreferencesKey("mesh_consent_relay_daily_cap")
    }

    val consent: Flow<MeshConsent> = store.data.map { p ->
        MeshConsent(
            riderUseOfflineNetwork = p[Keys.RIDER_USE] ?: false,
            driverAcceptOfflineRiders = p[Keys.DRIVER_ACCEPT] ?: false,
            driverRelayForOthers = p[Keys.DRIVER_RELAY] ?: false,
            relayOnlyWhileCharging = p[Keys.RELAY_ONLY_CHARGING] ?: false,
            relayDailyCap = p[Keys.RELAY_DAILY_CAP] ?: DEFAULT_RELAY_DAILY_CAP,
        )
    }

    suspend fun setRiderUseOfflineNetwork(value: Boolean) =
        store.edit { it[Keys.RIDER_USE] = value }

    suspend fun setDriverAcceptOfflineRiders(value: Boolean) =
        store.edit { it[Keys.DRIVER_ACCEPT] = value }

    suspend fun setDriverRelayForOthers(value: Boolean) =
        store.edit { it[Keys.DRIVER_RELAY] = value }

    suspend fun setRelayOnlyWhileCharging(value: Boolean) =
        store.edit { it[Keys.RELAY_ONLY_CHARGING] = value }

    /** Cap in relays/day; 0 means unlimited. Values < 0 clamp to 0. */
    suspend fun setRelayDailyCap(value: Int) =
        store.edit { it[Keys.RELAY_DAILY_CAP] = value.coerceAtLeast(0) }

    companion object {
        const val DEFAULT_RELAY_DAILY_CAP = 50
    }
}
