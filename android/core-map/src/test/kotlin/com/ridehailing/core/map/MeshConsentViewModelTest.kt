package com.ridehailing.core.map

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.ridehailing.mesh.android.ConsentStore
import com.ridehailing.mesh.android.MeshConsent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * M-4c slice 2 MeshConsentViewModel on plain JVM (the SupportViewModelTest
 * harness: runBlocking + Unconfined Main; runTest cannot await the stateIn
 * Eagerly chain). Pins the UI contract the cards render:
 * - the mirror starts ALL-OFF (consent-first: the mesh never runs by default);
 * - every card toggle round-trips into the store flow (the same flow the
 *   service/transport hard-gates read);
 * - the relay-only-while-charging gate persists independently of the relay
 *   toggle (pre-settable before relay is enabled);
 * - relayEligible follows the relay toggle only (accept != relay).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeshConsentViewModelTest {

    private class FakeDataStore : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vm(store: ConsentStore): MeshConsentViewModel = MeshConsentViewModel(store)

    @Test
    fun `mirror starts all-off - consent first`() = runBlocking {
        val vm = vm(ConsentStore(FakeDataStore()))
        val c = vm.consent.first()
        assertEquals(MeshConsent(), c)
        assertFalse(c.relayEligible)
    }

    @Test
    fun `rider toggle round-trips through the store`() = runBlocking {
        val ds = FakeDataStore()
        val vm = vm(ConsentStore(ds))
        vm.setRiderUseOfflineNetwork(true)
        assertTrue(vm.consent.first().riderUseOfflineNetwork)
        assertTrue(ds.state.value[androidx.datastore.preferences.core.booleanPreferencesKey("mesh_consent_rider_use_offline")] == true)
        vm.setRiderUseOfflineNetwork(false)
        assertFalse(vm.consent.first().riderUseOfflineNetwork)
    }

    @Test
    fun `driver toggles round-trip and relayEligible follows relay only`() = runBlocking {
        val vm = vm(ConsentStore(FakeDataStore()))
        vm.setDriverAcceptOfflineRiders(true)
        val afterAccept = vm.consent.first()
        assertTrue(afterAccept.driverAcceptOfflineRiders)
        assertFalse("accepting offline rides is not the relay duty", afterAccept.relayEligible)
        vm.setDriverRelayForOthers(true)
        val afterRelay = vm.consent.first()
        assertTrue(afterRelay.driverRelayForOthers)
        assertTrue(afterRelay.relayEligible)
    }

    @Test
    fun `charging gate persists independently of the relay toggle`() = runBlocking {
        val vm = vm(ConsentStore(FakeDataStore()))
        vm.setRelayOnlyWhileCharging(true)
        val c = vm.consent.first()
        assertTrue(c.relayOnlyWhileCharging)
        assertFalse("the gate alone never enables the relay duty", c.relayEligible)
        vm.setDriverRelayForOthers(true)
        assertTrue(vm.consent.first().relayEligible)
        assertTrue(vm.consent.first().relayOnlyWhileCharging)
    }
}
