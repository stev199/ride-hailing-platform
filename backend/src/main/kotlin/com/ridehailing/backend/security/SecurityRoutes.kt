package com.ridehailing.backend.security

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
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * P9-4 security center routes.
 *
 * Rider privacy center (hard constraint 8, self-service):
 * - POST /v1/privacy/export-request {note?} -> 201 SecurityEventDto
 *   (DATA_EXPORT_REQUEST, OPEN); 400 note_too_long.
 * - POST /v1/privacy/delete-request {note?} -> 201 (DATA_DELETE_REQUEST); 400
 *   note_too_long. Fulfillment is admin-side (below) - the request queues first.
 * - GET /v1/privacy/requests -> the caller's OWN privacy requests (newest first).
 *
 * Admin queue (RBAC: SECURITY_READ/SECURITY_WRITE -> super+ops, Rbac.kt decision):
 * - GET /v1/admin/security/events?status=OPEN|RESOLVED&type=...&limit&offset
 *   (D49-style paging: limit 1..500 default 50, offset >= 0; 400 invalid_status /
 *   invalid_type / invalid_pagination).
 * - GET /v1/admin/security/events/{id} -> 404 security_event_not_found.
 * - POST /v1/admin/security/events/{id}/resolve {resolution} -> 200; 400
 *   resolution_required / resolution_too_long; 409 already_resolved.
 * - POST /v1/admin/security/events/{id}/fulfill-delete -> 200 (REAL account
 *   deletion: DELETED + sessions revoked + audited); 404 security_event_not_found /
 *   400 not_a_delete_request / 409 already_resolved / 403 self_delete_forbidden /
 *   404 user_not_found.
 * - POST /v1/admin/security/doc-rechecks {userId, note?} -> 201 (DOC_RECHECK
 *   queue row); 400 user_not_found / note_too_long. The re-review itself stays
 *   the P6-1 VERIFIER flow.
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class SecurityEventDto(
    val id: String,
    val type: String,
    val userId: String?,
    val detail: String?,
    val status: String,
    val resolution: String?,
    val resolvedAtEpochSec: Long?,
    val createdAtEpochSec: Long,
)

private fun SecurityEvent.toDto() = SecurityEventDto(
    id = id, type = type.name, userId = userId, detail = detail, status = status.name,
    resolution = resolution, resolvedAtEpochSec = resolvedAtEpochSec, createdAtEpochSec = createdAtEpochSec,
)

@Serializable
data class AdminSecurityEventListDto(
    val events: List<SecurityEventDto>,
    val limit: Int,
    val offset: Int,
)

@Serializable
data class PrivacyRequestListDto(val requests: List<SecurityEventDto>, val limit: Int, val offset: Int)

/** {note?: string} - absent body / empty object fine. */
private suspend fun ApplicationCall.decodeNote(): String? {
    val raw = receiveText()
    if (raw.isBlank()) return null
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return null
    }
    if (obj !is JsonObject) return null
    return (obj["note"] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** {resolution: string REQUIRED} (AdminReportRoutes/SafetyRoutes pattern). */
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

private suspend fun ApplicationCall.decodeDocRecheck(): Pair<String, String?>? {
    val raw = receiveText()
    if (raw.isBlank()) return null
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return null
    }
    if (obj !is JsonObject) return null
    val userId = (obj["userId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val note = (obj["note"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return userId to note
}

/** Rider privacy center (hard constraint 8). */
fun Route.privacyRoutes(service: AuthService, security: SecurityService) {
    route("/v1/privacy") {
        post("/export-request") {
            call.withUser(service) { user ->
                when (val r = security.requestExport(user, call.decodeNote())) {
                    is SecurityService.RequestResult.Created ->
                        call.respond(HttpStatusCode.Created, r.event.toDto())
                    is SecurityService.RequestResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Privacy request refused: ${r.code}"))
                }
            }
        }
        post("/delete-request") {
            call.withUser(service) { user ->
                when (val r = security.requestDelete(user, call.decodeNote())) {
                    is SecurityService.RequestResult.Created ->
                        call.respond(HttpStatusCode.Created, r.event.toDto())
                    is SecurityService.RequestResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Privacy request refused: ${r.code}"))
                }
            }
        }
        get("/requests") {
            call.withUser(service) { user ->
                val rawLimit = call.request.queryParameters["limit"]
                val rawOffset = call.request.queryParameters["offset"]
                val limit = rawLimit?.toIntOrNull()
                val offset = rawOffset?.toIntOrNull()
                if (rawLimit != null && (limit == null || limit < 1 || limit > 500)) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..500"))
                    return@withUser
                }
                if (rawOffset != null && (offset == null || offset < 0)) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "offset must be a non-negative integer"))
                    return@withUser
                }
                val lim = limit ?: 50
                val off = offset ?: 0
                call.respond(
                    HttpStatusCode.OK,
                    PrivacyRequestListDto(
                        requests = security.ownRequests(user.id, lim, off).map { it.toDto() },
                        limit = lim, offset = off,
                    ),
                )
            }
        }
    }
}

/** P9-4 admin security center (spec admin §security center). */
fun Route.adminSecurityRoutes(service: AuthService, security: SecurityService) {
    route("/v1/admin/security/events") {
        get {
            call.withPermission(service, Perm.SECURITY_READ) { _ ->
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
                    if (raw in SecurityService.STATUSES) {
                        SecurityEventStatus.valueOf(raw)
                    } else {
                        call.respond(HttpStatusCode.BadRequest, err("invalid_status", "Unknown security event status: $raw"))
                        return@withPermission
                    }
                }
                val type = call.request.queryParameters["type"]?.let { raw ->
                    if (raw in SecurityService.TYPES) {
                        SecurityEventType.valueOf(raw)
                    } else {
                        call.respond(HttpStatusCode.BadRequest, err("invalid_type", "Unknown security event type: $raw"))
                        return@withPermission
                    }
                }
                val lim = limit ?: 50
                val off = offset ?: 0
                call.respond(
                    HttpStatusCode.OK,
                    AdminSecurityEventListDto(
                        events = security.list(status, type, lim, off).map { it.toDto() },
                        limit = lim, offset = off,
                    ),
                )
            }
        }
        get("/{id}") {
            call.withPermission(service, Perm.SECURITY_READ) { _ ->
                val event = security.byId(call.parameters["id"] ?: "")
                if (event == null) {
                    call.respond(HttpStatusCode.NotFound, err("security_event_not_found", "No such security event"))
                } else {
                    call.respond(HttpStatusCode.OK, event.toDto())
                }
            }
        }
        post("/{id}/resolve") {
            call.withPermission(service, Perm.SECURITY_WRITE) { _ ->
                val resolution = call.decodeResolution() ?: run {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        err("invalid_body", "resolution is required and must be a string"),
                    )
                    return@withPermission
                }
                when (val r = security.resolve(call.parameters["id"] ?: "", resolution)) {
                    is SecurityService.AdminResult.Updated ->
                        call.respond(HttpStatusCode.OK, r.event.toDto())
                    is SecurityService.AdminResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Resolve refused: ${r.code}"))
                }
            }
        }
        post("/{id}/fulfill-delete") {
            call.withPermission(service, Perm.SECURITY_WRITE) { admin ->
                when (val r = security.fulfillDelete(admin, call.parameters["id"] ?: "")) {
                    is SecurityService.FulfillResult.Deleted ->
                        call.respond(HttpStatusCode.OK, r.event.toDto())
                    is SecurityService.FulfillResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Delete fulfillment refused: ${r.code}"))
                }
            }
        }
    }
    post("/v1/admin/security/doc-rechecks") {
        call.withPermission(service, Perm.SECURITY_WRITE) { _ ->
            val body = call.decodeDocRecheck() ?: run {
                call.respond(
                    HttpStatusCode.BadRequest,
                    err("invalid_body", "userId is required and must be a string"),
                )
                return@withPermission
            }
            when (val r = security.createDocRecheck(body.first, body.second)) {
                is SecurityService.AdminResult.Updated ->
                    call.respond(HttpStatusCode.Created, r.event.toDto())
                is SecurityService.AdminResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Doc re-check refused: ${r.code}"))
            }
        }
    }
}
