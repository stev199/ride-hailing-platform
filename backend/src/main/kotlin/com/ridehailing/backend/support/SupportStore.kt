package com.ridehailing.backend.support

/**
 * P8-7 support model + store ports (spec: rider/driver support tickets w/ chat
 * thread; admin support inbox w/ SLA timers). Same port pattern as the P8-6
 * SafetyStore: in-memory default, PG-backed on CI via
 * [com.ridehailing.backend.db.PgSupportStore].
 *
 * State machine: OPEN -> ANSWERED (the first ADMIN message; the SLA first-response
 * clock stops there) -> RESOLVED (admin close with a required resolution). A
 * participant reply on an ANSWERED ticket flips it back to OPEN (standard inbox
 * re-open semantics) - only RESOLVED is terminal (409 ticket_resolved).
 *
 * SLA honesty (documented in openapi + service): the 24h first-response timer is
 * COMPUTED from created_at/first_response_at, never stored - a stored "breached"
 * flag would go stale the moment the SLA constant changes.
 */
data class SupportTicket(
    val id: String,
    val rideId: String?,
    val creatorId: String,
    val creatorRole: String,
    /** ISSUE | LOST_ITEM | BILLING | SAFETY | OTHER. */
    val category: String,
    /** 1..200 code points (service-enforced, trimmed). */
    val subject: String,
    val status: String,
    val resolution: String?,
    val resolvedBy: String?,
    val resolvedAtEpochSec: Long?,
    /** First ADMIN message time - the SLA anchor; null while unanswered. */
    val firstResponseAtEpochSec: Long?,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
) {
    companion object {
        const val STATUS_OPEN = "OPEN"
        const val STATUS_ANSWERED = "ANSWERED"
        const val STATUS_RESOLVED = "RESOLVED"
        const val CATEGORY_ISSUE = "ISSUE"
        const val CATEGORY_LOST_ITEM = "LOST_ITEM"
        const val CATEGORY_BILLING = "BILLING"
        const val CATEGORY_SAFETY = "SAFETY"
        const val CATEGORY_OTHER = "OTHER"
        // P9-2: the ban-appeal path rides the P8-7 ticket surface.
        const val CATEGORY_BAN_APPEAL = "BAN_APPEAL"
        val CATEGORIES = listOf(CATEGORY_ISSUE, CATEGORY_LOST_ITEM, CATEGORY_BILLING, CATEGORY_SAFETY, CATEGORY_OTHER, CATEGORY_BAN_APPEAL)
    }
}

data class SupportMessage(
    val id: String,
    val ticketId: String,
    val senderId: String,
    /** RIDER | DRIVER | ADMIN_* (rendered as a role badge in the inbox UI). */
    val senderRole: String,
    /** 1..500 code points (service-enforced, trimmed). */
    val body: String,
    val createdAtEpochSec: Long,
)

interface SupportStore {
    fun insertTicket(ticket: SupportTicket): SupportTicket

    fun ticketById(id: String): SupportTicket?

    /** Admin inbox, newest first, optional status filter (null = all). */
    fun listTickets(status: String?, limit: Int, offset: Int): List<SupportTicket>

    /** The creator's own tickets, newest first. */
    fun ticketsOf(creatorId: String, limit: Int, offset: Int): List<SupportTicket>

    /**
     * Guarded single-winner status transition carrying the EXPECTED predecessor
     * statuses in [from] - the PG UPDATE filters on them in the WHERE, the in-memory
     * store mirrors the guard under its lock. Returns the updated row or null when
     * unknown / predecessor mismatch (racing admins yield exactly one winner).
     */
    fun transition(
        id: String,
        from: Set<String>,
        to: String,
        firstResponseAtEpochSec: Long? = null,
        resolution: String? = null,
        resolvedBy: String? = null,
        resolvedAtEpochSec: Long? = null,
        bumpUpdatedAtEpochSec: Long? = null,
    ): SupportTicket?

    fun insertMessage(message: SupportMessage): SupportMessage

    /** Thread, oldest first (stable chat rendering order). */
    fun messages(ticketId: String): List<SupportMessage>
}

/** Thread-safe in-memory implementation (contract tier + local dev default). */
class InMemorySupportStore : SupportStore {
    private val lock = Any()
    private val tickets = LinkedHashMap<String, SupportTicket>()
    private val messages = LinkedHashMap<String, MutableList<SupportMessage>>()

    override fun insertTicket(ticket: SupportTicket): SupportTicket = synchronized(lock) {
        tickets[ticket.id] = ticket
        ticket
    }

    override fun ticketById(id: String): SupportTicket? = synchronized(lock) { tickets[id] }

    override fun listTickets(status: String?, limit: Int, offset: Int): List<SupportTicket> =
        synchronized(lock) {
            tickets.values
                .filter { status == null || it.status == status }
                .sortedWith(compareByDescending<SupportTicket> { it.createdAtEpochSec }.thenByDescending { it.id })
                .drop(offset)
                .take(limit)
        }

    override fun ticketsOf(creatorId: String, limit: Int, offset: Int): List<SupportTicket> =
        synchronized(lock) {
            tickets.values
                .filter { it.creatorId == creatorId }
                .sortedWith(compareByDescending<SupportTicket> { it.createdAtEpochSec }.thenByDescending { it.id })
                .drop(offset)
                .take(limit)
        }

    override fun transition(
        id: String,
        from: Set<String>,
        to: String,
        firstResponseAtEpochSec: Long?,
        resolution: String?,
        resolvedBy: String?,
        resolvedAtEpochSec: Long?,
        bumpUpdatedAtEpochSec: Long?,
    ): SupportTicket? = synchronized(lock) {
        val current = tickets[id] ?: return@synchronized null
        if (current.status !in from) return@synchronized null
        val updated = current.copy(
            status = to,
            firstResponseAtEpochSec = firstResponseAtEpochSec ?: current.firstResponseAtEpochSec,
            resolution = resolution ?: current.resolution,
            resolvedBy = resolvedBy ?: current.resolvedBy,
            resolvedAtEpochSec = resolvedAtEpochSec ?: current.resolvedAtEpochSec,
            updatedAtEpochSec = bumpUpdatedAtEpochSec ?: current.updatedAtEpochSec,
        )
        tickets[id] = updated
        updated
    }

    override fun insertMessage(message: SupportMessage): SupportMessage = synchronized(lock) {
        messages.getOrPut(message.ticketId) { mutableListOf() }.add(message)
        message
    }

    override fun messages(ticketId: String): List<SupportMessage> = synchronized(lock) {
        messages[ticketId].orEmpty().sortedWith(compareBy<SupportMessage> { it.createdAtEpochSec }.thenBy { it.id })
    }
}
