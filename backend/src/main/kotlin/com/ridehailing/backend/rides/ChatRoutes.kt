package com.ridehailing.backend.rides

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.withUser
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * P8-5a chat routes (spec "in-app chat"):
 * - POST /v1/rides/{id}/chat - participant-only (rider or assigned driver), body
 *   {body: string} trimmed 1..500 code points; 404 ride_not_found (unknown),
 *   403 not_your_ride, 409 chat_not_allowed (terminal ride), 400 chat_empty /
 *   chat_too_long, 409 chat_seq_conflict (lost insert race - retry). 201 ->
 *   ChatMessageDto (seq is the sync cursor).
 * - GET /v1/rides/{id}/chat?after=&limit= - participant-only incremental pull,
 *   {messages oldest-first, limit, after}; the WS gateway (P8-5b) replays the
 *   same rows from the same store.
 *
 * Body decoding is the RatingRoutes manual-JsonObject pattern (round-36 lessons:
 * unknown keys ignored D46, shape-level failures 400 invalid_body, value rules in
 * the service with verbatim codes).
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class ChatMessageDto(
    val id: String,
    val rideId: String,
    val senderId: String,
    val senderRole: String,
    val seq: Long,
    val body: String,
    val createdAtEpochSec: Long,
)

/** Shared ChatMessageDto mapping (REST send/pull, WS frames, admin detail). */
fun ChatMessage.toChatDto() = ChatMessageDto(
    id = id, rideId = rideId, senderId = senderId, senderRole = senderRole,
    seq = seq, body = body, createdAtEpochSec = createdAtEpochSec,
)

/** Admin trip detail shares the same DTO mapping (P8-5a transcript in the timeline). */
fun ChatMessage.toAdminChatDto() = ChatMessageDto(
    id = id, rideId = rideId, senderId = senderId, senderRole = senderRole,
    seq = seq, body = body, createdAtEpochSec = createdAtEpochSec,
)

@Serializable
data class ChatTranscriptDto(
    val messages: List<ChatMessageDto>,
    val limit: Int,
    val after: Long,
)

private sealed class ChatBody {
    data class Ok(val body: String) : ChatBody()
    data class Bad(val message: String) : ChatBody()
}

private suspend fun ApplicationCall.decodeChatBody(): ChatBody {
    val raw = receiveText()
    if (raw.isBlank()) return ChatBody.Bad("chat body must be a JSON object with a string body")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return ChatBody.Bad("chat body must be a JSON object with a string body")
    }
    if (obj !is JsonObject) return ChatBody.Bad("chat body must be a JSON object with a string body")
    val body = (obj["body"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return ChatBody.Bad("body is required and must be a string")
    return ChatBody.Ok(body)
}

fun Route.chatRoutes(service: AuthService, chat: ChatService) {
    post("/v1/rides/{id}/chat") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            val decoded = call.decodeChatBody()
            if (decoded is ChatBody.Bad) {
                call.respond(HttpStatusCode.BadRequest, err("invalid_body", decoded.message))
                return@withUser
            }
            when (val r = chat.send(user, id, (decoded as ChatBody.Ok).body)) {
                is ChatService.SendResult.Sent ->
                    call.respond(HttpStatusCode.Created, r.message.toChatDto())
                is ChatService.SendResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Chat refused: ${r.code}"))
            }
        }
    }
    get("/v1/rides/{id}/chat") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            val afterRaw = call.request.queryParameters["after"]
            val after = afterRaw?.toLongOrNull() ?: if (afterRaw != null) {
                call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "after must be a non-negative integer"))
                return@withUser
            } else {
                0L
            }
            val limitRaw = call.request.queryParameters["limit"]
            val limit = limitRaw?.toIntOrNull() ?: if (limitRaw != null) {
                call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..${ChatService.MAX_TRANSCRIPT_LIMIT}"))
                return@withUser
            } else {
                200
            }
            if (limit < 1 || limit > ChatService.MAX_TRANSCRIPT_LIMIT || after < 0) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    err("invalid_pagination", "limit must be 1..${ChatService.MAX_TRANSCRIPT_LIMIT}, after must be >= 0"),
                )
                return@withUser
            }
            // Participant guard for the READ side too (the ride existence + role check
            // mirror send(): unknown 404, non-participant 403 - no transcript leak).
            when (chat.canRead(user, id)) {
                null ->
                    call.respond(HttpStatusCode.NotFound, err("ride_not_found", "No such ride"))
                false ->
                    call.respond(HttpStatusCode.Forbidden, err("not_your_ride", "Chat refused: not_your_ride"))
                else -> call.respond(
                    HttpStatusCode.OK,
                    ChatTranscriptDto(
                        messages = chat.transcript(id, after, limit).map { it.toChatDto() },
                        limit = limit,
                        after = after,
                    ),
                )
            }
        }
    }
}
