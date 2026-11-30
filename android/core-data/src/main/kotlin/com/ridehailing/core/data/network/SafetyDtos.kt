package com.ridehailing.core.data.network

import kotlinx.serialization.Serializable

/**
 * P8-6 safety wire DTOs - byte-mirrors of the backend contract (SafetyRoutes.kt).
 * Unknown keys are ignored (D46) so the backend can add fields ahead of the app
 * release without breaking older clients.
 */

/** Body of POST /v1/me/contacts (server: name 1..64 cp, phone 6..24 chars, digits/+). */
@Serializable
data class ContactCreateRequestDto(val name: String, val phone: String)

/** One self-service emergency contact (rider AND driver; cap 5 server-side). */
@Serializable
data class EmergencyContactDto(
    val id: String,
    val name: String,
    val phone: String,
    val createdAtEpochSec: Long,
)

/** 200 response of GET /v1/me/contacts ([limit] echoes the server cap, 5). */
@Serializable
data class ContactListDto(val contacts: List<EmergencyContactDto>, val limit: Int)

/** One snapshot row inside an incident - name+phone ONLY (no ids, no owner link). */
@Serializable
data class IncidentContactDto(val name: String, val phone: String)

/**
 * A safety incident (SOS or check-in alert). [contacts] is the SOS-TIME snapshot
 * (empty for CHECKIN_ALERT); [note] is the check-in note (null for SOS). T-06:
 * ride.sos / ride.checkin_* events carry only the contact COUNT - this DTO (and its
 * snapshot) is readable by the participant who created it and by SAFETY_READ admins.
 */
@Serializable
data class SafetyIncidentDto(
    val id: String,
    val rideId: String,
    val reporterId: String,
    val reporterRole: String,
    /** "SOS" | "CHECKIN_ALERT". */
    val type: String,
    /** "OPEN" | "ACK" | "RESOLVED". */
    val status: String,
    val contacts: List<IncidentContactDto>,
    val note: String?,
    val ackedAtEpochSec: Long?,
    val resolution: String?,
    val resolvedAtEpochSec: Long?,
    val createdAtEpochSec: Long,
)

/** Body of POST /v1/rides/{id}/checkin (absent note key = no note; ok is required). */
@Serializable
data class CheckinRequestDto(val ok: Boolean, val note: String? = null)

/**
 * Response of POST /v1/rides/{id}/checkin: 200 = all-well check-in (incident null),
 * 201 = ok=false opened a CHECKIN_ALERT (incident present).
 */
@Serializable
data class CheckinResultDto(val incident: SafetyIncidentDto?)
