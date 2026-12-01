package com.ridehailing.mesh.android.transport

/**
 * M-4b (Stage 4 transport): ATT MTU negotiation math - pure, CI-pinned.
 *
 * The mesh protocol layer (mesh-core Fragmenter) already fragments envelopes to a
 * "usable MTU" budget; the link layer's ONLY job is to negotiate the biggest
 * workable ATT MTU and hand the same usable number to the Fragmenter so ONE
 * fragment == ONE GATT write, never two chunk layers stacked.
 */
object GattMtu {

    /** ATT default MTU every BLE 4.0 link supports (23 bytes, 0x0017). */
    const val MIN_MTU: Int = 23

    /** Android's maximum negotiated ATT MTU (517) - the transport always requests this. */
    const val REQUESTED_MTU: Int = 517

    /** ATT write header overhead: opcode 1B + handle 2B. */
    const val ATT_HEADER: Int = 3

    /**
     * Usable payload bytes for ONE GATT write at a negotiated [mtu]. Clamped to at
     * least [LEGACY_USABLE] so a broken/absent negotiation degrades to the default
     * 23-byte link instead of throwing or producing zero-byte writes.
     */
    fun usable(mtu: Int?): Int {
        if (mtu == null || mtu < MIN_MTU) return LEGACY_USABLE
        return (mtu - ATT_HEADER).coerceAtLeast(LEGACY_USABLE)
    }

    /** Payload budget at the un-negotiated default MTU (23 - 3 = 20). */
    const val LEGACY_USABLE: Int = MIN_MTU - ATT_HEADER

    /**
     * Negotiation outcome policy: Android's onMtuChanged reports the ACTUAL mtu
     * (it can be lower than requested; it is never higher). A failed negotiation
     * (status != success, or no callback inside the transport's window) yields
     * null -> the transport degrades to [LEGACY_USABLE] and retries negotiation
     * exactly once per connection (a flaky first exchange is common on cheap
     * stacks; two failures mean the peer does not support it).
     */
    const val NEGOTIATION_RETRIES: Int = 1

    /**
     * Fragment count for [payloadBytes] at [usableBytes] - used by the transport to
     * pre-size the write queue and by diagnostics to report link pressure.
     */
    fun fragmentCount(payloadBytes: Int, usableBytes: Int): Int =
        ((payloadBytes + usableBytes - 1) / usableBytes).coerceAtLeast(1)
}
