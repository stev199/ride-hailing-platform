package com.ridehailing.backend.rides

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.withUser
import com.ridehailing.backend.rbac.Perm
import com.ridehailing.backend.rbac.withPermission
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * P8-6 safety routes:
 * Emergency contacts (self-service, rider AND driver):
 * - GET /v1/me/contacts -> {contacts, limit: 5}
 * - POST /v1/me/contacts {name 1..64 cp, phone 6..24 digits/+} -> 201; 400
 *   invalid_name / invalid_phone; 409 contacts_limit_reached.
 * - DELETE /v1/me/contacts/{id} -> 204; 404 contact_not_found (owner-guarded).
 * SOS + check-in (participant-only, ACTIVE rides):
 * - POST /v1/rides/{id}/sos (no body required) -> 201 SafetyIncidentDto (OPEN,
 *   contacts snapshot); 404 ride_not_found / 403 not_your_ride / 409 sos_not_allowed.
 * - POST /v1/rides/{id}/checkin {ok: bool, note?} -> 200 {incident: null} on an
 *   all-well check-in; 201 {incident} when ok=false opens a CHECKIN_ALERT; 409
 *   checkin_not_allowed on terminal rides; 400 checkin_note_too_long.
 * Admin workflow (RBAC: SAFETY_READ/SAFETY_WRITE -> ops+support+super, Rbac.kt):
 * - GET /v1/admin/safety-incidents?status=OPEN|ACK|RESOLVED (+ offset pagination)
 * - GET /v1/admin/safety-incidents/{id}
 * - POST /v1/admin/safety-incidents/{id}/ack -> 200; 409 already_acknowledged
 * - POST /v1/admin/safety-incidents/{id}/resolve {resolution} -> 200; 400
 *   resolution_required / resolution_too_long; 409 already_resolved.
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class EmergencyContactDto(
    val id: String,
    val name: String,
    val phone: String,
    val createdAtEpochSec: Long,
)

private fun EmergencyContact.toDto() = EmergencyContactDto(
    id = id, name = name, phone = phone, createdAtEpochSec = createdAtEpochSec,
)

@Serializable
data class ContactListDto(val contacts: List<EmergencyContactDto>, val limit: Int)

@Serializable
data class IncidentContactDto(val name: String, val phone: String)

@Serializable
data class SafetyIncidentDto(
    val id: String,
    val rideId: String,
    val reporterId: String,
    val reporterRole: String,
    val type: String,
    val status: String,
    /** The SOS-time emergency-contact snapshot (empty for CHECKIN_ALERT). */
    val contacts: List<IncidentContactDto>,
    val note: String?,
    val ackedAtEpochSec: Long?,
    val resolution: String?,
    val resolvedAtEpochSec: Long?,
    val createdAtEpochSec: Long,
)

private val contactsJson = Json { ignoreUnknownKeys = true }

private fun parseSnapshot(json: String?): List<IncidentContactDto> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        contactsJson.decodeFromString<List<IncidentContactDto>>(json)
    } catch (_: Exception) {
        emptyList() // a broken snapshot degrades to an empty list, never a 500
    }
}

private fun SafetyIncident.toDto() = SafetyIncidentDto(
    id = id, rideId = rideId, reporterId = reporterId, reporterRole = reporterRole,
    type = type, status = status, contacts = parseSnapshot(contactsJson), note = note,
    ackedAtEpochSec = ackedAtEpochSec, resolution = resolution,
    resolvedAtEpochSec = resolvedAtEpochSec, createdAtEpochSec = createdAtEpochSec,
)

@Serializable
data class AdminIncidentListDto(
    val incidents: List<SafetyIncidentDto>,
    val limit: Int,
    val offset: Int,
)

@Serializable
data class CheckinResultDto(val incident: SafetyIncidentDto?)

/** {ok: bool required, note?: string} - absent/null ok = shape failure (400 invalid_body). */
private sealed class CheckinBody {
    data class Ok(val ok: Boolean, val note: String?) : CheckinBody()
    data class Bad(val message: String) : CheckinBody()
}

private suspend fun ApplicationCall.decodeCheckinBody(): CheckinBody {
    val raw = receiveText()
    if (raw.isBlank()) return CheckinBody.Bad("checkin body must be a JSON object with a boolean ok")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return CheckinBody.Bad("checkin body must be a JSON object with a boolean ok")
    }
    if (obj !is JsonObject) return CheckinBody.Bad("checkin body must be a JSON object with a boolean ok")
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull
        ?: return CheckinBody.Bad("ok is required and must be a boolean")
    val note = (obj["note"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return CheckinBody.Ok(ok, note)
}

/** {name: string, phone: string} both REQUIRED strings. */
private sealed class ContactBody {
    data class Ok(val name: String, val phone: String) : ContactBody()
    data class Bad(val message: String) : ContactBody()
}

private suspend fun ApplicationCall.decodeContactBody(): ContactBody {
    val raw = receiveText()
    if (raw.isBlank()) return ContactBody.Bad("contact body must be a JSON object with name and phone")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return ContactBody.Bad("contact body must be a JSON object with name and phone")
    }
    if (obj !is JsonObject) return ContactBody.Bad("contact body must be a JSON object with name and phone")
    val name = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return ContactBody.Bad("name is required and must be a string")
    val phone = (obj["phone"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return ContactBody.Bad("phone is required and must be a string")
    return ContactBody.Ok(name, phone)
}

/** Resolve body: REQUIRED string (AdminReportRoutes.decodeResolution pattern). */
private suspend fun ApplicationCall.decodeResolution(): String? {
    val raw = receiveText()
    if (raw.isBlank()) return null
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return null
    }
    if (obj !is JsonObject) return null
    return (obj["resolution"] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

fun Route.safetyRoutes(service: AuthService, safety: SafetyService) {
    route("/v1/me/contacts") {
        get {
            call.withUser(service) { user ->
                call.respond(
                    HttpStatusCode.OK,
                    ContactListDto(contacts = safety.contactsOf(user).map { it.toDto() }, limit = SafetyService.MAX_CONTACTS),
                )
            }
        }
        post {
            call.withUser(service) { user ->
                val decoded = call.decodeContactBody()
                if (decoded is ContactBody.Bad) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", decoded.message))
                    return@withUser
                }
                when (val r = safety.addContact(user, (decoded as ContactBody.Ok).name, decoded.phone)) {
                    is SafetyService.ContactResult.Added ->
                        call.respond(HttpStatusCode.Created, r.contact.toDto())
                    is SafetyService.ContactResult.Deleted ->
                        call.respond(HttpStatusCode.InternalServerError, err("internal", "unreachable"))
                    is SafetyService.ContactResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Contact refused: ${r.code}"))
                }
            }
        }
        delete("/{id}") {
            call.withUser(service) { user ->
                when (val r = safety.removeContact(user, call.parameters["id"] ?: "")) {
                    is SafetyService.ContactResult.Deleted -> call.respond(HttpStatusCode.NoContent)
                    is SafetyService.ContactResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Contact refused: ${r.code}"))
                    is SafetyService.ContactResult.Added ->
                        call.respond(HttpStatusCode.InternalServerError, err("internal", "unreachable"))
                }
            }
        }
    }
    post("/v1/rides/{id}/sos") {
        call.withUser(service) { user ->
            when (val r = safety.sos(user, call.parameters["id"] ?: "")) {
                is SafetyService.IncidentResult.Created ->
                    call.respond(HttpStatusCode.Created, r.incident.toDto())
                is SafetyService.IncidentResult.CheckinOk ->
                    call.respond(HttpStatusCode.InternalServerError, err("internal", "unreachable"))
                is SafetyService.IncidentResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "SOS refused: ${r.code}"))
            }
        }
    }
    post("/v1/rides/{id}/checkin") {
        call.withUser(service) { user ->
            val decoded = call.decodeCheckinBody()
            if (decoded is CheckinBody.Bad) {
                call.respond(HttpStatusCode.BadRequest, err("invalid_body", decoded.message))
                return@withUser
            }
            when (val r = safety.checkin(user, call.parameters["id"] ?: "", (decoded as CheckinBody.Ok).ok, decoded.note)) {
                is SafetyService.IncidentResult.CheckinOk ->
                    call.respond(HttpStatusCode.OK, CheckinResultDto(incident = null))
                is SafetyService.IncidentResult.Created ->
                    call.respond(HttpStatusCode.Created, CheckinResultDto(incident = r.incident.toDto()))
                is SafetyService.IncidentResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Check-in refused: ${r.code}"))
            }
        }
    }
}

/** P8-6 admin incident workflow (spec admin §safety). */
fun Route.adminSafetyRoutes(service: AuthService, safety: SafetyService) {
    route("/v1/admin/safety-incidents") {
        get {
            call.withPermission(service, Perm.SAFETY_READ) { _ ->
                val rawLimit = call.request.queryParameters["limit"]
                val rawOffset = call.request.queryParameters["offset"]
                val limit = rawLimit?.toIntOrNull()
                val offset = rawOffset?.toIntOrNull()
                if (rawLimit != null && (limit == null || limit < 1 || limit > 500)) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..500"))
                    return@withPermission
                }
                if (rawOffset != null && (offset == null || offset < 0)) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "offset must be a non-negative integer"))
                    return@withPermission
                }
                val status = call.request.queryParameters["status"]?.let { raw ->
                    if (raw in SafetyService.STATUSES) raw else run {
                        call.respond(HttpStatusCode.BadRequest, err("invalid_status", "Unknown incident status: $raw"))
                        return@withPermission
                    }
                }
                val rows = safety.list(status, limit ?: 50, offset ?: 0)
                call.respond(
                    HttpStatusCode.OK,
                    AdminIncidentListDto(incidents = rows.map { it.toDto() }, limit = limit ?: 50, offset = offset ?: 0),
                )
            }
        }
        get("/{id}") {
            call.withPermission(service, Perm.SAFETY_READ) { _ ->
                val incident = safety.byId(call.parameters["id"] ?: "")
                if (incident == null) {
                    call.respond(HttpStatusCode.NotFound, err("incident_not_found", "No such incident"))
                } else {
                    call.respond(HttpStatusCode.OK, incident.toDto())
                }
            }
        }
        post("/{id}/ack") {
            call.withPermission(service, Perm.SAFETY_WRITE) { admin ->
                when (val r = safety.ack(admin, call.parameters["id"] ?: "")) {
                    is SafetyService.AdminResult.Updated ->
                        call.respond(HttpStatusCode.OK, r.incident.toDto())
                    is SafetyService.AdminResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Ack refused: ${r.code}"))
                }
            }
        }
        post("/{id}/resolve") {
            call.withPermission(service, Perm.SAFETY_WRITE) { admin ->
                val resolution = call.decodeResolution() ?: run {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        err("invalid_body", "resolution is required and must be a string"),
                    )
                    return@withPermission
                }
                when (val r = safety.resolve(admin, call.parameters["id"] ?: "", resolution)) {
                    is SafetyService.AdminResult.Updated ->
                        call.respond(HttpStatusCode.OK, r.incident.toDto())
                    is SafetyService.AdminResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Resolve refused: ${r.code}"))
                }
            }
        }
    }
}
