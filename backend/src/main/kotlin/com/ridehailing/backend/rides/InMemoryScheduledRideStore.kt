package com.ridehailing.backend.rides

/**
 * P8-3 in-memory ScheduledRideStore (default graph; the PG store joins on CI like
 * the other stores - ScheduledRideStoreContractTest runs identical scenarios against
 * both).
 */
class InMemoryScheduledRideStore : ScheduledRideStore {
    private val lock = Any()
    private val byId = LinkedHashMap<String, ScheduledRide>()

    override fun insert(sr: ScheduledRide): ScheduledRide = synchronized(lock) {
        byId[sr.id] = sr
        sr
    }

    override fun byId(id: String): ScheduledRide? = synchronized(lock) { byId[id] }

    override fun forRider(riderId: String, limit: Int, offset: Int): List<ScheduledRide> =
        synchronized(lock) {
            byId.values
                .filter { it.riderId == riderId }
                .sortedByDescending { it.createdAtEpochSec }
                .drop(offset.coerceAtLeast(0))
                .take(limit.coerceIn(1, 100))
        }

    override fun scheduledUntil(untilEpochSec: Long, limit: Int): List<ScheduledRide> =
        synchronized(lock) {
            byId.values
                .filter { it.status == ScheduledRideStatus.SCHEDULED && it.scheduledForEpochSec <= untilEpochSec }
                .sortedBy { it.scheduledForEpochSec }
                .take(limit)
        }

    override fun updateStatus(
        id: String,
        status: ScheduledRideStatus,
        nowEpochSec: Long,
        rideId: String?,
        attempts: Int?,
        reminderSent: Boolean?,
    ): ScheduledRide? = synchronized(lock) {
        val cur = byId[id] ?: return null
        val next = cur.copy(
            status = status,
            rideId = rideId ?: cur.rideId,
            attempts = attempts ?: cur.attempts,
            reminderSent = reminderSent ?: cur.reminderSent,
            updatedAtEpochSec = nowEpochSec,
        )
        byId[id] = next
        next
    }

    override fun updatePickupTime(id: String, scheduledForEpochSec: Long, nowEpochSec: Long): ScheduledRide? =
        synchronized(lock) {
            val cur = byId[id] ?: return null
            val next = cur.copy(scheduledForEpochSec = scheduledForEpochSec, updatedAtEpochSec = nowEpochSec)
            byId[id] = next
            next
        }
}
