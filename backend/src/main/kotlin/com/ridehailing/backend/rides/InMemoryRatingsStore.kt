package com.ridehailing.backend.rides

/**
 * P8-2 in-memory RatingsStore (default graph; the PG store joins on CI like the
 * P1-3/P6-1 stores - RatingsReportsStoreContractTest runs identical scenarios
 * against both).
 */
class InMemoryRatingsStore : RatingsStore {
    private val lock = Any()
    private val byId = LinkedHashMap<String, Rating>()

    override fun insert(rating: Rating): Rating = synchronized(lock) {
        byId[rating.id] = rating
        rating
    }

    override fun byRideAndRater(rideId: String, raterId: String): Rating? = synchronized(lock) {
        byId.values.firstOrNull { it.rideId == rideId && it.raterId == raterId }
    }

    override fun aggregateForRatee(rateeId: String): RatingAggregate = synchronized(lock) {
        val rows = byId.values.filter { it.rateeId == rateeId }
        RatingAggregate(count = rows.size.toLong(), sumStars = rows.sumOf { it.stars.toLong() })
    }
}
