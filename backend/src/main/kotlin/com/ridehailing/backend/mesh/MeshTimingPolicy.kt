package com.ridehailing.backend.mesh

import kotlin.math.abs
import kotlin.random.Random

/**
 * Driver-blindness timing policy (spec Stage 5): "normalize response timing
 * with a minimum-delay and jitter policy applied equally to both origins".
 *
 * The policy is PURE and takes NO origin parameter - it physically cannot
 * behave differently for online vs mesh-origin trips, which is the honest way
 * to guarantee the equality contract. GATE 5's e2e feeds both origins through
 * the same instance and pins indistinguishable distributions.
 */
object MeshTimingPolicy {

    /**
     * The artificial delay (ms) a dispatch response carries: minimum floor +
     * uniform jitter. [rng] injectable for tests; never parametrized by origin.
     */
    fun delayMs(minDelayMs: Long, jitterMs: Long, rng: Random = Random.Default): Long {
        require(minDelayMs >= 0) { "minDelayMs must be >= 0" }
        require(jitterMs >= 0) { "jitterMs must be >= 0" }
        return if (jitterMs == 0L) minDelayMs else minDelayMs + abs(rng.nextLong() % (jitterMs + 1))
    }

    const val DEFAULT_MIN_DELAY_MS = 250L
    const val DEFAULT_JITTER_MS = 250L
}
