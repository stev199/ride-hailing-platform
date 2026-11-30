package com.ridehailing.backend.notifications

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
 * P9-1 self-hosted notification WS (the P8-5b ChatWs pattern: persistence is the
 * truth, the socket is only a transport).
 *
 * - GET /v1/ws/notifications?token= (WS upgrade; the access JWT rides the query
 *   param - WS clients cannot always set headers).
 * - Close codes: 4401 unauthorized.
 * - Server pushes UNREAD notifications (created order) as one NotificationDto
 *   JSON frame each, then polls the store (1s) and pushes arrivals. Quiet hours
 *   (the user's preference center) mute the LIVE push only - rows are always
 *   stored, the REST inbox shows everything, and a muted push is delivered on
 *   the next inbox read (honest, no silent loss).
 * - Client frames: {"type":"ping"} -> {"type":"pong"}; anything else -> error
 *   unsupported_frame (there is no client-writable surface here).
 */
private val wsJson = Json { encodeDefaults = true }

@Serializable
private data class WsEvent(val type: String, val code: String? = null)

fun Route.notificationWsRoutes(service: AuthService, notifications: NotificationService, clock: java.time.Clock) {
    webSocket("/v1/ws/notifications") {
        val token = call.request.queryParameters["token"]
        val user = token?.let { service.currentUser(it) }
        if (user == null) {
            close(CloseReason(4401, "unauthorized"))
            return@webSocket
        }
        val pushed = java.util.Collections.synchronizedSet(HashSet<String>())
        val pusher = launch {
            while (isActive) {
                val fresh = notifications.list(user, onlyUnread = true, limit = 200, offset = 0)
                // HONEST v1: quiet hours evaluate on the SERVER-local hour-of-day (no
                // user-timezone contract exists yet); rows are stored regardless.
                val muted = notifications.suppressesLivePush(user, java.time.LocalDateTime.now(clock).hour)
                if (!muted) {
                    for (n in fresh.notifications) {
                        if (pushed.add(n.id)) {
                            send(
                                Frame.Text(
                                    wsJson.encodeToString(
                                        NotificationDto.serializer(),
                                        n.toDto(),
                                    ),
                                ),
                            )
                        }
                    }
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
