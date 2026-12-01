package com.ridehailing.mesh.android.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-4b: ADV hint contract - non-identifying, malformed-safe, round-trip. */
class BleMeshIdsTest {

    private val hint = ByteArray(8) { it.toByte() }

    @Test
    fun `build then parse round-trips the 8-byte origin hint`() {
        val adv = BleMeshIds.buildAdvHint(hint)
        assertEquals(BleMeshIds.ADV_HINT_LEN, adv.size)
        assertEquals(BleMeshIds.ADV_HINT_VER, adv[0].toInt() and 0xFF)
        assertArrayEquals(hint, BleMeshIds.parseAdvHint(adv))
    }

    @Test
    fun `malformed adv data is never a mesh peer - all shapes null`() {
        assertNull(BleMeshIds.parseAdvHint(null))
        assertNull(BleMeshIds.parseAdvHint(ByteArray(0)))
        assertNull(BleMeshIds.parseAdvHint(ByteArray(BleMeshIds.ADV_HINT_LEN - 1)))
        assertNull(BleMeshIds.parseAdvHint(ByteArray(BleMeshIds.ADV_HINT_LEN + 1)))
        // wrong version byte
        val wrongVer = BleMeshIds.buildAdvHint(hint)
        wrongVer[0] = 0x02
        assertNull(BleMeshIds.parseAdvHint(wrongVer))
    }

    @Test
    fun `build rejects a hint of the wrong length`() {
        try {
            BleMeshIds.buildAdvHint(ByteArray(7))
            throw AssertionError("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("8 bytes"))
        }
    }

    @Test
    fun `uuid surfaces are stable and distinct`() {
        assertFalse(BleMeshIds.SERVICE_UUID == BleMeshIds.CHAR_WRITE_UUID)
        assertFalse(BleMeshIds.SERVICE_UUID == BleMeshIds.CHAR_NOTIFY_UUID)
        assertFalse(BleMeshIds.CHAR_WRITE_UUID == BleMeshIds.CHAR_NOTIFY_UUID)
    }
}
