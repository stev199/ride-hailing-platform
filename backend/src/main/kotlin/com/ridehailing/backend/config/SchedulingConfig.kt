package com.ridehailing.backend.config

import kotlinx.serialization.Serializable

/**
 * P8-3 scheduling section of the device-visible signed config bundle (D75
 * full-replace like fares/wallet/promos/cancellation). Governs the scheduled-ride
 * windows:
 *
 * - minLeadTimeSec: a scheduled pickup must be AT LEAST this far in the future
 *   (scheduledForEpochSec >= now + minLeadTimeSec) - bookings that are effectively
 *   immediate belong to the normal ride flow.
 * - maxHorizonDays: a scheduled pickup may be AT MOST this many days ahead.
 * - dispatchLeadTimeSec: the dispatch poller turns a SCHEDULED record into a real
 *   REQUESTED ride when now >= scheduledFor - dispatchLeadTimeSec (the signed quote
 *   is issued at DISPATCH time, so pricing is correct for the actual pickup); the
 *   v1 reminder hook (event-chain `scheduled.ride.reminder`, no push channel yet)
 *   fires in that same window.
 * - maxAttempts: dispatch-failure retry cap - at this many failed attempts the
 *   record goes DISPATCH_FAILED (terminal) instead of retrying forever.
 */
@Serializable
data class SchedulingConfig(
    /** Minimum lead time for a scheduled pickup, seconds (30 min default). */
    val minLeadTimeSec: Long = 1800L,
    /** How far ahead a pickup may be scheduled, days (7 default). */
    val maxHorizonDays: Long = 7L,
    /** Dispatch starts this many seconds before the pickup time (10 min default). */
    val dispatchLeadTimeSec: Long = 600L,
    /** Failed-dispatch retry cap before the record is marked DISPATCH_FAILED. */
    val maxAttempts: Int = 5,
) {
    companion object {
        const val MIN_LEAD_MIN = 60L
        const val MAX_LEAD_SEC = 86400L
        const val MIN_HORIZON_DAYS = 1L
        const val MAX_HORIZON_DAYS = 30L
        const val MIN_DISPATCH_LEAD_SEC = 60L
        const val MAX_DISPATCH_LEAD_SEC = 86400L
        const val MIN_ATTEMPTS = 1
        const val MAX_ATTEMPTS = 20
    }

    fun validationErrors(): List<String> {
        val errs = mutableListOf<String>()
        // Per-field bounds only, mirroring the schema exactly (D49: a rule the spec
        // cannot express would reject schema-valid fuzz bodies - ST202 lesson).
        if (minLeadTimeSec < MIN_LEAD_MIN || minLeadTimeSec > MAX_LEAD_SEC) {
            errs += "minLeadTimeSec: $MIN_LEAD_MIN..$MAX_LEAD_SEC required"
        }
        if (maxHorizonDays < MIN_HORIZON_DAYS || maxHorizonDays > MAX_HORIZON_DAYS) {
            errs += "maxHorizonDays: $MIN_HORIZON_DAYS..$MAX_HORIZON_DAYS required"
        }
        if (dispatchLeadTimeSec < MIN_DISPATCH_LEAD_SEC || dispatchLeadTimeSec > MAX_DISPATCH_LEAD_SEC) {
            errs += "dispatchLeadTimeSec: $MIN_DISPATCH_LEAD_SEC..$MAX_DISPATCH_LEAD_SEC required"
        }
        if (maxAttempts < MIN_ATTEMPTS || maxAttempts > MAX_ATTEMPTS) {
            errs += "maxAttempts: $MIN_ATTEMPTS..$MAX_ATTEMPTS required"
        }
        return errs
    }
}
