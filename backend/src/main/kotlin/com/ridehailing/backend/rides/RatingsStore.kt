package com.ridehailing.backend.rides

/**
 * P8-2 rating model + store port (same port pattern as [RideStore]: in-memory
 * default, PG-backed on CI via [com.ridehailing.backend.db.PgRatingsStore] -
 * RatingsReportsStoreContractTest runs the shared scenarios against BOTH).
 *
 * One rating per rater per ride (unique(ride_id, rater_id)); the SERVICE owns the
 * validation (stars 1..5, comment <= 200 code points, tip >= 0, participant +
 * completed guards) and the store persists. `tipMinor` rides the double-entry
 * ledger at rating time (refType 'ride.tip', commission-free rider->driver) and
 * is echoed on the rating row purely as data.
 */
data class Rating(
    val id: String,
    val rideId: String,
    /** RIDER (rates the driver) or DRIVER (rates the rider). */
    val raterId: String,
    val raterRole: String,
    /** The counterparty: rider rates the assigned driver, driver rates the rider. */
    val rateeId: String,
    val stars: Int,
    /** Free text <= 200 code points (already trimmed by the service; null = none). */
    val comment: String?,
    /** Minor units tipped to the driver with this rating (0 = none). */
    val tipMinor: Long,
    val createdAtEpochSec: Long,
)

/** Aggregate over ALL ratings of one ratee (count + star sum; the service derives the 2-decimal avg). */
data class RatingAggregate(val count: Long, val sumStars: Long)

interface RatingsStore {
    /** Insert a rating. The unique (ride_id, rater_id) pair is service-pre-checked. */
    fun insert(rating: Rating): Rating

    /** The rater's own rating for one ride (null = not rated yet -> DTO myRating null). */
    fun byRideAndRater(rideId: String, raterId: String): Rating?

    /** Count + star sum over every rating where ratee_id = [rateeId] (all rides, all time). */
    fun aggregateForRatee(rateeId: String): RatingAggregate
}
