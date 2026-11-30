package com.ridehailing.core.data.network

import kotlinx.serialization.Serializable

/**
 * P8-7 support wire DTOs - byte-mirrors of the backend contract (SupportRoutes.kt).
 * Unknown keys are ignored (D46) so the backend can add fields ahead of the app
 * release without breaking older clients.
 */

/** Body of POST /v1/support/tickets (server: category enum, subject 1..200 cp, body 1..500 cp). */
@Serializable
data class SupportTicketCreateRequestDto(
    val category: String,
    val subject: String,
    val body: String,
    /** Optional ride link; NULL is OMITTED on the wire (D46 explicitNulls=false). */
    val rideId: String? = null,
)

/** Body of POST /v1/support/tickets/{id}/messages (server: 1..500 cp). */
@Serializable
data class SupportReplyRequestDto(val body: String)

/**
 * One support ticket (openapi SupportTicket). The SLA timer is COMPUTED server-side:
 * [firstResponseDueAtEpochSec] = createdAt + 24h, [firstResponseBreached] is true only
 * while the ticket is unanswered (OPEN) past due - values arrive fresh on every read.
 */
@Serializable
data class SupportTicketDto(
    val id: String,
    val rideId: String? = null,
    val creatorId: String,
    val creatorRole: String,
    /** ISSUE | LOST_ITEM | BILLING | SAFETY | OTHER. */
    val category: String,
    val subject: String,
    /** OPEN | ANSWERED | RESOLVED. */
    val status: String,
    val resolution: String? = null,
    val firstResponseAtEpochSec: Long? = null,
    val firstResponseDueAtEpochSec: Long,
    val firstResponseBreached: Boolean,
    val resolvedAtEpochSec: Long? = null,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
)

/** One thread entry (openapi SupportMessage); the detail payload is oldest-first. */
@Serializable
data class SupportMessageDto(
    val id: String,
    val ticketId: String,
    val senderId: String,
    val senderRole: String,
    val body: String,
    val createdAtEpochSec: Long,
)

/** 201 create / 200 detail / 200 reply / 200 resolve response (openapi SupportTicketDetail). */
@Serializable
data class SupportTicketDetailDto(
    val ticket: SupportTicketDto,
    val messages: List<SupportMessageDto>,
)

/** 200 response of GET /v1/support/tickets (D49 offset pagination, server default 25). */
@Serializable
data class SupportTicketListDto(
    val tickets: List<SupportTicketDto>,
    val limit: Int,
    val offset: Int,
)
