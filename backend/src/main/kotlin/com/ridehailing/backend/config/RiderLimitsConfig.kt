package com.ridehailing.backend.config

import kotlinx.serialization.Serializable

/**
 * P8-4 rider limits section of the device-visible signed config bundle (D75
 * full-replace like fares/wallet/promos/cancellation/scheduling). Governs how
 * many trips a rider may hold ACTIVE (non-terminal) at once:
 *
 * - maxConcurrentTrips: enforced at booking (POST /v1/rides) - a rider at the
 *   limit gets 409 concurrent_limit_reached (409 = a state conflict, mirroring
 *   promo_limit_reached; 400 stays reserved for malformed input). The count is
 *   the code-pinned non-terminal set of the ride state machine
 *   (REQUESTED/ACCEPTED/ARRIVED/IN_PROGRESS); terminal rides never count.
 *
 * Honest scope note: scheduled-ride dispatch ALSO books through RideService.create,
 * so an intent dispatching while the rider sits at the limit fails its attempt and
 * counts toward DISPATCH_FAILED - the same failure class as a drained wallet or a
 * dead promo (ScheduledRideService).
 */
@Serializable
data class RiderLimitsConfig(
    /** How many non-terminal trips a rider may hold at once (3 default). */
    val maxConcurrentTrips: Int = 3,
) {
    companion object {
        const val MIN_CONCURRENT_TRIPS = 1
        const val MAX_CONCURRENT_TRIPS = 10
    }

    fun validationErrors(): List<String> {
        val errs = mutableListOf<String>()
        // Per-field bounds only, mirroring the schema exactly (D49: a rule the spec
        // cannot express would reject schema-valid fuzz bodies - ST202 lesson).
        if (maxConcurrentTrips < MIN_CONCURRENT_TRIPS || maxConcurrentTrips > MAX_CONCURRENT_TRIPS) {
            errs += "maxConcurrentTrips: $MIN_CONCURRENT_TRIPS..$MAX_CONCURRENT_TRIPS required"
        }
        return errs
    }
}
