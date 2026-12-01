package com.ridehailing.mesh.android.transport

/**
 * M-4b (Stage 4 transport): the BLE service surface the mesh transport speaks.
 *
 * Everything on the wire is OPAQUE: the GATT profile moves protocol fragments
 * (mesh-core [com.ridehailing.mesh.protocol.Fragmenter] output over the negotiated
 * ATT MTU) and the ADV payload carries a NON-IDENTIFYING discovery hint only
 * (8-byte truncated origin hint so a scanner can decide whether a peer is worth a
 * GATT connect). Identity is NEVER derived from BLE MACs or from the hint - the
 * envelope signature (mesh-core crypto, M-4a consent-gated stack) is the only
 * identity anchor; the hint exists to save connect attempts, not to authenticate.
 */
object BleMeshIds {

    /**
     * Custom mesh GATT service. UUIDs are fixed v4 strings generated once for the
     * protocol; they only need to be stable across the fleet and distinct from any
     * standard service.
     */
    val SERVICE_UUID: java.util.UUID = java.util.UUID.fromString("4d2f52c0-9a6b-4a51-8a2e-0c1c0d2e3f40")

    /** Client -> server: a peer writes one link fragment per write request. */
    val CHAR_WRITE_UUID: java.util.UUID = java.util.UUID.fromString("4d2f52c1-9a6b-4a51-8a2e-0c1c0d2e3f40")

    /** Server -> client: the transport notifies link fragments down an open GATT connection. */
    val CHAR_NOTIFY_UUID: java.util.UUID = java.util.UUID.fromString("4d2f52c2-9a6b-4a51-8a2e-0c1c0d2e3f40")

    /**
     * Advertiser manufacturer ID. PROTOTYPE VALUE: 0xFFFF is reserved for internal
     * use / tests and MUST be replaced by a registered Bluetooth SIG company
     * identifier before any real deployment (recorded in MESH_LIMITS when Stage 7
     * lands). Scan filters match on this ID + [SERVICE_UUID].
     */
    const val MANUFACTURER_ID: Int = 0xFFFF

    /** ADV hint layout: [ver u8][originHint 8B] - 9 bytes total. */
    const val ADV_HINT_LEN: Int = 9
    const val ADV_HINT_VER: Int = 1
    const val ORIGIN_HINT_LEN: Int = 8

    /**
     * Parses the manufacturer-data ADV hint. Returns the 8-byte origin hint, or
     * null on ANY malformed input (wrong length, wrong version) - a foreign or
     * corrupted ADV must never crash the scanner callback; it is simply not a
     * mesh peer.
     */
    fun parseAdvHint(data: ByteArray?): ByteArray? {
        if (data == null || data.size != ADV_HINT_LEN) return null
        if (data[0].toInt() and 0xFF != ADV_HINT_VER) return null
        return data.copyOfRange(1, ADV_HINT_LEN)
    }

    /** Inverse of [parseAdvHint] (round-trip pinned by test). */
    fun buildAdvHint(originHint: ByteArray): ByteArray {
        require(originHint.size == ORIGIN_HINT_LEN) { "origin hint must be $ORIGIN_HINT_LEN bytes" }
        val out = ByteArray(ADV_HINT_LEN)
        out[0] = ADV_HINT_VER.toByte()
        System.arraycopy(originHint, 0, out, 1, ORIGIN_HINT_LEN)
        return out
    }

    /** Hex helper for logs/diagnostics (lowercase, no separators). */
    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}
