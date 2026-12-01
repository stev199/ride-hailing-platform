package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids

/** P4-2 in-memory RideStore (default graph; PG store joins on CI like the P1-3 stores). */
class InMemoryRideStore : RideStore {
    private val rides = LinkedHashMap<String, Ride>()

    /** Insertion sequence: tie-break for rides created in the same second (PG orders by created_at DESC, id). */
    private val seq = HashMap<String, Long>()
    private var nextSeq = 0L
    private val lock = Any()

    override fun insert(ride: Ride): Ride = synchronized(lock) {
        rides[ride.id] = ride // pickup/dropoff names ride on the object (stop rows are PG-normalization)
        seq[ride.id] = nextSeq++
        ride
    }

    override fun byId(id: String): Ride? = synchronized(lock) { rides[id] }

    override fun updateStatus(id: String, status: RideStatus, nowEpochSec: Long, cancelFeeMinor: Long): Ride? = synchronized(lock) {
        val current = rides[id] ?: return null
        val next = current.copy(
            status = status,
            cancelFeeMinor = if (cancelFeeMinor > 0) cancelFeeMinor else current.cancelFeeMinor,
            updatedAtEpochSec = nowEpochSec,
        )
        rides[id] = next
        next
    }

    override fun forRider(riderId: String, limit: Int, offset: Int): List<Ride> = synchronized(lock) {
        rides.values
            .filter { it.riderId == riderId }
            .sortedWith(compareByDescending<Ride> { it.createdAtEpochSec }.thenByDescending { seq[it.id] ?: 0L })
            .drop(offset)
            .take(limit)
    }

    override fun available(limit: Int): List<Ride> = synchronized(lock) {
        rides.values
            .filter { it.status == RideStatus.REQUESTED }
            .sortedWith(compareBy<Ride> { it.createdAtEpochSec }.thenBy { seq[it.id] ?: 0L })
            .take(limit)
    }

    override fun claimForDriver(id: String, driverId: String, nowEpochSec: Long, pickupPin: String?): Ride? = synchronized(lock) {
        val current = rides[id] ?: return null
        // Single-winner under the store lock: only a still-REQUESTED ride is claimable.
        if (current.status != RideStatus.REQUESTED) return null
        val claimed = current.copy(
            status = RideStatus.ACCEPTED,
            driverId = driverId,
            pickupPin = pickupPin ?: current.pickupPin,
            updatedAtEpochSec = nowEpochSec,
        )
        rides[id] = claimed
        claimed
    }

    override fun forDriver(driverId: String, limit: Int, offset: Int): List<Ride> = synchronized(lock) {
        rides.values
            .filter { it.driverId == driverId }
            .sortedWith(compareByDescending<Ride> { it.createdAtEpochSec }.thenByDescending { seq[it.id] ?: 0L })
            .drop(offset)
            .take(limit)
    }

    override fun listAll(status: RideStatus?, city: String?, limit: Int, offset: Int): List<Ride> =
        synchronized(lock) {
            rides.values
                .filter { status == null || it.status == status }
                .filter { city == null || it.city == city }
                .sortedWith(compareByDescending<Ride> { it.createdAtEpochSec }.thenByDescending { seq[it.id] ?: 0L })
                .drop(offset)
                .take(limit)
        }

    override fun history(
        scope: RideStore.HistoryScope,
        userId: String,
        status: RideStatus?,
        rideType: String?,
        fromSec: Long?,
        toSec: Long?,
        limit: Int,
        offset: Int,
    ): List<Ride> = synchronized(lock) {
        rides.values
            .filter {
                when (scope) {
                    RideStore.HistoryScope.RIDER -> it.riderId == userId
                    RideStore.HistoryScope.DRIVER -> it.driverId == userId
                }
            }
            .filter { status == null || it.status == status }
            .filter { rideType == null || it.rideType == rideType }
            .filter { fromSec == null || it.createdAtEpochSec >= fromSec }
            .filter { toSec == null || it.createdAtEpochSec <= toSec }
            .sortedWith(compareByDescending<Ride> { it.createdAtEpochSec }.thenByDescending { seq[it.id] ?: 0L })
            .drop(offset)
            .take(limit)
    }

    override fun countPromoUses(code: String, riderId: String): Int = synchronized(lock) {
        rides.values.count { it.promoCode == code && it.riderId == riderId }
    }

    override fun countActiveForRider(riderId: String): Int = synchronized(lock) {
        // Non-terminal = the active set of the code-pinned state machine
        // (REQUESTED/ACCEPTED/ARRIVED/IN_PROGRESS); terminal rides never count.
        rides.values.count { it.riderId == riderId && !it.status.terminal }
    }

    override fun markPinVerified(id: String, nowEpochSec: Long): Ride? = synchronized(lock) {
        val current = rides[id] ?: return null
        val next = current.copy(pinVerifiedAtEpochSec = nowEpochSec, updatedAtEpochSec = nowEpochSec)
        rides[id] = next
        next
    }

    override fun ensureShareToken(id: String, token: String): Ride? = synchronized(lock) {
        val current = rides[id] ?: return null
        if (current.shareToken != null) return current
        val next = current.copy(shareToken = token, updatedAtEpochSec = java.time.Instant.now().epochSecond)
        rides[id] = next
        next
    }

    override fun byShareToken(token: String): Ride? = synchronized(lock) {
        rides.values.firstOrNull { it.shareToken == token }
    }

    fun newId(): String = Ids.newId()
}
