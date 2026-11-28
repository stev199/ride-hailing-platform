package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.AuthService
import io.ktor.server.routing.Route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * P8-5b self-hosted WS gateway for live-trip chat (spec §29 "self-hosted
 * WebSocket gateway"; no external push service). THE SAME ChatStore the REST
 * transcript serves is the source of truth - the socket STREAMS it:
 *
 * - GET /v1/ws/chat/{rideId}?token=&after= (WS upgrade). Auth is the `token`
 *   query param (WS clients cannot always set headers); it is an access JWT,
 *   validated exactly like the bearer guard via [AuthService.currentUser].
 * - Close codes (documented, machine-readable): 4401 unauthorized, 4404
 *   ride_not_found, 4403 not_your_ride.
 * - Server pushes every ChatMessage with seq > `after` (default 0) as one JSON
 *   frame per message (ChatMessage schema), oldest-first, then polls the store
 *   (1s) and pushes arrivals - reconnect with after=<lastSeq> replays exactly
 *   (persistence is the truth, the socket is only a transport).
 * - Client frames: {"type":"ping"} -> {"type":"pong"} (heartbeat); anything
 *   else -> {"type":"error","code":"unsupported_frame"} (chat SEND stays the
 *   REST POST in v1 - one write path, one validation rule set).
 *
 * Honest scope: chat streaming only - trip-status push (offer/accept/arrive)
 * lands with the dispatch-loop integration; the client keeps its REST polling
 * fallback, so a WS outage degrades, never bricks.
 */
private val wsJson = Json { encodeDefaults = true }

@Serializable
private data class WsEvent(val type: String, val code: String? = null)

fun Route.chatWsRoutes(service: AuthService, chat: ChatService) {
    webSocket("/v1/ws/chat/{rideId}") {
        val rideId = call.parameters["rideId"] ?: ""
        val token = call.request.queryParameters["token"]
        val user = token?.let { service.currentUser(it) }
        if (user == null) {
            close(CloseReason(4401, "unauthorized"))
            return@webSocket
        }
        if (chat.canRead(user, rideId) == null) {
            close(CloseReason(4404, "ride_not_found"))
            return@webSocket
        }
        if (chat.canRead(user, rideId) == false) {
            close(CloseReason(4403, "not_your_ride"))
            return@webSocket
        }
        var cursor = call.request.queryParameters["after"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0L

        // Outgoing: stream new messages (store poll). Incoming: heartbeat only.
        val pusher = launch {
            while (isActive) {
                val fresh = chat.transcript(rideId, cursor, 200)
                for (m in fresh) {
                    send(Frame.Text(wsJson.encodeToString(ChatMessageDto.serializer(), m.toChatDto())))
                    cursor = m.seq
                }
                delay(1000)
            }
        }
        try {
            for (frame in incoming) {
                val text = (frame as? Frame.Text)?.readText() ?: continue
                val type = try {
                    Json.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content
                } catch (_: Exception) {
                    null
                }
                when (type) {
                    "ping" -> send(Frame.Text(wsJson.encodeToString(WsEvent("pong"))))
                    else -> send(Frame.Text(wsJson.encodeToString(WsEvent("error", "unsupported_frame"))))
                }
            }
        } finally {
            pusher.cancel()
        }
    }
}
