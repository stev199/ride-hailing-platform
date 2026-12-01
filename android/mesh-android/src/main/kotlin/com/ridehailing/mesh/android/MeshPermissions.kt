package com.ridehailing.mesh.android

/**
 * Mesh Stage 4 (MESH_SPEC_PROMPT): the RUNTIME permission sets per Android level.
 * The manifest DECLARES the union; this mapping is what the apps actually REQUEST,
 * so the pure function is unit-tested against the platform matrix:
 *
 * - API 31+: BLUETOOTH_SCAN (+neverForLocation flag in the manifest, so discovery
 *   needs NO location permission), BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT.
 * - API <= 30: legacy BLUETOOTH/BLUETOOTH_ADMIN are install-time granted; the only
 *   runtime ask is ACCESS_FINE_LOCATION (the platform requires it for BLE scans).
 * - API 33+: POST_NOTIFICATIONS (the relay foreground service notification).
 *
 * FOREGROUND_SERVICE* permissions are install-time - never requested at runtime.
 */
object MeshPermissions {

    private const val BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
    private const val BLUETOOTH_ADVERTISE = "android.permission.BLUETOOTH_ADVERTISE"
    private const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
    private const val ACCESS_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
    private const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

    /** Runtime permissions the mesh surface must hold before ANY transport runs. */
    fun requiredRuntimePermissions(sdkInt: Int): List<String> {
        val out = mutableListOf<String>()
        if (sdkInt >= 31) {
            out += listOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT)
        } else {
            out += ACCESS_FINE_LOCATION
        }
        if (sdkInt >= 33) out += POST_NOTIFICATIONS
        return out
    }
}
