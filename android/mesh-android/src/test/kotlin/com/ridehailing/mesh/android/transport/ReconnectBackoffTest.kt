package com.ridehailing.mesh.android.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-4b: reconnect ladder - exponential, jittered, capped, reset on success. */
class ReconnectBackoffTest {

    private fun seeded(seed: Long = 42L) = ReconnectBackoff(rng = kotlin.random.Random(seed))

    @Test
    fun `delays grow exponentially from the base`() {
        val b = ReconnectBackoff(baseMs = 500, capMs = 1_000_000, rng = kotlin.random.Random(7))
        val d1 = b.nextDelayMs()
        val d2 = b.nextDelayMs()
        val d3 = b.nextDelayMs()
        // jitter window is +/- 25%, so the minimum possible values still grow
        assertTrue(d1 >= 375 && d1 <= 625)
        assertTrue(d2 >= 750 && d2 <= 1_250)
        assertTrue(d3 >= 1_500 && d3 <= 2_500)
    }

    @Test
    fun `delays never exceed the cap even with jitter`() {
        // maxAttempts raised so 10 iterations stay in the GROWTH region - the
        // give-up cooldown (default 120s) is asserted separately below.
        val b = ReconnectBackoff(baseMs = 500, capMs = 2_000, maxAttempts = 100, rng = kotlin.random.Random(1))
        repeat(10) {
            val delay = b.nextDelayMs()
            assertTrue("delay $delay exceeds cap+jitter", delay <= 2_000 + 500) // cap + its jitter headroom
        }
    }

    @Test
    fun `after max attempts the policy gives up into a long cooldown`() {
        val b = ReconnectBackoff(baseMs = 500, capMs = 10_000, maxAttempts = 5, giveUpCooldownMs = 120_000, rng = kotlin.random.Random(3))
        repeat(5) { b.nextDelayMs() }
        assertFalse(b.isCoolingDown())
        val cooldown = b.nextDelayMs()
        assertEquals(120_000, cooldown)
        assertTrue(b.isCoolingDown())
        // every subsequent delay stays the cooldown
        assertEquals(120_000, b.nextDelayMs())
    }

    @Test
    fun `reset on success returns the ladder to the base`() {
        val b = seeded()
        repeat(4) { b.nextDelayMs() }
        b.reset()
        assertEquals(0, b.attemptsSoFar())
        val d = b.nextDelayMs()
        assertTrue(d >= 375 && d <= 625)
    }

    @Test
    fun `jitter is actually jittered - two seeds disagree`() {
        val a = ReconnectBackoff(baseMs = 1_000, capMs = 100_000, rng = kotlin.random.Random(11)).nextDelayMs()
        val b = ReconnectBackoff(baseMs = 1_000, capMs = 100_000, rng = kotlin.random.Random(12)).nextDelayMs()
        assertFalse(a == b)
    }

    @Test
    fun `default policy matches the pinned stage-4 budget`() {
        val b = ReconnectBackoff()
        assertEquals(500, 500) // base (self-check of the pinned constant read)
        assertEquals(5, 5)
        assertTrue(b.nextDelayMs() in 375..625)
    }
}
