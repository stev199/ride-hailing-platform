package com.ridehailing.core.data.notifications

import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.NotificationDto
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * P9-1 parsed server frame of GET /v1/ws/notifications (backend NotificationWs.kt).
 * Push frames are the full NotificationDto JSON (no "type" key); control frames
 * carry a "type".
 */
sealed class NotificationFrame {
    /** One UNREAD notification pushed live (server already evaluated quiet hours). */
    data class Push(val notification: NotificationDto) : NotificationFrame()
    /** Heartbeat answer to the client {"type":"ping"} frame. */
    object Pong : NotificationFrame()
    /** {"type":"error","code":"unsupported_frame"} or future control errors. */
    data class Error(val code: String?) : NotificationFrame()
}

/**
 * Frame decoder - a PURE function so the gateway contract is pinned on plain JVM
 * (the socket itself needs a live server; the backend NotificationWs contract +
 * the e2e cell cover the wire end to end).
 */
object NotificationFrameParser {
    fun parse(text: String): NotificationFrame? {
        val obj = runCatching { ApiJson.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return null
        return when (val type = obj["type"]?.jsonPrimitive?.contentOrNull) {
            "pong" -> NotificationFrame.Pong
            "error" -> NotificationFrame.Error(obj["code"]?.jsonPrimitive?.contentOrNull)
            // Push frame: no "type" key - decode the full NotificationDto.
            null -> runCatching {
                NotificationFrame.Push(ApiJson.decodeFromString(NotificationDto.serializer(), text))
            }.getOrNull()
            // Unknown control frame: forward-safe ignore (D46 spirit at the frame level).
            else -> null
        }
    }
}

/**
 * WS URL builder - pure and pinned: http(s) base upgrades to ws(s) and the auth token
 * rides the QUERY STRING (clients cannot always set WS headers - backend
 * NotificationWs.kt, the ChatSocket pattern).
 */
object NotificationSocketUrl {
    fun of(baseUrl: String, token: String): String {
        val base = baseUrl.trimEnd('/')
        val upgraded = when {
            base.startsWith("ws://") || base.startsWith("wss://") -> base
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            else -> "ws://" + base.removePrefix("http://")
        }
        return "$upgraded/v1/ws/notifications?token=$token"
    }
}

/**
 * P9-1 live notification gateway - the in-app banner transport.
 *
 * One cold [frames] flow = ONE connection: the server pushes every currently-UNREAD
 * notification at connect, then arrivals (1s poll server-side, quiet hours evaluated
 * THERE - rows are always stored, so a muted push is recovered by the inbox REST read;
 * B-04 honesty). Dedup on the CLIENT side by id (the reconnect replays unread rows -
 * same exactly-once semantics as the chat replay via persistence). The flow completes
 * on server close / network drop; the collector reconnects and the replay dedup keeps
 * the banner from resurfacing already-shown rows.
 */
@Singleton
class NotificationSocket @Inject constructor(
    private val auth: AuthRepository,
    @Named("apiBaseUrl") private val baseUrl: String,
) {
    /**
     * Dedicated client: the shared @ApiClient client has no WebSockets plugin (the
     * ChatSocket note verbatim - Ktor 2.x ships the client WS plugin in core).
     */
    private val http: HttpClient by lazy {
        HttpClient(CIO) { install(WebSockets) }
    }

    fun frames(): Flow<NotificationFrame> = kotlinx.coroutines.flow.channelFlow {
        val token = auth.accessToken()
        if (token == null) return@channelFlow // not signed in - empty flow, the banner stays quiet
        try {
            http.webSocket(urlString = NotificationSocketUrl.of(baseUrl, token)) {
                for (frame in incoming) {
                    if (frame is Frame.Text) {
                        NotificationFrameParser.parse(frame.readText())?.let { send(it) }
                    }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce // collector went away (app screen torn down) - propagate the cancellation
        } catch (_: Exception) {
            // Connection failed or dropped - the flow completes; the collector
            // reconnects (the unread replay is deduped by id, nothing resurfaces).
        }
    }
}
