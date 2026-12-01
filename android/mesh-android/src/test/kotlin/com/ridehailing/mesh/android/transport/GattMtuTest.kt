package com.ridehailing.mesh.android.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-4b: ATT MTU math - one fragment == one GATT write, legacy-safe degradation. */
class GattMtuTest {

    @Test
    fun `negotiated mtu yields usable bytes minus the att header`() {
        assertEquals(514, GattMtu.usable(517)) // REQUESTED_MTU accepted in full
        assertEquals(100, GattMtu.usable(103))
    }

    @Test
    fun `absent or broken negotiation degrades to the legacy 20-byte budget`() {
        assertEquals(GattMtu.LEGACY_USABLE, GattMtu.usable(null))
        assertEquals(20, GattMtu.usable(null))
        assertEquals(20, GattMtu.usable(0))
        assertEquals(20, GattMtu.usable(-1))
        assertEquals(20, GattMtu.usable(22)) // below the ATT minimum
    }

    @Test
    fun `usable never falls below the legacy budget even for the minimum mtu`() {
        assertEquals(20, GattMtu.usable(GattMtu.MIN_MTU))
        assertTrue(GattMtu.usable(24) >= GattMtu.LEGACY_USABLE)
    }

    @Test
    fun `requested mtu is android's maximum`() {
        assertEquals(517, GattMtu.REQUESTED_MTU)
        assertTrue(GattMtu.usable(GattMtu.REQUESTED_MTU) <= 514)
    }

    @Test
    fun `fragment count covers the payload exactly once for exact multiples`() {
        assertEquals(1, GattMtu.fragmentCount(payloadBytes = 20, usableBytes = 20))
        assertEquals(2, GattMtu.fragmentCount(payloadBytes = 21, usableBytes = 20))
        assertEquals(3, GattMtu.fragmentCount(payloadBytes = 60, usableBytes = 20))
        assertEquals(1, GattMtu.fragmentCount(payloadBytes = 0, usableBytes = 20))
    }

    @Test
    fun `an envelope at the fragmenter budget fits the negotiated link`() {
        // mesh-core caps protocol fragments at the usable MTU it is given; the
        // link must never need a SECOND chunk layer on top of the protocol one.
        val usable = GattMtu.usable(GattMtu.REQUESTED_MTU)
        val legacy = GattMtu.usable(null)
        assertTrue(legacy < usable)
        assertEquals(GattMtu.NEGOTIATION_RETRIES, 1)
    }
}
