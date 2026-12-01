package com.ridehailing.mesh.android

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ConsentStore on plain JVM (fake DataStore, no Android). Pins the
 * consent-first contract: EVERY toggle defaults FALSE (the mesh never runs
 * without an explicit opt-in), setters round-trip, the cap clamps negatives to
 * 0, and relayEligible is the single gate the relay duty will check.
 */
class ConsentStoreTest {

    private class FakeDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    @Test
    fun `every toggle defaults false - consent first`() = runTest {
        val store = ConsentStore(FakeDataStore())
        val c = store.consent.first()
        assertFalse(c.riderUseOfflineNetwork)
        assertFalse(c.driverAcceptOfflineRiders)
        assertFalse(c.driverRelayForOthers)
        assertFalse(c.relayOnlyWhileCharging)
        assertEquals(ConsentStore.DEFAULT_RELAY_DAILY_CAP, c.relayDailyCap)
        assertFalse("no opt-in means the relay duty never runs", c.relayEligible)
    }

    @Test
    fun `setters round-trip and relayEligible follows the relay toggle`() = runTest {
        val store = ConsentStore(FakeDataStore())
        store.setDriverRelayForOthers(true)
        store.setRiderUseOfflineNetwork(true)
        store.setRelayOnlyWhileCharging(true)
        val c = store.consent.first()
        assertTrue(c.driverRelayForOthers)
        assertTrue(c.riderUseOfflineNetwork)
        assertTrue(c.relayOnlyWhileCharging)
        assertTrue(c.relayEligible)
        assertFalse("relay != accepting offline rides", c.driverAcceptOfflineRiders)
    }

    @Test
    fun `cap clamps negatives to zero`() = runTest {
        val store = ConsentStore(FakeDataStore())
        store.setRelayDailyCap(-5)
        assertEquals(0, store.consent.first().relayDailyCap)
        store.setRelayDailyCap(120)
        assertEquals(120, store.consent.first().relayDailyCap)
    }
}
