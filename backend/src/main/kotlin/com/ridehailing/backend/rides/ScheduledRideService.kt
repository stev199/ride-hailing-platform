package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStore
import com.ridehailing.backend.config.SchedulingConfig
import com.ridehailing.backend.lengthInCodePoints
import java.time.Instant

/**
 * P8-3 scheduled-ride service: booking-intent CRUD for the rider (create, list,
 * read, reschedule, cancel - all BEFORE dispatch; nothing is ever held against a
 * scheduled ride so cancels are fee-free) + the dispatch poller core ([dispatchDue]).
 *
 * Dispatch semantics (the honest part):
 * - A scheduled ride is an INTENT. The real ride - with its server-SIGNED quote and
 *   any WALLET hold - is created through [RideService.create] at dispatch time, so
 *   pricing is correct for the moment the trip actually enters the pool and no hold
 *   sits idle for days (spec §pricing).
 * - Reminder hooks v1 = EVENT-CHAIN ONLY (no push channel exists yet): the poller
 *   appends `scheduled.ride.reminder` exactly once per record inside the configured
 *   lead window (reminderSent flag guards the single shot).
 * - Failed dispatch attempts (rider deleted, role changed, wallet drained, promo
 *   gone, city removed...) increment `attempts` and append
 *   `scheduled.ride.dispatch_failed` with the verbatim code; at maxAttempts the
 *   record goes DISPATCH_FAILED (terminal) - the poller can never spin forever.
 * - The poller is idempotent per tick and driven by the injected clock; tests call
 *   dispatchDue() directly, the deployment runs the background ticker (Application).
 */
class ScheduledRideService(
    private val store: ScheduledRideStore,
    private val rideService: RideService,
    private val users: UserStore,
    private val fares: () -> com.ridehailing.backend.fares.FareConfig,
    private val schedulingConfigProvider: (() -> SchedulingConfig?)? = null,
    private val clock: () -> Instant = Instant::now,
    private val eventRecorder: EventRecorder? = null,
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    data class CreateRequest(
        val pickupLat: Double,
        val pickupLon: Double,
        val dropoffLat: Double,
        val dropoffLon: Double,
        val city: String,
        val rideType: String,
        val paymentMethod: String,
        val scheduledForEpochSec: Long,
        val note: String? = null,
        val pickupName: String? = null,
        val dropoffName: String? = null,
    )

    sealed class CreateResult {
        data class Created(val scheduled: ScheduledRide) : CreateResult()
        data class Invalid(val field: String, val code: String) : CreateResult()
        data class Forbidden(val code: String) : CreateResult()
    }

    sealed class RescheduleResult {
        data class Updated(val scheduled: ScheduledRide) : RescheduleResult()
        data class NotFound(val code: String) : RescheduleResult()
        data class Conflict(val code: String) : RescheduleResult()
        data class Invalid(val field: String, val code: String) : RescheduleResult()
    }

    sealed class CancelResult {
        data class Cancelled(val scheduled: ScheduledRide) : CancelResult()
        data class NotFound(val code: String) : CancelResult()
        data class Conflict(val code: String) : CancelResult()
        data class Error(val status: Int, val code: String) : CancelResult()
    }

    /** Test/deployment observability for one poller tick (dispatchDue return). */
    data class DispatchReport(val dispatched: Int, val failed: Int, val reminded: Int)

    /** The live scheduling section with the safe defaults (provider may be absent in minimal graphs). */
    private fun schedulingCfg(): SchedulingConfig =
        schedulingConfigProvider?.invoke() ?: SchedulingConfig()

    /**
     * Shared pickup-window validation: too soon -> scheduled_too_soon, past the
     * horizon -> scheduled_too_far (400 with the verbatim code, both flows).
     */
    private fun windowError(scheduledForEpochSec: Long, nowSec: Long): CreateResult.Invalid? {
        val cfg = schedulingCfg()
        if (scheduledForEpochSec < nowSec + cfg.minLeadTimeSec) {
            return CreateResult.Invalid("scheduledForEpochSec", "scheduled_too_soon")
        }
        if (scheduledForEpochSec > nowSec + cfg.maxHorizonDays * 86400L) {
            return CreateResult.Invalid("scheduledForEpochSec", "scheduled_too_far")
        }
        return null
    }

    fun create(rider: User, req: CreateRequest): CreateResult {
        if (rider.role != Role.RIDER) return CreateResult.Forbidden("booking_role_required")
        val coords = listOf(req.pickupLat, req.pickupLon, req.dropoffLat, req.dropoffLon)
        if (coords.any { !it.isFinite() || kotlin.math.abs(it) > 180.0 }) {
            return CreateResult.Invalid("coordinates", "invalid_coordinates")
        }
        val cfg = fares()
        if (cfg.cities[req.city] == null) return CreateResult.Invalid("city", "unknown_city")
        if (cfg.cities[req.city]?.rideTypes?.get(req.rideType) == null) {
            return CreateResult.Invalid("rideType", "unknown_ride_type")
        }
        // Same payment-method surface as the real booking (the dispatch runs
        // RideService.create, which re-validates everything at dispatch time).
        if (req.paymentMethod != "CASH" && req.paymentMethod != "WALLET") {
            return CreateResult.Invalid("paymentMethod", "payment_method_unavailable")
        }
        // Round-37: ALL documented length bounds count code points (ride-create parity).
        if (req.note != null && req.note.lengthInCodePoints() > 500) {
            return CreateResult.Invalid("note", "note_too_long")
        }
        if (req.pickupName != null && req.pickupName.lengthInCodePoints() > 200) {
            return CreateResult.Invalid("pickupName", "pickup_name_too_long")
        }
        if (req.dropoffName != null && req.dropoffName.lengthInCodePoints() > 200) {
            return CreateResult.Invalid("dropoffName", "dropoff_name_too_long")
        }
        val now = clock().epochSecond
        windowError(req.scheduledForEpochSec, now)?.let { return it }

        val sr = ScheduledRide(
            id = com.ridehailing.backend.auth.Ids.newId(),
            riderId = rider.id,
            city = req.city,
            rideType = req.rideType,
            paymentMethod = req.paymentMethod,
            note = req.note?.trim()?.ifEmpty { null },
            pickupLat = req.pickupLat,
            pickupLon = req.pickupLon,
            dropoffLat = req.dropoffLat,
            dropoffLon = req.dropoffLon,
            pickupName = req.pickupName?.trim()?.ifEmpty { null },
            dropoffName = req.dropoffName?.trim()?.ifEmpty { null },
            scheduledForEpochSec = req.scheduledForEpochSec,
            status = ScheduledRideStatus.SCHEDULED,
            createdAtEpochSec = now,
            updatedAtEpochSec = now,
        )
        store.insert(sr)
        eventRecorder?.append(
            "scheduled.ride.created",
            mapOf(
                "scheduledRideId" to sr.id,
                "riderId" to rider.id,
                "city" to sr.city,
                "rideType" to sr.rideType,
                "scheduledForEpochSec" to sr.scheduledForEpochSec.toString(),
            ),
        )
        return CreateResult.Created(sr)
    }

    /** Owner-scoped read; unknown AND not-owned both answer scheduled_not_found (no existence leak). */
    fun getForRider(riderId: String, id: String): ScheduledRide? {
        val sr = store.byId(id) ?: return null
        if (sr.riderId != riderId) return null
        return sr
    }

    fun listForRider(riderId: String, limit: Int, offset: Int): List<ScheduledRide> =
        store.forRider(riderId, limit.coerceIn(1, 100), offset.coerceAtLeast(0))

    /**
     * Reschedule (edit before dispatch): owner + SCHEDULED only (DISPATCHED means
     * the real ride exists - it has its own cancel flow; 409 scheduled_not_editable).
     * v1 edit surface = the pickup time only; changing route/city is
     * cancel + re-create (honest scope note, mirrors the client card).
     */
    fun reschedule(riderId: String, id: String, scheduledForEpochSec: Long): RescheduleResult {
        val sr = store.byId(id) ?: return RescheduleResult.NotFound("scheduled_not_found")
        if (sr.riderId != riderId) return RescheduleResult.NotFound("scheduled_not_found")
        if (sr.status != ScheduledRideStatus.SCHEDULED) {
            return RescheduleResult.Conflict("scheduled_not_editable")
        }
        val now = clock().epochSecond
        val cfg = schedulingCfg()
        if (scheduledForEpochSec < now + cfg.minLeadTimeSec) {
            return RescheduleResult.Invalid("scheduledForEpochSec", "scheduled_too_soon")
        }
        if (scheduledForEpochSec > now + cfg.maxHorizonDays * 86400L) {
            return RescheduleResult.Invalid("scheduledForEpochSec", "scheduled_too_far")
        }
        val updated = store.updatePickupTime(id, scheduledForEpochSec, now)
            ?: return RescheduleResult.NotFound("scheduled_not_found")
        eventRecorder?.append(
            "scheduled.ride.updated",
            mapOf(
                "scheduledRideId" to id,
                "riderId" to riderId,
                "scheduledForEpochSec" to scheduledForEpochSec.toString(),
            ),
        )
        return RescheduleResult.Updated(updated)
    }

    /**
     * Rider cancel BEFORE dispatch: fee-free by construction - a scheduled ride never
     * held funds (the quote + any hold happen at dispatch). Non-SCHEDULED rows are
     * 409 scheduled_not_cancellable; unknown/not-owned 404 scheduled_not_found.
     * The optional reason (<= 200 code points) rides the event verbatim; catalog
     * enforcement stays a REAL-cancel concern (P8-1) - a scheduled cancel never
     * charges, so the fee-catalog machinery does not apply (honest scope note).
     */
    fun cancelByRider(riderId: String, id: String, reason: String? = null): CancelResult {
        val sr = store.byId(id) ?: return CancelResult.NotFound("scheduled_not_found")
        if (sr.riderId != riderId) return CancelResult.NotFound("scheduled_not_found")
        if (sr.status != ScheduledRideStatus.SCHEDULED) {
            return CancelResult.Conflict("scheduled_not_cancellable")
        }
        val trimmed = reason?.trim()?.ifEmpty { null }
        if (trimmed != null && trimmed.lengthInCodePoints() > com.ridehailing.backend.config.CancellationConfig.MAX_REQUEST_REASON_CHARS) {
            return CancelResult.Error(400, "cancel_reason_too_long")
        }
        val now = clock().epochSecond
        sr.status.requireTransitionTo(ScheduledRideStatus.CANCELLED_BY_RIDER)
        val cancelled = store.updateStatus(id, ScheduledRideStatus.CANCELLED_BY_RIDER, now)
            ?: return CancelResult.NotFound("scheduled_not_found")
        eventRecorder?.append(
            "scheduled.ride.cancelled",
            buildMap {
                put("scheduledRideId", id)
                put("riderId", riderId)
                put("by", "rider")
                if (trimmed != null) put("reason", trimmed)
            },
        )
        return CancelResult.Cancelled(cancelled)
    }

    /**
     * The dispatch poller tick. Called by the background ticker in deployments and
     * directly by tests (deterministic clock). Per due SCHEDULED record:
     * 1. reminder hook v1 (event chain, ONCE per record) when now >= scheduledFor -
     *    dispatchLeadTimeSec,
     * 2. dispatch when now >= scheduledFor: RideService.create with the stored intent,
     *    DISPATCHED + ride link on success, attempts++ / DISPATCH_FAILED on failure.
     */
    fun dispatchDue(nowEpochSec: Long = clock().epochSecond): DispatchReport {
        val cfg = schedulingCfg()
        // Pull everything whose pickup falls inside the LEAD WINDOW (or is already
        // due): reminder + dispatch both happen on rows in [now, now + lead].
        val due = store.scheduledUntil(nowEpochSec + cfg.dispatchLeadTimeSec, 50)
        var dispatched = 0
        var failed = 0
        var reminded = 0
        for (sr in due) {
            // 1. Single-shot reminder inside the lead window.
            if (!sr.reminderSent && nowEpochSec >= sr.scheduledForEpochSec - cfg.dispatchLeadTimeSec) {
                eventRecorder?.append(
                    "scheduled.ride.reminder",
                    mapOf(
                        "scheduledRideId" to sr.id,
                        "riderId" to sr.riderId,
                        "scheduledForEpochSec" to sr.scheduledForEpochSec.toString(),
                    ),
                )
                store.updateStatus(sr.id, ScheduledRideStatus.SCHEDULED, nowEpochSec, reminderSent = true)
                reminded++
            }
            // 2. Dispatch at/after the pickup time.
            if (nowEpochSec < sr.scheduledForEpochSec) continue
            val rider = users.findById(sr.riderId)
            val created = rider?.let {
                rideService.create(
                    it,
                    RideService.CreateRequest(
                        pickupLat = sr.pickupLat, pickupLon = sr.pickupLon,
                        dropoffLat = sr.dropoffLat, dropoffLon = sr.dropoffLon,
                        city = sr.city, rideType = sr.rideType,
                        paymentMethod = sr.paymentMethod, note = sr.note,
                        pickupName = sr.pickupName, dropoffName = sr.dropoffName,
                    ),
                )
            }
            when (created) {
                is RideService.CreateResult.Created -> {
                    store.updateStatus(sr.id, ScheduledRideStatus.DISPATCHED, nowEpochSec, rideId = created.ride.id)
                    eventRecorder?.append(
                        "scheduled.ride.dispatched",
                        mapOf(
                            "scheduledRideId" to sr.id,
                            "rideId" to created.ride.id,
                            "riderId" to sr.riderId,
                        ),
                    )
                    dispatched++
                }
                else -> {
                    val code = when (created) {
                        is RideService.CreateResult.Invalid -> created.code
                        is RideService.CreateResult.NotFound -> created.code
                        is RideService.CreateResult.Conflict -> created.code
                        is RideService.CreateResult.Forbidden -> created.code
                        null -> "rider_not_found"
                        // Unreachable (the outer when dispatched Created above) - exhaustiveness only.
                        else -> "unknown"
                    }
                    val attempts = sr.attempts + 1
                    val final = attempts >= cfg.maxAttempts
                    store.updateStatus(
                        sr.id,
                        if (final) ScheduledRideStatus.DISPATCH_FAILED else ScheduledRideStatus.SCHEDULED,
                        nowEpochSec,
                        attempts = attempts,
                    )
                    eventRecorder?.append(
                        "scheduled.ride.dispatch_failed",
                        mapOf(
                            "scheduledRideId" to sr.id,
                            "riderId" to sr.riderId,
                            "code" to code,
                            "attempts" to attempts.toString(),
                            "final" to final.toString(),
                        ),
                    )
                    failed++
                }
            }
        }
        return DispatchReport(dispatched, failed, reminded)
    }
}
