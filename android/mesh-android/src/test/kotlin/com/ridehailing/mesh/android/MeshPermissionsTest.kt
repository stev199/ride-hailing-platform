package com.ridehailing.mesh.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Mesh Stage 4 permission matrix (MESH_SPEC_PROMPT Stage 4: "permission flows
 * for Android 8-15"). Pins the RUNTIME set per API level - the manifest declares
 * the union, but the apps must ASK exactly for what the platform needs at the
 * running level, nothing more:
 * - 31+: the three near-by permissions, NO location (neverForLocation), NO
 *   notifications until 33.
 * - 26..30: only ACCESS_FINE_LOCATION (legacy BT is install-time granted).
 * - 33+: POST_NOTIFICATIONS joins (relay service notification).
 */
class MeshPermissionsTest {

    @Test
    fun `legacy levels (26-30) ask only for fine location`() {
        for (sdk in 26..30) {
            assertEquals(
                "sdk $sdk",
                listOf("android.permission.ACCESS_FINE_LOCATION"),
                MeshPermissions.requiredRuntimePermissions(sdk),
            )
        }
    }

    @Test
    fun `api 31-32 ask the three bluetooth permissions without location`() {
        val expected =
            listOf(
                "android.permission.BLUETOOTH_SCAN",
                "android.permission.BLUETOOTH_ADVERTISE",
                "android.permission.BLUETOOTH_CONNECT",
            )
        for (sdk in 31..32) {
            assertEquals("sdk $sdk", expected, MeshPermissions.requiredRuntimePermissions(sdk))
        }
    }

    @Test
    fun `api 33+ adds post notifications for the relay service`() {
        val expected =
            listOf(
                "android.permission.BLUETOOTH_SCAN",
                "android.permission.BLUETOOTH_ADVERTISE",
                "android.permission.BLUETOOTH_CONNECT",
                "android.permission.POST_NOTIFICATIONS",
            )
        for (sdk in 33..35) {
            assertEquals("sdk $sdk", expected, MeshPermissions.requiredRuntimePermissions(sdk))
        }
    }
}
