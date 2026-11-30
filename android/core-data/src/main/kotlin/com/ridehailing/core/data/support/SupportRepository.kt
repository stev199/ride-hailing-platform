package com.ridehailing.core.data.support

import com.ridehailing.core.data.network.ApiClient
import com.ridehailing.core.data.network.ApiError
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.SupportReplyRequestDto
import com.ridehailing.core.data.network.SupportTicketCreateRequestDto
import com.ridehailing.core.data.network.SupportTicketDetailDto
import com.ridehailing.core.data.network.SupportTicketListDto
import com.ridehailing.core.data.network.apiErrorFrom
import com.ridehailing.core.data.safety.SafetyRepository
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
 * P8-7 support repository - the rider/driver self-service ticket surface
 * (/v1/support/tickets*). Every call is a Result - failures carry the VERBATIM
 * server error (invalid_category / invalid_subject / subject_too_long /
 * message_required / message_too_long / ride_not_found / ticket_not_found /
 * not_your_ticket / ticket_resolved, B-04 policy). Not signed in fails typed
 * BEFORE any network (auth_required), exactly like SafetyRepository.
 *
 * Honest UX notes for the UI layer: the SLA fields on [SupportTicketDto] are
 * COMPUTED server-side (due = createdAt + 24h; breached only while OPEN past due) -
 * render them as read-only badges, never as a stored local state. A participant
 * reply on an ANSWERED ticket RE-OPENS it (the refreshed detail arrives with status
 * OPEN); a reply on a RESOLVED ticket is 409 ticket_resolved (terminal, surfaced
 * verbatim). Contact with the operations side is TEXT-ONLY by design (D76: no
 * call masking/VoIP in the self-hosted v1 stack; B-04 honesty).
 */
@Singleton
class SupportRepository @Inject constructor(
    @ApiClient private val http: HttpClient,
    private val auth: AuthRepository,
) {
    private suspend fun bearer(): String = auth.accessToken() ?: throw ApiRequestException(
        ApiError("auth_required", "Sign in first", null),
    )

    private suspend fun respondOrThrow(response: HttpResponse): HttpResponse =
        if (response.status.isSuccess()) response else throw ApiRequestException(
            apiErrorFrom(response),
        )

    /** LIST the caller's own tickets, newest first (D49 pagination; server default 25). */
    suspend fun myTickets(limit: Int = PAGE_SIZE, offset: Int = 0): Result<SupportTicketListDto> =
        runCatching {
            val response = http.get("/v1/support/tickets?limit=$limit&offset=$offset") {
                header("Authorization", "Bearer ${bearer()}")
            }
            respondOrThrow(response).body<SupportTicketListDto>()
        }

    /**
     * OPEN a ticket: the first thread message [body] is REQUIRED (a ticket without
     * a message is an empty conversation - refused server-side). [rideId] is an
     * OPTIONAL link; when set and unknown the server answers 404 ride_not_found.
     * 201 = ticket OPEN + the first message in [SupportTicketDetailDto.messages].
     */
    suspend fun create(
        category: String,
        subject: String,
        body: String,
        rideId: String? = null,
    ): Result<SupportTicketDetailDto> = runCatching {
        val response = http.post("/v1/support/tickets") {
            header("Authorization", "Bearer ${bearer()}")
            contentType(ContentType.Application.Json)
            setBody(
                SupportTicketCreateRequestDto(
                    category = category.trim(),
                    subject = subject.trim(),
                    body = body.trim(),
                    rideId = rideId?.trim()?.takeIf { it.isNotEmpty() },
                ),
            )
        }
        respondOrThrow(response).body<SupportTicketDetailDto>()
    }

    /** ONE ticket + full thread, oldest first (404 ticket_not_found covers unknown ids). */
    suspend fun ticket(id: String): Result<SupportTicketDetailDto> = runCatching {
        val response = http.get("/v1/support/tickets/$id") {
            header("Authorization", "Bearer ${bearer()}")
        }
        respondOrThrow(response).body<SupportTicketDetailDto>()
    }

    /**
     * REPLY to a ticket (creator-only surface; admins use the admin inbox). On an
     * ANSWERED ticket the reply RE-OPENS it (the response carries status OPEN); on
     * a RESOLVED ticket 409 ticket_resolved verbatim.
     */
    suspend fun reply(ticketId: String, body: String): Result<SupportTicketDetailDto> =
        runCatching {
            val response = http.post("/v1/support/tickets/$ticketId/messages") {
                header("Authorization", "Bearer ${bearer()}")
                contentType(ContentType.Application.Json)
                setBody(SupportReplyRequestDto(body = body.trim()))
            }
            respondOrThrow(response).body<SupportTicketDetailDto>()
        }

    companion object {
        /** D49 pagination default - the UI page size matches the server default. */
        const val PAGE_SIZE = 25
        const val SUBJECT_MAX_CODE_POINTS = 200
        const val MESSAGE_MAX_CODE_POINTS = 500
        val CATEGORIES = listOf("ISSUE", "LOST_ITEM", "BILLING", "SAFETY", "OTHER")

        /** Code points of [raw] via the shared surrogate-aware counter (round-37 rule). */
        fun countCodePoints(raw: String): Int = SafetyRepository.countCodePoints(raw)

        /** Client mirror of SupportService.create subject validation (1..200 cp trimmed). */
        fun isValidSubject(subject: String): Boolean {
            val trimmed = subject.trim()
            return trimmed.isNotEmpty() && countCodePoints(trimmed) <= SUBJECT_MAX_CODE_POINTS
        }

        /** Client mirror of the message validation (1..500 cp trimmed). */
        fun isValidMessage(body: String): Boolean {
            val trimmed = body.trim()
            return trimmed.isNotEmpty() && countCodePoints(trimmed) <= MESSAGE_MAX_CODE_POINTS
        }
    }
}
