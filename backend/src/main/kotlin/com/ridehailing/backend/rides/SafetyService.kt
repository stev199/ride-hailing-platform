package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.User
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * P8-6 safety service (spec: rider SOS + safety check-ins R-12 + the admin incident
 * workflow). State-machine and validation rules live HERE; the routes only translate
 * outcomes (B-04 verbatim errors).
 *
 * SOS: participant-only (403 not_your_ride), non-terminal rides (409 sos_not_allowed -
 * an alarm on a COMPLETED ride is a support report P8-2, not an SOS). The reporter's
 * emergency contacts ride the incident as a SNAPSHOT (max 5); the ride.sos event chain
 * entry carries the notified-contacts COUNT (no contact PII in the event log - the
 * incident record is the admin-visible surface).
 *
 * Check-in (R-12 ride-check style): a participant confirms mid-trip that all is well.
 * ok=true is a bare event (ride.checkin_ok); ok=false (or an explicit alert note)
 * opens a CHECKIN_ALERT incident + ride.checkin_alert event.
 *
 * HONEST v1: NO SMS/VoIP dispatch exists in the self-hosted stack (documented in
 * SafetyStore.kt + openapi) - notification = snapshot + event + admin workflow.
 */
class SafetyService(
    private val rides: RideStore,
    private val contacts: EmergencyContactStore,
    private val incidents: SafetyStore,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
    private val eventRecorder: EventRecorder? = null,
    private val idGen: () -> String = { com.ridehailing.backend.auth.Ids.newId() },
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    companion object {
        /** Max emergency contacts per user ( Lyft/Uber style trusted-contacts cap). */
        const val MAX_CONTACTS = 5
        const val NAME_MAX_CODE_POINTS = 64
        const val PHONE_MIN = 6
        const val PHONE_MAX = 24
        const val NOTE_MAX_CODE_POINTS = 500
        val STATUSES = listOf(
            SafetyIncident.STATUS_OPEN,
            SafetyIncident.STATUS_ACK,
            SafetyIncident.STATUS_RESOLVED,
        )
    }

    // ------------------------- emergency contacts -------------------------

    sealed class ContactResult {
        data class Added(val contact: EmergencyContact) : ContactResult()
        data object Deleted : ContactResult()
        data class Error(val status: Int, val code: String) : ContactResult()
    }

    fun addContact(user: User, nameRaw: String, phoneRaw: String): ContactResult {
        val name = nameRaw.trim()
        val phone = phoneRaw.trim()
        if (name.isEmpty() || name.lengthInCodePoints() > NAME_MAX_CODE_POINTS) {
            return ContactResult.Error(400, "invalid_name")
        }
        val phoneOk = phone.length in PHONE_MIN..PHONE_MAX &&
            (phone[0] == '+' || phone[0].isDigit()) &&
            phone.all { it.isDigit() || it == '+' }
        if (!phoneOk) return ContactResult.Error(400, "invalid_phone")
        if (contacts.list(user.id).size >= MAX_CONTACTS) {
            return ContactResult.Error(409, "contacts_limit_reached")
        }
        val contact = EmergencyContact(
            id = idGen(),
            userId = user.id,
            name = name,
            phone = phone,
            createdAtEpochSec = clock().epochSecond,
        )
        return ContactResult.Added(contacts.insert(contact))
    }

    /** Owner-guarded remove: 404 covers both unknown ids and other users' contacts. */
    fun removeContact(user: User, contactId: String): ContactResult =
        if (contacts.delete(user.id, contactId)) {
            ContactResult.Deleted
        } else {
            ContactResult.Error(404, "contact_not_found")
        }

    fun contactsOf(user: User): List<EmergencyContact> = contacts.list(user.id)

    // ------------------------- SOS + check-ins -------------------------

    sealed class IncidentResult {
        data class Created(val incident: SafetyIncident) : IncidentResult()
        /** Check-in confirmed all-well: no incident (the event chain carries it). */
        data object CheckinOk : IncidentResult()
        data class Error(val status: Int, val code: String) : IncidentResult()
    }

    private fun participant(ride: Ride, userId: String): Boolean =
        ride.riderId == userId || (ride.driverId != null && ride.driverId == userId)

    /** SOS on an ACTIVE ride: incident OPEN + contacts snapshot + ride.sos event. */
    fun sos(user: User, rideId: String): IncidentResult {
        val ride = rides.byId(rideId) ?: return IncidentResult.Error(404, "ride_not_found")
        if (!participant(ride, user.id) && !user.role.isAdmin) {
            return IncidentResult.Error(403, "not_your_ride")
        }
        if (ride.status.terminal) return IncidentResult.Error(409, "sos_not_allowed")
        val mine = contacts.list(user.id)
        val snapshot = Json.encodeToString(
            mine.map { ContactSnapshot(name = it.name, phone = it.phone) },
        )
        val incident = incidents.insert(
            SafetyIncident(
                id = idGen(),
                rideId = ride.id,
                reporterId = user.id,
                reporterRole = user.role.name,
                type = SafetyIncident.TYPE_SOS,
                status = SafetyIncident.STATUS_OPEN,
                contactsJson = snapshot,
                note = null,
                ackedBy = null,
                ackedAtEpochSec = null,
                resolution = null,
                resolvedBy = null,
                resolvedAtEpochSec = null,
                createdAtEpochSec = clock().epochSecond,
            ),
        )
        eventRecorder?.append(
            "ride.sos",
            mapOf(
                "rideId" to ride.id,
                "incidentId" to incident.id,
                "reporterId" to user.id,
                "notifiedContacts" to mine.size.toString(),
            ),
        )
        return IncidentResult.Created(incident)
    }

    /**
     * Mid-trip check-in (R-12): ok=true -> ride.checkin_ok event only; ok=false ->
     * CHECKIN_ALERT incident (OPEN) + ride.checkin_alert. Non-terminal rides only
     * (409 checkin_not_allowed).
     */
    fun checkin(user: User, rideId: String, ok: Boolean, note: String? = null): IncidentResult {
        val ride = rides.byId(rideId) ?: return IncidentResult.Error(404, "ride_not_found")
        if (!participant(ride, user.id) && !user.role.isAdmin) {
            return IncidentResult.Error(403, "not_your_ride")
        }
        if (ride.status.terminal) return IncidentResult.Error(409, "checkin_not_allowed")
        val trimmed = note?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed != null && trimmed.lengthInCodePoints() > NOTE_MAX_CODE_POINTS) {
            return IncidentResult.Error(400, "checkin_note_too_long")
        }
        if (ok && trimmed == null) {
            eventRecorder?.append(
                "ride.checkin_ok",
                mapOf("rideId" to ride.id, "userId" to user.id, "role" to user.role.name),
            )
            return IncidentResult.CheckinOk
        }
        val incident = incidents.insert(
            SafetyIncident(
                id = idGen(),
                rideId = ride.id,
                reporterId = user.id,
                reporterRole = user.role.name,
                type = SafetyIncident.TYPE_CHECKIN_ALERT,
                status = SafetyIncident.STATUS_OPEN,
                contactsJson = null,
                note = note,
                ackedBy = null,
                ackedAtEpochSec = null,
                resolution = null,
                resolvedBy = null,
                resolvedAtEpochSec = null,
                createdAtEpochSec = clock().epochSecond,
            ),
        )
        eventRecorder?.append(
            "ride.checkin_alert",
            mapOf("rideId" to ride.id, "incidentId" to incident.id, "reporterId" to user.id),
        )
        return IncidentResult.Created(incident)
    }

    // ------------------------- admin workflow -------------------------

    sealed class AdminResult {
        data class Updated(val incident: SafetyIncident) : AdminResult()
        data class Error(val status: Int, val code: String) : AdminResult()
    }

    /** OPEN -> ACK (admin saw it); 409 already_acknowledged on a re-ack. */
    fun ack(admin: User, incidentId: String): AdminResult {
        require(admin.role.isAdmin) { "admin only" }
        return when (val updated = incidents.ack(incidentId, admin.id, clock().epochSecond)) {
            null -> {
                val existing = incidents.byId(incidentId)
                if (existing == null) AdminResult.Error(404, "incident_not_found")
                else AdminResult.Error(409, "already_acknowledged")
            }
            else -> {
                eventRecorder?.append(
                    "safety.ack",
                    mapOf("incidentId" to incidentId, "by" to admin.id),
                )
                AdminResult.Updated(updated)
            }
        }
    }

    /** (OPEN|ACK) -> RESOLVED with a REQUIRED resolution; single-winner guard. */
    fun resolve(admin: User, incidentId: String, resolutionRaw: String): AdminResult {
        require(admin.role.isAdmin) { "admin only" }
        val resolution = resolutionRaw.trim()
        if (resolution.isEmpty()) return AdminResult.Error(400, "resolution_required")
        if (resolution.lengthInCodePoints() > NOTE_MAX_CODE_POINTS) {
            return AdminResult.Error(400, "resolution_too_long")
        }
        return when (val updated = incidents.resolve(incidentId, admin.id, resolution, clock().epochSecond)) {
            null -> {
                val existing = incidents.byId(incidentId)
                if (existing == null) AdminResult.Error(404, "incident_not_found")
                else AdminResult.Error(409, "already_resolved")
            }
            else -> {
                eventRecorder?.append(
                    "safety.resolve",
                    mapOf("incidentId" to incidentId, "by" to admin.id),
                )
                AdminResult.Updated(updated)
            }
        }
    }

    /** Admin queue (SAFETY_READ). */
    fun list(status: String?, limit: Int, offset: Int): List<SafetyIncident> =
        incidents.list(status, limit, offset)

    fun byId(id: String): SafetyIncident? = incidents.byId(id)

    /** The ride's incidents for the admin trip detail integration. */
    fun byRide(rideId: String): List<SafetyIncident> = incidents.byRide(rideId)

    @Serializable
    private data class ContactSnapshot(val name: String, val phone: String)
}

/** Code-point length shared with the auth round-37 rule (surrogate pairs count once). */
private fun String.lengthInCodePoints(): Int = codePointCount(0, length)
