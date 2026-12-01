package com.ridehailing.mesh.android.transport

import kotlin.math.min
import kotlin.random.Random

/**
 * M-4b (Stage 4 transport): reconnect/backoff policy for GATT links - pure,
 * deterministic via the injected [Random].
 *
 * A dropped GATT connection (peer walked out of range, screen-off Doze, OEM
 * killer) MUST NOT be re-attempted in a tight loop: that is how a mesh relay
 * burns battery against a peer that is simply gone. Exponential growth with
 * jitter, a hard cap, a give-up budget, and a reset on success.
 */
class ReconnectBackoff(
    private val baseMs: Long = 500,
    private val capMs: Long = 30_000,
    private val maxAttempts: Int = 5,
    private val giveUpCooldownMs: Long = 120_000,
    private val rng: Random = Random.Default,
) {
    private var attempt = 0

    /**
     * Next delay after a FAILED connect/IO attempt. After [maxAttempts] consecutive
     * failures the delay jumps to [giveUpCooldownMs] (the peer is probably gone;
     * the ADV-driven peer refresh re-discovers it when it returns).
     */
    fun nextDelayMs(): Long {
        attempt += 1
        if (attempt > maxAttempts) return giveUpCooldownMs
        val exp = baseMs * (1L shl (attempt - 1).coerceAtMost(20))
        val target = min(exp, capMs)
        // +/- 25% jitter so a whole neighborhood that heard the same drop does not
        // retry in lock-step (thundering-herd on the same peer).
        val jitter = (target / 4)
        return target + rng.nextLong(-jitter, jitter + 1)
    }

    /** A connect or in-flight write SUCCEEDED - reset the ladder. */
    fun reset() {
        attempt = 0
    }

    /** True when the node should stop attempting (inside a give-up cooldown). */
    fun isCoolingDown(): Boolean = attempt > maxAttempts

    fun attemptsSoFar(): Int = attempt
}
