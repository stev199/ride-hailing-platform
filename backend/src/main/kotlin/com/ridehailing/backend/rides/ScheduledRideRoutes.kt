package com.ridehailing.backend.rides

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.withUser
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * P8-3 scheduled-ride routes (rider booking-intent surface):
 * - POST /v1/scheduled-rides - RIDER only (403 booking_role_required): creates the
 *   SCHEDULED intent (window-validated against the admin scheduling config; NO quote,
 *   NO hold - both happen at dispatch).
 * - GET /v1/scheduled-rides - the rider's own intents, newest first (same pagination
 *   contract + malformed-param 400 guard as GET /v1/rides).
 * - GET /v1/scheduled-rides/{id} - owner-scoped (404 scheduled_not_found for unknown
 *   AND not-owned: no existence leak).
 * - PATCH /v1/scheduled-rides/{id} - reschedule {scheduledForEpochSec}; SCHEDULED
 *   rows only (409 scheduled_not_editable after dispatch).
 * - POST /v1/scheduled-rides/{id}/cancel - fee-free owner cancel BEFORE dispatch
 *   (nothing was ever held); optional reason body rides the event verbatim.
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class ScheduledRideCreateRequest(
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val city: String,
    val rideType: String,
    val paymentMethod: String = "CASH",
    val scheduledForEpochSec: Long,
    val note: String? = null,
    val pickupName: String? = null,
    val dropoffName: String? = null,
)

@Serializable
data class ScheduledRideRescheduleRequest(
    val scheduledForEpochSec: Long,
)

@Serializable
data class ScheduledRideDto(
    val id: String,
    val status: String,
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
    val scheduledForEpochSec: Long,
    /** The REAL ride created at dispatch (null until then). */
    val rideId: String? = null,
    val attempts: Int = 0,
    val reminderSent: Boolean = false,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
)

@Serializable
data class ScheduledRideListDto(
    val scheduledRides: List<ScheduledRideDto>,
    val limit: Int,
    val offset: Int,
)

private fun ScheduledRide.toDto() = ScheduledRideDto(
    id = id,
    status = status.name,
    city = city,
    rideType = rideType,
    paymentMethod = paymentMethod,
    note = note,
    pickupLat = pickupLat,
    pickupLon = pickupLon,
    dropoffLat = dropoffLat,
    dropoffLon = dropoffLon,
    pickupName = pickupName,
    dropoffName = dropoffName,
    scheduledForEpochSec = scheduledForEpochSec,
    rideId = rideId,
    attempts = attempts,
    reminderSent = reminderSent,
    createdAtEpochSec = createdAtEpochSec,
    updatedAtEpochSec = updatedAtEpochSec,
)

/** P8-1 optional cancel body decode pattern (absent/null = no reason). */
private sealed class SchedCancelBody {
    data class Ok(val reason: String?) : SchedCancelBody()
    data class Bad(val message: String) : SchedCancelBody()
}

private suspend fun ApplicationCall.decodeSchedCancelBody(): SchedCancelBody {
    val raw = receiveText()
    if (raw.isBlank()) return SchedCancelBody.Ok(null)
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return SchedCancelBody.Bad("cancel body must be a JSON object with an optional string reason")
    }
    if (obj !is JsonObject) return SchedCancelBody.Bad("cancel body must be a JSON object with an optional string reason")
    return when (val r = obj["reason"]) {
        null, is JsonNull -> SchedCancelBody.Ok(null)
        is JsonPrimitive -> if (r.isString) SchedCancelBody.Ok(r.content) else SchedCancelBody.Bad("reason must be a string")
        else -> SchedCancelBody.Bad("reason must be a string")
    }
}

fun Route.scheduledRideRoutes(service: AuthService, scheduled: ScheduledRideService) {
    post("/v1/scheduled-rides") {
        call.withUser(service) { user ->
            val req = call.receive<ScheduledRideCreateRequest>()
            when (val r = scheduled.create(user, ScheduledRideService.CreateRequest(
                pickupLat = req.pickupLat, pickupLon = req.pickupLon,
                dropoffLat = req.dropoffLat, dropoffLon = req.dropoffLon,
                city = req.city, rideType = req.rideType,
                paymentMethod = req.paymentMethod,
                scheduledForEpochSec = req.scheduledForEpochSec,
                note = req.note, pickupName = req.pickupName, dropoffName = req.dropoffName,
            ))) {
                is ScheduledRideService.CreateResult.Created ->
                    call.respond(HttpStatusCode.Created, r.scheduled.toDto())
                is ScheduledRideService.CreateResult.Invalid ->
                    call.respond(
                        HttpStatusCode.BadRequest,
                        err(r.code, "Invalid scheduled ride request: ${r.field}"),
                    )
                is ScheduledRideService.CreateResult.Forbidden ->
                    call.respond(HttpStatusCode.Forbidden, err(r.code, "Only riders can schedule rides"))
            }
        }
    }
    get("/v1/scheduled-rides") {
        call.withUser(service) { user ->
            val limitRaw = call.request.queryParameters["limit"]
            val offsetRaw = call.request.queryParameters["offset"]
            val limit = limitRaw?.toIntOrNull() ?: 20
            val offset = offsetRaw?.toIntOrNull() ?: 0
            // ST201 guard (rides pattern): present-but-malformed pagination is 400.
            val malformed = (limitRaw != null && limitRaw.toIntOrNull() == null) ||
                (offsetRaw != null && offsetRaw.toIntOrNull() == null)
            if (malformed || limit !in 1..100 || offset < 0) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    err("invalid_pagination", "limit must be an integer in 1..100, offset must be an integer >= 0"),
                )
                return@withUser
            }
            val list = scheduled.listForRider(user.id, limit, offset).map { it.toDto() }
            call.respond(HttpStatusCode.OK, ScheduledRideListDto(scheduledRides = list, limit = limit, offset = offset))
        }
    }
    get("/v1/scheduled-rides/{id}") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            val sr = scheduled.getForRider(user.id, id)
            if (sr == null) {
                call.respond(HttpStatusCode.NotFound, err("scheduled_not_found", "Scheduled ride not found"))
            } else {
                call.respond(HttpStatusCode.OK, sr.toDto())
            }
        }
    }
    patch("/v1/scheduled-rides/{id}") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            val req = call.receive<ScheduledRideRescheduleRequest>()
            when (val r = scheduled.reschedule(user.id, id, req.scheduledForEpochSec)) {
                is ScheduledRideService.RescheduleResult.Updated ->
                    call.respond(HttpStatusCode.OK, r.scheduled.toDto())
                is ScheduledRideService.RescheduleResult.NotFound ->
                    call.respond(HttpStatusCode.NotFound, err(r.code, "Scheduled ride not found"))
                is ScheduledRideService.RescheduleResult.Conflict ->
                    call.respond(HttpStatusCode.Conflict, err(r.code, "Scheduled ride cannot be edited"))
                is ScheduledRideService.RescheduleResult.Invalid ->
                    call.respond(
                        HttpStatusCode.BadRequest,
                        err(r.code, "Invalid reschedule request: ${r.field}"),
                    )
            }
        }
    }
    post("/v1/scheduled-rides/{id}/cancel") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            val body = call.decodeSchedCancelBody()
            if (body is SchedCancelBody.Bad) {
                call.respond(HttpStatusCode.BadRequest, err("invalid_body", body.message))
                return@withUser
            }
            when (val r = scheduled.cancelByRider(user.id, id, (body as SchedCancelBody.Ok).reason)) {
                is ScheduledRideService.CancelResult.Cancelled ->
                    call.respond(HttpStatusCode.OK, r.scheduled.toDto())
                is ScheduledRideService.CancelResult.NotFound ->
                    call.respond(HttpStatusCode.NotFound, err(r.code, "Scheduled ride not found"))
                is ScheduledRideService.CancelResult.Conflict ->
                    call.respond(HttpStatusCode.Conflict, err(r.code, "Scheduled ride cannot be cancelled"))
                is ScheduledRideService.CancelResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Cancellation refused: ${r.code}"))
            }
        }
    }
}
