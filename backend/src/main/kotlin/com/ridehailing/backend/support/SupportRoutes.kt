package com.ridehailing.backend.support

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
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * P8-7 support routes (spec: rider/driver support tickets w/ chat thread; admin
 * support inbox w/ SLA timers).
 *
 * Participant surface (any authenticated user, creator-guarded):
 * - POST /v1/support/tickets {category, subject 1..200cp, body 1..500cp, rideId?}
 *   -> 201 {ticket, message}; 400 invalid_category / invalid_subject /
 *   subject_too_long / message_required / message_too_long; 404 ride_not_found.
 * - GET /v1/support/tickets -> the caller's own tickets, newest first (D49
 *   pagination, limit 1..500 default 25; 400 invalid_pagination).
 * - GET /v1/support/tickets/{id} -> {ticket, messages}; 403 not_your_ticket /
 *   404 ticket_not_found.
 * - POST /v1/support/tickets/{id}/messages {body} -> 200 {ticket, messages}
 *   (participant reply on ANSWERED re-opens: status OPEN in the response); 400
 *   message_required / message_too_long; 403 not_your_ticket; 404
 *   ticket_not_found; 409 ticket_resolved.
 *
 * Admin inbox (RBAC: SUPPORT_READ/SUPPORT_WRITE -> ops+support+super, Rbac.kt):
 * - GET /v1/admin/support-tickets?status=OPEN|ANSWERED|RESOLVED (+ pagination);
 *   400 invalid_status / invalid_pagination.
 * - GET /v1/admin/support-tickets/{id}; 404 ticket_not_found.
 * - POST /v1/admin/support-tickets/{id}/messages {body} -> admin reply anchors the
 *   24h first-response SLA (OPEN -> ANSWERED on the first admin message).
 * - POST /v1/admin/support-tickets/{id}/resolve {resolution} -> 200; 400
 *   resolution_required / resolution_too_long; 409 ticket_resolved.
 *
 * SLA honesty: firstResponseDueAtEpochSec + firstResponseBreached are COMPUTED per
 * response from created_at/first_response_at - never stored (SupportService KDoc).
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class SupportTicketDto(
    val id: String,
    val rideId: String?,
    val creatorId: String,
    val creatorRole: String,
    val category: String,
    val subject: String,
    val status: String,
    val resolution: String?,
    val firstResponseAtEpochSec: Long?,
    /** COMPUTED: createdAt + 24h - the SLA due line for the inbox timer. */
    val firstResponseDueAtEpochSec: Long,
    /** COMPUTED: unanswered (OPEN) past due - never stored, always fresh. */
    val firstResponseBreached: Boolean,
    val resolvedAtEpochSec: Long?,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
)

@Serializable
data class SupportMessageDto(
    val id: String,
    val ticketId: String,
    val senderId: String,
    val senderRole: String,
    val body: String,
    val createdAtEpochSec: Long,
)

@Serializable
data class SupportTicketDetailDto(
    val ticket: SupportTicketDto,
    val messages: List<SupportMessageDto>,
)

@Serializable
data class SupportTicketListDto(
    val tickets: List<SupportTicketDto>,
    val limit: Int,
    val offset: Int,
)

private fun SupportTicket.toDto(service: SupportService) = SupportTicketDto(
    id = id, rideId = rideId, creatorId = creatorId, creatorRole = creatorRole,
    category = category, subject = subject, status = status, resolution = resolution,
    firstResponseAtEpochSec = firstResponseAtEpochSec,
    firstResponseDueAtEpochSec = service.firstResponseDueAtEpochSec(this),
    firstResponseBreached = service.slaBreached(this),
    resolvedAtEpochSec = resolvedAtEpochSec,
    createdAtEpochSec = createdAtEpochSec, updatedAtEpochSec = updatedAtEpochSec,
)

private fun SupportMessage.toDto() = SupportMessageDto(
    id = id, ticketId = ticketId, senderId = senderId, senderRole = senderRole,
    body = body, createdAtEpochSec = createdAtEpochSec,
)

private fun detailOf(ticket: SupportTicket, service: SupportService) = SupportTicketDetailDto(
    ticket = ticket.toDto(service),
    messages = service.messages(ticket.id).map { it.toDto() },
)

/** Create body: category + subject REQUIRED strings, body REQUIRED string, rideId optional. */
private sealed class CreateBody {
    data class Ok(val category: String, val subject: String, val body: String, val rideId: String?) : CreateBody()
    data class Bad(val message: String) : CreateBody()
}

private suspend fun ApplicationCall.decodeCreateBody(): CreateBody {
    val raw = receiveText()
    if (raw.isBlank()) return CreateBody.Bad("ticket body must be a JSON object with category, subject and body")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return CreateBody.Bad("ticket body must be a JSON object with category, subject and body")
    }
    if (obj !is JsonObject) {
        return CreateBody.Bad("ticket body must be a JSON object with category, subject and body")
    }
    val category = (obj["category"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return CreateBody.Bad("category is required and must be a string")
    val subject = (obj["subject"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return CreateBody.Bad("subject is required and must be a string")
    val body = (obj["body"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return CreateBody.Bad("body is required and must be a string")
    val rideId = (obj["rideId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return CreateBody.Ok(category, subject, body, rideId)
}

/** Message body: REQUIRED string. */
private sealed class MessageBody {
    data class Ok(val body: String) : MessageBody()
    data class Bad(val message: String) : MessageBody()
}

private suspend fun ApplicationCall.decodeMessageBody(): MessageBody {
    val raw = receiveText()
    if (raw.isBlank()) return MessageBody.Bad("message body must be a JSON object with body")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return MessageBody.Bad("message body must be a JSON object with body")
    }
    if (obj !is JsonObject) return MessageBody.Bad("message body must be a JSON object with body")
    val body = (obj["body"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return MessageBody.Bad("body is required and must be a string")
    return MessageBody.Ok(body)
}

/** Resolve body: REQUIRED string (SafetyRoutes.decodeResolution pattern). */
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

/** D49 pagination check; returns null after responding 400 invalid_pagination. */
private suspend fun ApplicationCall.paginationOrNull(): Pair<Int, Int>? {
    val rawLimit = request.queryParameters["limit"]
    val rawOffset = request.queryParameters["offset"]
    val limit = rawLimit?.toIntOrNull()
    val offset = rawOffset?.toIntOrNull()
    if (rawLimit != null && (limit == null || limit < 1 || limit > SupportService.MAX_LIMIT)) {
        respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..${SupportService.MAX_LIMIT}"))
        return null
    }
    if (rawOffset != null && (offset == null || offset < 0)) {
        respond(HttpStatusCode.BadRequest, err("invalid_pagination", "offset must be a non-negative integer"))
        return null
    }
    return (limit ?: SupportService.DEFAULT_LIMIT) to (offset ?: 0)
}

fun Route.supportRoutes(service: AuthService, support: SupportService) {
    route("/v1/support/tickets") {
        post {
            call.withUser(service) { user ->
                val decoded = call.decodeCreateBody()
                if (decoded is CreateBody.Bad) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", decoded.message))
                    return@withUser
                }
                val b = decoded as CreateBody.Ok
                when (val r = support.create(user, b.category, b.subject, b.body, b.rideId)) {
                    is SupportService.CreateResult.Created ->
                        call.respond(
                            HttpStatusCode.Created,
                            SupportTicketDetailDto(
                                ticket = r.ticket.toDto(support),
                                messages = listOf(r.message.toDto()),
                            ),
                        )
                    is SupportService.CreateResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Ticket refused: ${r.code}"))
                }
            }
        }
        get {
            call.withUser(service) { user ->
                val (limit, offset) = call.paginationOrNull() ?: return@withUser
                val rows = support.mine(user, limit, offset)
                call.respond(
                    HttpStatusCode.OK,
                    SupportTicketListDto(
                        tickets = rows.map { it.toDto(support) },
                        limit = limit,
                        offset = offset,
                    ),
                )
            }
        }
        get("/{id}") {
            call.withUser(service) { user ->
                when (val r = support.detail(user, call.parameters["id"] ?: "")) {
                    is SupportService.AccessResult.Found ->
                        call.respond(HttpStatusCode.OK, detailOf(r.ticket, support))
                    is SupportService.AccessResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Ticket refused: ${r.code}"))
                }
            }
        }
        post("/{id}/messages") {
            call.withUser(service) { user ->
                val decoded = call.decodeMessageBody()
                if (decoded is MessageBody.Bad) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", decoded.message))
                    return@withUser
                }
                when (val r = support.postMessage(user, call.parameters["id"] ?: "", (decoded as MessageBody.Ok).body)) {
                    is SupportService.PostResult.Posted ->
                        call.respond(HttpStatusCode.OK, detailOf(r.ticket, support))
                    is SupportService.PostResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Message refused: ${r.code}"))
                }
            }
        }
    }
}

/** P8-7 admin support inbox (spec admin §support). */
fun Route.adminSupportRoutes(service: AuthService, support: SupportService) {
    route("/v1/admin/support-tickets") {
        get {
            call.withPermission(service, Perm.SUPPORT_READ) { _ ->
                val (lim, off) = call.paginationOrNull() ?: return@withPermission
                val status = call.request.queryParameters["status"]?.let { raw ->
                    if (raw in SupportService.STATUSES) raw else run {
                        call.respond(HttpStatusCode.BadRequest, err("invalid_status", "Unknown ticket status: $raw"))
                        return@withPermission
                    }
                }
                val rows = support.list(status, lim, off)
                call.respond(
                    HttpStatusCode.OK,
                    SupportTicketListDto(tickets = rows.map { it.toDto(support) }, limit = lim, offset = off),
                )
            }
        }
        get("/{id}") {
            call.withPermission(service, Perm.SUPPORT_READ) { _ ->
                val ticket = support.byId(call.parameters["id"] ?: "")
                if (ticket == null) {
                    call.respond(HttpStatusCode.NotFound, err("ticket_not_found", "No such ticket"))
                } else {
                    call.respond(HttpStatusCode.OK, detailOf(ticket, support))
                }
            }
        }
        post("/{id}/messages") {
            call.withPermission(service, Perm.SUPPORT_WRITE) { admin ->
                val decoded = call.decodeMessageBody()
                if (decoded is MessageBody.Bad) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", decoded.message))
                    return@withPermission
                }
                when (val r = support.postMessage(admin, call.parameters["id"] ?: "", (decoded as MessageBody.Ok).body)) {
                    is SupportService.PostResult.Posted ->
                        call.respond(HttpStatusCode.OK, detailOf(r.ticket, support))
                    is SupportService.PostResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Message refused: ${r.code}"))
                }
            }
        }
        post("/{id}/resolve") {
            call.withPermission(service, Perm.SUPPORT_WRITE) { admin ->
                val resolution = call.decodeResolution() ?: run {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        err("invalid_body", "resolution is required and must be a string"),
                    )
                    return@withPermission
                }
                when (val r = support.resolve(admin, call.parameters["id"] ?: "", resolution)) {
                    is SupportService.ResolveResult.Resolved ->
                        call.respond(HttpStatusCode.OK, detailOf(r.ticket, support))
                    is SupportService.ResolveResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Resolve refused: ${r.code}"))
                }
            }
        }
    }
}
