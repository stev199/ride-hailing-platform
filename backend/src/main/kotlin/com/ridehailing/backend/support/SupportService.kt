package com.ridehailing.backend.support

import com.ridehailing.backend.auth.User
import com.ridehailing.backend.rides.RideStore

/**
 * P8-7 support service (spec: rider/driver support tickets w/ chat thread; admin
 * support inbox w/ SLA timers). State machine + validation live HERE; routes only
 * translate outcomes (B-04 verbatim errors).
 *
 * Lifecycle: OPEN -> ANSWERED (first ADMIN reply; the 24h first-response SLA clock
 * stops there) -> RESOLVED (admin close, REQUIRED resolution). A participant reply
 * on an ANSWERED ticket re-opens it (standard inbox semantics); RESOLVED is terminal
 * (409 ticket_resolved). Ticket creation carries the FIRST thread message (a ticket
 * without a message is an empty conversation - refused).
 *
 * SLA honesty: the timer is COMPUTED from created_at/first_response_at, never stored
 * (a stored breached flag goes stale the moment the SLA constant changes). The inbox
 * UI derives breached = OPEN && past due, exposed as firstResponseDueAtEpochSec +
 * firstResponseBreached on every ticket DTO.
 *
 * Access model: the CREATOR sees/posts on their own tickets (403 not_your_ticket
 * otherwise); ADMIN_* roles see everything through /v1/admin/support-tickets under
 * RBAC SUPPORT_READ/WRITE (Rbac.kt). rideId is an optional link (404 ride_not_found
 * when set and unknown - consistent with the P8-6 SOS ride reference).
 */
class SupportService(
    private val tickets: SupportStore,
    private val rides: RideStore,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
    private val eventRecorder: EventRecorder? = null,
    private val idGen: () -> String = { com.ridehailing.backend.auth.Ids.newId() },
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    companion object {
        const val SUBJECT_MAX_CODE_POINTS = 200
        const val MESSAGE_MAX_CODE_POINTS = 500
        const val RESOLUTION_MAX_CODE_POINTS = 500
        /** First-response SLA window (hours) - the computed inbox timer. */
        const val FIRST_RESPONSE_SLA_HOURS = 24L
        /** D49 pagination default (frontend PAGE_SIZE matches). */
        const val DEFAULT_LIMIT = 25
        const val MAX_LIMIT = 500
        val STATUSES = listOf(
            SupportTicket.STATUS_OPEN,
            SupportTicket.STATUS_ANSWERED,
            SupportTicket.STATUS_RESOLVED,
        )
    }

    // ------------------------- creation + participant thread -------------------------

    sealed class CreateResult {
        data class Created(val ticket: SupportTicket, val message: SupportMessage) : CreateResult()
        data class Error(val status: Int, val code: String) : CreateResult()
    }

    fun create(
        user: User,
        categoryRaw: String?,
        subjectRaw: String?,
        bodyRaw: String?,
        rideIdRaw: String?,
    ): CreateResult {
        val category = categoryRaw?.trim().orEmpty()
        if (category !in SupportTicket.CATEGORIES) return CreateResult.Error(400, "invalid_category")
        val subject = subjectRaw?.trim().orEmpty()
        if (subject.isEmpty()) return CreateResult.Error(400, "invalid_subject")
        if (subject.lengthInCodePoints() > SUBJECT_MAX_CODE_POINTS) {
            return CreateResult.Error(400, "subject_too_long")
        }
        val body = bodyRaw?.trim().orEmpty()
        if (body.isEmpty()) return CreateResult.Error(400, "message_required")
        if (body.lengthInCodePoints() > MESSAGE_MAX_CODE_POINTS) {
            return CreateResult.Error(400, "message_too_long")
        }
        val rideId = rideIdRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (rideId != null && rides.byId(rideId) == null) {
            return CreateResult.Error(404, "ride_not_found")
        }
        val now = clock().epochSecond
        val ticket = tickets.insertTicket(
            SupportTicket(
                id = idGen(),
                rideId = rideId,
                creatorId = user.id,
                creatorRole = user.role.name,
                category = category,
                subject = subject,
                status = SupportTicket.STATUS_OPEN,
                resolution = null,
                resolvedBy = null,
                resolvedAtEpochSec = null,
                firstResponseAtEpochSec = null,
                createdAtEpochSec = now,
                updatedAtEpochSec = now,
            ),
        )
        val message = tickets.insertMessage(
            SupportMessage(
                id = idGen(),
                ticketId = ticket.id,
                senderId = user.id,
                senderRole = user.role.name,
                body = body,
                createdAtEpochSec = now,
            ),
        )
        eventRecorder?.append(
            "support.ticket_created",
            mapOf(
                "ticketId" to ticket.id,
                "creatorId" to user.id,
                "role" to user.role.name,
                "category" to category,
            ),
        )
        return CreateResult.Created(ticket, message)
    }

    /** The creator's own tickets, newest first. */
    fun mine(user: User, limit: Int, offset: Int): List<SupportTicket> =
        tickets.ticketsOf(user.id, limit, offset)

    private fun canAccess(user: User, ticket: SupportTicket): Boolean =
        ticket.creatorId == user.id || user.role.isAdmin

    sealed class AccessResult {
        data class Found(val ticket: SupportTicket, val messages: List<SupportMessage>) : AccessResult()
        data class Error(val status: Int, val code: String) : AccessResult()
    }

    /** Creator/admin detail with the full thread (oldest first). */
    fun detail(user: User, ticketId: String): AccessResult {
        val ticket = tickets.ticketById(ticketId) ?: return AccessResult.Error(404, "ticket_not_found")
        if (!canAccess(user, ticket)) return AccessResult.Error(403, "not_your_ticket")
        return AccessResult.Found(ticket, tickets.messages(ticketId))
    }

    sealed class PostResult {
        data class Posted(val ticket: SupportTicket, val message: SupportMessage) : PostResult()
        data class Error(val status: Int, val code: String) : PostResult()
    }

    /**
     * Post a thread message. Admin reply on OPEN flips OPEN->ANSWERED (first-response
     * anchor, single-winner store guard); participant reply on ANSWERED re-opens
     * ANSWERED->OPEN. RESOLVED is terminal (409 ticket_resolved).
     */
    fun postMessage(user: User, ticketId: String, bodyRaw: String?): PostResult {
        val ticket = tickets.ticketById(ticketId) ?: return PostResult.Error(404, "ticket_not_found")
        if (!canAccess(user, ticket)) return PostResult.Error(403, "not_your_ticket")
        if (ticket.status == SupportTicket.STATUS_RESOLVED) return PostResult.Error(409, "ticket_resolved")
        val body = bodyRaw?.trim().orEmpty()
        if (body.isEmpty()) return PostResult.Error(400, "message_required")
        if (body.lengthInCodePoints() > MESSAGE_MAX_CODE_POINTS) {
            return PostResult.Error(400, "message_too_long")
        }
        val now = clock().epochSecond
        val message = tickets.insertMessage(
            SupportMessage(
                id = idGen(),
                ticketId = ticket.id,
                senderId = user.id,
                senderRole = user.role.name,
                body = body,
                createdAtEpochSec = now,
            ),
        )
        val updated = when {
            user.role.isAdmin && ticket.status == SupportTicket.STATUS_OPEN ->
                tickets.transition(
                    id = ticket.id,
                    from = setOf(SupportTicket.STATUS_OPEN),
                    to = SupportTicket.STATUS_ANSWERED,
                    firstResponseAtEpochSec = now,
                    bumpUpdatedAtEpochSec = now,
                )
            !user.role.isAdmin && ticket.status == SupportTicket.STATUS_ANSWERED ->
                tickets.transition(
                    id = ticket.id,
                    from = setOf(SupportTicket.STATUS_ANSWERED),
                    to = SupportTicket.STATUS_OPEN,
                    bumpUpdatedAtEpochSec = now,
                )
            else -> tickets.transition(
                id = ticket.id,
                from = setOf(ticket.status),
                to = ticket.status,
                bumpUpdatedAtEpochSec = now,
            )
        } ?: ticket // racing transition lost -> the winner's state stands, message is in
        eventRecorder?.append(
            "support.ticket_message",
            mapOf(
                "ticketId" to ticket.id,
                "senderId" to user.id,
                "role" to user.role.name,
            ),
        )
        return PostResult.Posted(updated, message)
    }

    // ------------------------- admin inbox -------------------------

    sealed class ResolveResult {
        data class Resolved(val ticket: SupportTicket) : ResolveResult()
        data class Error(val status: Int, val code: String) : ResolveResult()
    }

    /** (OPEN|ANSWERED) -> RESOLVED with a REQUIRED resolution; single-winner guard. */
    fun resolve(admin: User, ticketId: String, resolutionRaw: String?): ResolveResult {
        require(admin.role.isAdmin) { "admin only" }
        val resolution = resolutionRaw?.trim().orEmpty()
        if (resolution.isEmpty()) return ResolveResult.Error(400, "resolution_required")
        if (resolution.lengthInCodePoints() > RESOLUTION_MAX_CODE_POINTS) {
            return ResolveResult.Error(400, "resolution_too_long")
        }
        val now = clock().epochSecond
        return when (
            val updated = tickets.transition(
                id = ticketId,
                from = setOf(SupportTicket.STATUS_OPEN, SupportTicket.STATUS_ANSWERED),
                to = SupportTicket.STATUS_RESOLVED,
                resolution = resolution,
                resolvedBy = admin.id,
                resolvedAtEpochSec = now,
                bumpUpdatedAtEpochSec = now,
            )
        ) {
            null -> {
                val existing = tickets.ticketById(ticketId)
                if (existing == null) ResolveResult.Error(404, "ticket_not_found")
                else ResolveResult.Error(409, "ticket_resolved")
            }
            else -> {
                eventRecorder?.append(
                    "support.ticket_resolved",
                    mapOf("ticketId" to ticketId, "by" to admin.id),
                )
                ResolveResult.Resolved(updated)
            }
        }
    }

    /** Admin queue (SUPPORT_READ), newest first, optional status filter. */
    fun list(status: String?, limit: Int, offset: Int): List<SupportTicket> =
        tickets.listTickets(status, limit, offset)

    fun byId(id: String): SupportTicket? = tickets.ticketById(id)

    /** Thread read (oldest first) - the detail-DTO composer needs it. */
    fun messages(ticketId: String): List<SupportMessage> = tickets.messages(ticketId)

    /** Computed SLA: due = created + 24h; breached while unanswered past due. */
    fun firstResponseDueAtEpochSec(ticket: SupportTicket): Long =
        ticket.createdAtEpochSec + FIRST_RESPONSE_SLA_HOURS * 3600

    fun slaBreached(ticket: SupportTicket, nowEpochSec: Long = clock().epochSecond): Boolean =
        ticket.firstResponseAtEpochSec == null &&
            ticket.status != SupportTicket.STATUS_RESOLVED &&
            nowEpochSec > firstResponseDueAtEpochSec(ticket)
}

/** Code-point length shared with the auth round-37 rule (surrogate pairs count once). */
private fun String.lengthInCodePoints(): Int = codePointCount(0, length)
