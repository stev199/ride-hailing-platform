package com.ridehailing.core.data.rides

import com.ridehailing.core.data.db.AppDatabase
import com.ridehailing.core.data.network.ApiClient
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.ChatMessageDto
import com.ridehailing.core.data.network.ChatSendRequestDto
import com.ridehailing.core.data.network.ChatTranscriptDto
import com.ridehailing.core.data.network.ShareMintedDto
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import javax.inject.Inject
import javax.inject.Singleton

/**
 * P8-5 live-trip comms repository - chat send/history (REST), trip-share mint.
 *
 * Transport honesty (spec: v1 = polling + WS replay, send stays REST): the WS gateway
 * ([ChatSocket]) is the LIVE read path; the send path is [send] over REST so the
 * server owns seq assignment + persistence and returns the canonical message.
 * Every call is a Result - failures carry the VERBATIM server error
 * (chat_not_allowed / chat_empty / chat_too_long / chat_seq_conflict /
 * not_your_ride / ride_not_found, B-04 policy).
 */
@Singleton
class ChatRepository @Inject constructor(
    @ApiClient private val http: HttpClient,
    private val auth: AuthRepository,
    private val db: AppDatabase,
) {
    private suspend fun bearer(): String = auth.accessToken() ?: throw ApiRequestException(
        com.ridehailing.core.data.network.ApiError("auth_required", "Sign in first", null),
    )

    /**
     * Rider flow passes the LOCAL ride id (serverId resolved exactly like
     * RideRepository.rateRide); the driver flow has no local row and passes the
     * SERVER ride id straight from the dispatch poll.
     */
    private suspend fun serverId(rideId: String): String =
        db.rideDao().byId(rideId)?.serverId ?: rideId

    /** P8-5: public for the WS path - the server id the gateway URL needs. */
    suspend fun resolveServerId(rideId: String): String = serverId(rideId)

    private suspend fun respondOrThrow(response: HttpResponse): HttpResponse =
        if (response.status.isSuccess()) response else throw ApiRequestException(
            com.ridehailing.core.data.network.apiErrorFrom(response),
        )

    /** SEND a chat message. 201 = the canonical persisted message (server-assigned seq). */
    suspend fun send(rideId: String, body: String): Result<ChatMessageDto> = runCatching {
        val response = http.post("/v1/rides/${serverId(rideId)}/chat") {
            header("Authorization", "Bearer ${bearer()}")
            contentType(ContentType.Application.Json)
            setBody(ChatSendRequestDto(body = body))
        }
        respondOrThrow(response).body<ChatMessageDto>()
    }

    /**
     * HISTORY pull (oldest-first, seq > [after]). Readable in terminal states too -
     * only SEND is gated by the ride state machine (409 chat_not_allowed).
     */
    suspend fun transcript(rideId: String, after: Long = 0, limit: Int = 200): Result<ChatTranscriptDto> =
        runCatching {
            val response = http.get("/v1/rides/${serverId(rideId)}/chat?after=$after&limit=$limit") {
                header("Authorization", "Bearer ${bearer()}")
            }
            respondOrThrow(response).body<ChatTranscriptDto>()
        }

    /**
     * SHARE mint (participant-only; idempotent - the same token is returned on
     * repeat calls). The public snapshot endpoint itself (GET /v1/share/{token}, no
     * auth) is for share RECIPIENTS, not this app - the UI builds the link locally.
     */
    suspend fun mintShare(rideId: String): Result<ShareMintedDto> = runCatching {
        val response = http.post("/v1/rides/${serverId(rideId)}/share") {
            header("Authorization", "Bearer ${bearer()}")
            contentType(ContentType.Application.Json)
        }
        respondOrThrow(response).body<ShareMintedDto>()
    }
}
