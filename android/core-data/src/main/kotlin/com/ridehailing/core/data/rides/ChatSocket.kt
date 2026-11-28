package com.ridehailing.core.data.rides

import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.ChatMessageDto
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
 * Parsed server frame of GET /v1/ws/chat/{rideId} (backend ChatWs.kt). Message frames
 * are the full ChatMessageDto JSON (no "type" key); control frames carry a "type".
 */
sealed class ChatFrame {
    /** A persisted chat message (oldest-first; exactly-once per seq via after= replay). */
    data class Message(val message: ChatMessageDto) : ChatFrame()
    /** Heartbeat answer to the client {"type":"ping"} frame. */
    object Pong : ChatFrame()
    /** {"type":"error","code":"unsupported_frame"} or future control errors. */
    data class Error(val code: String?) : ChatFrame()
}

/**
 * Frame decoder - a PURE function so the gateway contract is pinned on plain JVM
 * (the socket itself needs a live server; the backend ChatWsTest + the instrumented
 * cell cover the wire end to end).
 */
object ChatFrameParser {
    fun parse(text: String): ChatFrame? {
        val obj = runCatching { ApiJson.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return null
        return when (val type = obj["type"]?.jsonPrimitive?.contentOrNull) {
            "pong" -> ChatFrame.Pong
            "error" -> ChatFrame.Error(obj["code"]?.jsonPrimitive?.contentOrNull)
            // Message frame: no "type" key - decode the full ChatMessageDto.
            null -> runCatching {
                ChatFrame.Message(ApiJson.decodeFromString(ChatMessageDto.serializer(), text))
            }.getOrNull()
            // Unknown control frame: forward-safe ignore (D46 spirit at the frame level).
            else -> null
        }
    }
}

/**
 * WS URL builder - pure and pinned: http(s) base upgrades to ws(s) and the auth token
 * rides the QUERY STRING (clients cannot always set WS headers - backend ChatWs.kt).
 */
object ChatSocketUrl {
    fun of(baseUrl: String, rideId: String, token: String, after: Long): String {
        val base = baseUrl.trimEnd('/')
        val upgraded = when {
            base.startsWith("ws://") || base.startsWith("wss://") -> base
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            else -> "ws://" + base.removePrefix("http://")
        }
        return "$upgraded/v1/ws/chat/$rideId?token=$token&after=$after"
    }
}

/**
 * P8-5 WS gateway client - the LIVE read path of rider<->driver chat.
 *
 * One cold [frames] flow = ONE connection: the server pushes every persisted message
 * with seq > [after] (oldest-first), then live. When the flow completes (server close
 * / network drop) the UI reconnects with after=lastSeenSeq - persistence is truth and
 * replay is exact (backend ChatWs.kt), so no message is lost or duplicated in the UI.
 * Client->server send stays REST ([ChatRepository.send]); the socket is read-only.
 */
@Singleton
class ChatSocket @Inject constructor(
    private val auth: AuthRepository,
    @Named("apiBaseUrl") private val baseUrl: String,
) {
    /**
     * Dedicated client: the shared @ApiClient client has no WebSockets plugin. Ktor
     * 2.x ships the client WS plugin inside ktor-client-core (package is singular
     * `websocket`; io.ktor:ktor-client-websockets is an EMPTY Ktor-1.x leftover).
     */
    private val http: HttpClient by lazy {
        HttpClient(CIO) { install(WebSockets) }
    }

    fun frames(rideId: String, after: Long): Flow<ChatFrame> = kotlinx.coroutines.flow.channelFlow {
        val token = auth.accessToken()
        if (token == null) return@channelFlow // not signed in - empty flow, UI shows its offline note
        try {
            http.webSocket(urlString = ChatSocketUrl.of(baseUrl, rideId, token, after)) {
                for (frame in incoming) {
                    if (frame is Frame.Text) {
                        ChatFrameParser.parse(frame.readText())?.let { send(it) }
                    }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce // collector went away (screen closed) - propagate the cancellation
        } catch (_: Exception) {
            // Connection failed or dropped - the flow completes; the collector
            // reconnects with after=lastSeq (replay is exact, nothing is lost).
        }
    }
}
