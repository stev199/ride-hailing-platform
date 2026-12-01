package com.ridehailing.mesh.android.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-4b: battery-aware duty cycling - the battery-honesty copy pins THESE numbers. */
class BleDutyCyclePolicyTest {

    @Test
    fun `high mode scans near-continuous and advertises fast`() {
        val w = BleDutyCyclePolicy.scanWindow(BleDutyCyclePolicy.Mode.HIGH)
        assertEquals(1_024, w.windowMs)
        assertEquals(1_024, w.intervalMs)
        assertEquals(100, BleDutyCyclePolicy.advertiseIntervalMs(BleDutyCyclePolicy.Mode.HIGH))
    }

    @Test
    fun `low mode trickles at roughly 12 percent duty`() {
        val w = BleDutyCyclePolicy.scanWindow(BleDutyCyclePolicy.Mode.LOW)
        assertEquals(512, w.windowMs)
        assertEquals(4_096, w.intervalMs)
        assertTrue("low duty must be <= 13%", w.windowMs.toDouble() / w.intervalMs <= 0.13)
        assertEquals(1_000, BleDutyCyclePolicy.advertiseIntervalMs(BleDutyCyclePolicy.Mode.LOW))
    }

    @Test
    fun `healthy battery is high mode`() {
        assertEquals(BleDutyCyclePolicy.Mode.HIGH, BleDutyCyclePolicy.mode(batteryPct = 80, charging = false, activeConnections = 0))
    }

    @Test
    fun `below threshold without charge drops to low`() {
        assertEquals(BleDutyCyclePolicy.Mode.LOW, BleDutyCyclePolicy.mode(batteryPct = 19, charging = false, activeConnections = 0))
    }

    @Test
    fun `threshold boundary is inclusive - exactly 20 percent stays high`() {
        assertEquals(BleDutyCyclePolicy.Mode.HIGH, BleDutyCyclePolicy.mode(batteryPct = BleDutyCyclePolicy.LOW_BATTERY_PCT, charging = false, activeConnections = 0))
    }

    @Test
    fun `charging forces high even on an empty battery`() {
        assertEquals(BleDutyCyclePolicy.Mode.HIGH, BleDutyCyclePolicy.mode(batteryPct = 5, charging = true, activeConnections = 0))
    }

    @Test
    fun `an active trip conversation forces high regardless of battery`() {
        assertEquals(
            BleDutyCyclePolicy.Mode.HIGH,
            BleDutyCyclePolicy.mode(batteryPct = 5, charging = false, activeConnections = 1),
        )
    }

    @Test
    fun `unknown battery level never throttles discovery`() {
        assertEquals(BleDutyCyclePolicy.Mode.HIGH, BleDutyCyclePolicy.mode(batteryPct = null, charging = false, activeConnections = 0))
    }
}
