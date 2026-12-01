package com.ridehailing.mesh.android.transport

/**
 * M-4b (Stage 4 transport): scan/advertise duty cycling - the single biggest
 * battery lever in a BLE mesh node (spec Stage 4: "scanning with filters and duty
 * cycling" + M-4c's battery-honesty copy rides these exact numbers).
 *
 * Pure policy: the Android transport only EXECUTES the windows it is told. All
 * parameters are pinned constants with rationale so CI tests lock the behavior
 * and Stage 7 tuning changes them deliberately.
 */
object BleDutyCyclePolicy {

    /** Discovery modes the transport cycles between. */
    enum class Mode { HIGH, LOW }

    data class ScanWindow(val windowMs: Long, val intervalMs: Long)

    /**
     * Scan windows per mode.
     *  HIGH: near-continuous discovery (new node joining, active request round-trip).
     *  LOW : trickle discovery for an idle node - keeps adjacency warm at ~12% duty.
     */
    fun scanWindow(mode: Mode): ScanWindow = when (mode) {
        Mode.HIGH -> ScanWindow(windowMs = 1_024, intervalMs = 1_024)
        Mode.LOW -> ScanWindow(windowMs = 512, intervalMs = 4_096)
    }

    /**
     * Advertise interval per mode (fast advert for join/round-trip, slow for idle).
     * BLE min connectable interval is 20ms; 100ms keeps join latency ~sub-second
     * without hammering the 2.4GHz band.
     */
    fun advertiseIntervalMs(mode: Mode): Long = when (mode) {
        Mode.HIGH -> 100
        Mode.LOW -> 1_000
    }

    /** Battery threshold below which an idle node drops to LOW (unless charging). */
    const val LOW_BATTERY_PCT: Int = 20

    /**
     * Mode selection - battery-aware, connection-aware:
     *  - charging or healthy battery -> HIGH.
     *  - below [LOW_BATTERY_PCT] and NOT charging -> LOW (honest battery copy:
     *    discovery slows, requests take longer, the UI says so).
     *  - any ACTIVE trip conversation (connections open) forces HIGH regardless of
     *    battery: dropping a quote round-trip to save battery is worse than the drain.
     */
    fun mode(batteryPct: Int?, charging: Boolean, activeConnections: Int): Mode {
        if (activeConnections > 0) return Mode.HIGH
        if (batteryPct != null && batteryPct < LOW_BATTERY_PCT && !charging) return Mode.LOW
        return Mode.HIGH
    }
}
