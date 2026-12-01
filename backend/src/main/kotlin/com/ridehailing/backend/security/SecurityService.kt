package com.ridehailing.backend.security

import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStore
import com.ridehailing.backend.lengthInCodePoints
import com.ridehailing.backend.rbac.AdminService

/**
 * P9-4 security center service (spec admin §security center). Detection lives in
 * [SecurityCenter]; THIS service owns the QUEUE workflow: privacy requests
 * (GDPR-style export/delete, hard constraint 8), the document re-check queue
 * (follow-ups on the P6-1 verification submissions - the re-review itself stays
 * the VERIFIER flow), and the admin resolve workflow.
 *
 * GDPR honesty (B-04): "export" v1 queues the request - the rider-facing data
 * already IS exportable (profile via /v1/me, history/rides/wallet/tickets via
 * their list endpoints); the queue records the demand + the admin handling.
 * "delete" fulfillment is REAL: [fulfillDelete] drives AdminService.deleteUser
 * (status=DELETED + all sessions revoked + audited). Financial/ledger records
 * stay (immutable audit log, hard constraint 8) - documented, not hidden.
 */
class SecurityService(
    private val events: SecurityEventStore,
    private val users: UserStore,
    private val admin: AdminService,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
    private val idGen: () -> String = { com.ridehailing.backend.auth.Ids.newId() },
    private val eventRecorder: EventRecorder? = null,
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    companion object {
        const val RESOLUTION_MAX_CODE_POINTS = 512
        val STATUSES = SecurityEventStatus.entries.map { it.name }
        val TYPES = SecurityEventType.entries.map { it.name }
        /** The rider-facing privacy list shows ONLY the privacy-request half. */
        val PRIVACY_TYPES = listOf(
            SecurityEventType.DATA_EXPORT_REQUEST,
            SecurityEventType.DATA_DELETE_REQUEST,
        )
    }

    sealed class RequestResult {
        data class Created(val event: SecurityEvent) : RequestResult()
        data class Error(val status: Int, val code: String) : RequestResult()
    }

    private fun validateNote(noteRaw: String?): RequestResult.Error? {
        if (noteRaw != null && noteRaw.trim().lengthInCodePoints() > SecurityCenter.NOTE_MAX_CODE_POINTS) {
            return RequestResult.Error(400, "note_too_long")
        }
        return null
    }

    fun requestExport(user: User, noteRaw: String?): RequestResult =
        validateNote(noteRaw) ?: RequestResult.Created(
            appendQueueReturn(user.id, SecurityEventType.DATA_EXPORT_REQUEST, noteRaw?.trim(), "security.privacy_request"),
        )

    fun requestDelete(user: User, noteRaw: String?): RequestResult =
        validateNote(noteRaw) ?: RequestResult.Created(
            appendQueueReturn(user.id, SecurityEventType.DATA_DELETE_REQUEST, noteRaw?.trim(), "security.privacy_request"),
        )

    private fun appendQueueReturn(userId: String?, type: SecurityEventType, detail: String?, auditType: String): SecurityEvent {
        val event = events.append(
            SecurityEvent(
                id = idGen(), type = type, userId = userId,
                detail = detail?.take(SecurityCenter.DETAIL_MAX_CODE_POINTS),
                status = SecurityEventStatus.OPEN, createdAtEpochSec = clock().epochSecond,
            ),
        )
        eventRecorder?.append(
            auditType,
            mapOf("userId" to userId, "eventId" to event.id, "type" to type.name),
        )
        return event
    }

    /** The rider's OWN privacy requests (newest first; D49-style paging). */
    fun ownRequests(userId: String, limit: Int, offset: Int): List<SecurityEvent> =
        PRIVACY_TYPES.flatMap { type -> events.list(null, type, userId, limit, 0) }
            .sortedByDescending { it.createdAtEpochSec }
            .drop(offset)
            .take(limit)

    fun list(status: SecurityEventStatus?, type: SecurityEventType?, limit: Int, offset: Int): List<SecurityEvent> =
        events.list(status, type, null, limit, offset)

    fun byId(id: String): SecurityEvent? = events.findById(id)

    sealed class AdminResult {
        data class Updated(val event: SecurityEvent) : AdminResult()
        data class Error(val status: Int, val code: String) : AdminResult()
    }

    fun resolve(id: String, resolutionRaw: String): AdminResult {
        val resolution = resolutionRaw.trim()
        if (resolution.isEmpty()) return AdminResult.Error(400, "resolution_required")
        if (resolution.lengthInCodePoints() > RESOLUTION_MAX_CODE_POINTS) {
            return AdminResult.Error(400, "resolution_too_long")
        }
        val current = events.findById(id) ?: return AdminResult.Error(404, "security_event_not_found")
        if (current.status == SecurityEventStatus.RESOLVED) return AdminResult.Error(409, "already_resolved")
        val resolved = events.resolve(id, resolution, clock().epochSecond)
            ?: return AdminResult.Error(404, "security_event_not_found")
        eventRecorder?.append(
            "security.resolved",
            mapOf("eventId" to id, "type" to resolved.type.name),
        )
        return AdminResult.Updated(resolved)
    }

    /** Admin follow-up on a driver's declared documents (the P6-1 review stays VERIFIER's). */
    fun createDocRecheck(userId: String, noteRaw: String?): AdminResult {
        if (users.findById(userId) == null) return AdminResult.Error(400, "user_not_found")
        validateNote(noteRaw)?.let { return AdminResult.Error(it.status, it.code) }
        val event = appendQueueReturn(userId, SecurityEventType.DOC_RECHECK, noteRaw?.trim(), "security.doc_recheck")
        return AdminResult.Updated(event)
    }

    sealed class FulfillResult {
        data class Deleted(val user: com.ridehailing.backend.auth.User, val event: SecurityEvent) : FulfillResult()
        data class Error(val status: Int, val code: String) : FulfillResult()
    }

    /**
     * GDPR-style delete fulfillment: the DATA_DELETE_REQUEST event drives a REAL
     * account deletion via AdminService.deleteUser (DELETED status + every session
     * revoked + audited), then the event resolves as "account_deleted".
     */
    fun fulfillDelete(actor: User, eventId: String): FulfillResult {
        val event = events.findById(eventId) ?: return FulfillResult.Error(404, "security_event_not_found")
        // 409, NOT 400 (ST202, run 46591227124): the event EXISTS - a wrong type is a
        // state conflict on the addressed resource, and a schema-valid request must
        // never draw a validation-class code (400/422 are reserved for invalid input).
        if (event.type != SecurityEventType.DATA_DELETE_REQUEST) return FulfillResult.Error(409, "not_a_delete_request")
        if (event.status == SecurityEventStatus.RESOLVED) return FulfillResult.Error(409, "already_resolved")
        val targetId = event.userId ?: return FulfillResult.Error(404, "user_not_found")
        return when (val r = admin.deleteUser(actor, targetId)) {
            is AdminService.DeleteResult.Deleted -> {
                val resolved = events.resolve(eventId, "account_deleted", clock().epochSecond)
                    ?: return FulfillResult.Error(409, "already_resolved") // racing winner took the resolve
                FulfillResult.Deleted(r.user, resolved)
            }
            is AdminService.DeleteResult.Forbidden -> FulfillResult.Error(403, "self_delete_forbidden")
            is AdminService.DeleteResult.NotFound -> FulfillResult.Error(404, "user_not_found")
        }
    }
}
