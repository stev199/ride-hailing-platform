package com.ridehailing.backend.rides

/**
 * P8-3 scheduled-ride model + store port (same port pattern as the P4-2 ride store:
 * in-memory default, PG-backed in CI - ScheduledRideStoreContractTest runs the shared
 * scenarios against BOTH).
 *
 * A scheduled ride is a BOOKING INTENT: it carries everything a real ride needs but
 * holds NO funds and is invisible to drivers. The dispatch poller (ScheduledRideService)
 * materializes it through RideService.create inside the configured lead window, so the
 * signed quote - and any wallet hold - happen at DISPATCH time.
 */
enum class ScheduledRideStatus {
    SCHEDULED,
    DISPATCHED,
    CANCELLED_BY_RIDER,
    CANCELLED_BY_ADMIN,
    DISPATCH_FAILED,
    ;

    /** Legal transitions from this state (empty = terminal). */
    fun allowed(): Set<ScheduledRideStatus> = when (this) {
        SCHEDULED -> setOf(
            DISPATCHED,
            CANCELLED_BY_RIDER,
            CANCELLED_BY_ADMIN,
            DISPATCH_FAILED,
        )
        DISPATCHED, CANCELLED_BY_RIDER, CANCELLED_BY_ADMIN, DISPATCH_FAILED -> emptySet()
    }

    val terminal: Boolean get() = allowed().isEmpty()
}

/** Validate one transition; throws on illegal moves (service maps to 409). */
fun ScheduledRideStatus.requireTransitionTo(next: ScheduledRideStatus) {
    require(next in allowed()) { "illegal transition $name -> $next.name" }
}

data class ScheduledRide(
    val id: String,
    val riderId: String,
    val city: String,
    val rideType: String,
    val paymentMethod: String,
    val note: String?,
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val pickupName: String?,
    val dropoffName: String?,
    /** Desired pickup time (epoch seconds). Dispatch happens inside the lead window before it. */
    val scheduledForEpochSec: Long,
    val status: ScheduledRideStatus,
    /** The REAL ride created at dispatch (null until then). */
    val rideId: String? = null,
    /** Failed-dispatch attempts (DISPATCH_FAILED at the configured cap). */
    val attempts: Int = 0,
    /** v1 reminder hook: the event-chain reminder fires ONCE (this flag guards it). */
    val reminderSent: Boolean = false,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
)

interface ScheduledRideStore {
    /** Insert a new scheduled ride (status SCHEDULED). */
    fun insert(sr: ScheduledRide): ScheduledRide

    fun byId(id: String): ScheduledRide?

    /** This rider's scheduled rides, newest first. */
    fun forRider(riderId: String, limit: Int, offset: Int): List<ScheduledRide>

    /**
     * SCHEDULED rows with scheduledFor <= `untilEpochSec`, oldest pickup first
     * (the dispatch poller passes now + dispatchLead; deterministic order).
     */
    fun scheduledUntil(untilEpochSec: Long, limit: Int = 50): List<ScheduledRide>

    /**
     * Persist a legal transition ([ScheduledRideStatus.requireTransitionTo] is checked
     * by the SERVICE - the store persists). `rideId` is recorded only on DISPATCHED;
     * `attempts` (when non-null) overwrites the attempt counter (DISPATCH_FAILED path);
     * `reminderSent` flips the single-shot reminder guard. nowEpochSec comes from the
     * service clock (deterministic tests, no hidden store clock).
     */
    fun updateStatus(
        id: String,
        status: ScheduledRideStatus,
        nowEpochSec: Long,
        rideId: String? = null,
        attempts: Int? = null,
        reminderSent: Boolean? = null,
    ): ScheduledRide?

    /**
     * Persist a new pickup time (reschedule; the SERVICE restricts this to SCHEDULED
     * rows owned by the caller). `updatedAtEpochSec` moves to nowEpochSec.
     */
    fun updatePickupTime(id: String, scheduledForEpochSec: Long, nowEpochSec: Long): ScheduledRide?
}
