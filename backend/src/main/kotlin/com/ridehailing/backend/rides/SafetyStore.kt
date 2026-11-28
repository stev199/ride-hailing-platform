package com.ridehailing.backend.rides

/**
 * P8-6 safety model + store ports (spec: rider SOS, safety check-ins R-12, admin
 * safety-incident workflow). Same port pattern as [ReportsStore]: in-memory default,
 * PG-backed on CI via [com.ridehailing.backend.db.PgSafetyStore] (contract test runs
 * BOTH stores identically).
 *
 * Emergency contacts are per-USER (rider OR driver), max 5 (service-enforced). At SOS
 * time the reporter's contacts are SNAPSHOTTED onto the incident - the admin workflow
 * sees exactly who would be notified even if the user edits contacts later.
 *
 * HONEST v1 (documented in DECISIONS + openapi): there is NO SMS/VoIP dispatch in the
 * self-hosted stack - "notify emergency contacts" = the snapshot rides the incident +
 * the ride.sos event chain entry + the admin workflow surfaces it. A real dispatch
 * provider is a Phase 11+ integration, never silently assumed.
 *
 * Incident state machine: OPEN -> ACK (an admin saw it) -> RESOLVED (closed with a
 * resolution). ack/resolve are guarded single-winner store updates (verification
 * review pattern): the PG UPDATE carries the predecessor status in its WHERE, the
 * in-memory store mirrors the guard under its lock. OPEN can jump straight to
 * RESOLVED (ack is a courtesy step, not a gate).
 */
data class EmergencyContact(
    val id: String,
    val userId: String,
    /** 1..64 code points (service-enforced, trimmed). */
    val name: String,
    /** 6..24 chars, digits with an optional leading + (service-enforced, trimmed). */
    val phone: String,
    val createdAtEpochSec: Long,
)

interface EmergencyContactStore {
    fun insert(contact: EmergencyContact): EmergencyContact

    fun byId(id: String): EmergencyContact?

    /** The user's contacts, oldest first (stable rendering order). */
    fun list(userId: String): List<EmergencyContact>

    /** Owner-guarded delete: only the owner's own id matches. */
    fun delete(userId: String, id: String): Boolean
}

data class SafetyIncident(
    val id: String,
    val rideId: String,
    val reporterId: String,
    /** RIDER | DRIVER (who pulled the alarm / failed the check-in). */
    val reporterRole: String,
    /** SOS | CHECKIN_ALERT. */
    val type: String,
    val status: String,
    /** Snapshot of the reporter's emergency contacts at SOS time (JSON array). */
    val contactsJson: String?,
    /** Check-in alert note (0..500 code points); null for SOS. */
    val note: String?,
    val ackedBy: String?,
    val ackedAtEpochSec: Long?,
    val resolution: String?,
    val resolvedBy: String?,
    val resolvedAtEpochSec: Long?,
    val createdAtEpochSec: Long,
) {
    companion object {
        const val STATUS_OPEN = "OPEN"
        const val STATUS_ACK = "ACK"
        const val STATUS_RESOLVED = "RESOLVED"
        const val TYPE_SOS = "SOS"
        const val TYPE_CHECKIN_ALERT = "CHECKIN_ALERT"
    }
}

interface SafetyStore {
    fun insert(incident: SafetyIncident): SafetyIncident

    fun byId(id: String): SafetyIncident?

    /** Admin queue, newest first, optional status filter (null = all). */
    fun list(status: String?, limit: Int, offset: Int): List<SafetyIncident>

    /** The ride's incidents (admin trip detail integration), oldest first. */
    fun byRide(rideId: String): List<SafetyIncident>

    /** Guarded OPEN -> ACK; null when unknown OR not OPEN. */
    fun ack(id: String, ackedBy: String, nowEpochSec: Long): SafetyIncident?

    /** Guarded (OPEN|ACK) -> RESOLVED; null when unknown OR already RESOLVED. */
    fun resolve(id: String, resolvedBy: String, resolution: String, nowEpochSec: Long): SafetyIncident?
}
