package com.ridehailing.core.data.safety

import com.ridehailing.core.data.db.AppDatabase
import com.ridehailing.core.data.network.ApiClient
import com.ridehailing.core.data.network.ApiError
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.CheckinRequestDto
import com.ridehailing.core.data.network.CheckinResultDto
import com.ridehailing.core.data.network.ContactCreateRequestDto
import com.ridehailing.core.data.network.ContactListDto
import com.ridehailing.core.data.network.EmergencyContactDto
import com.ridehailing.core.data.network.SafetyIncidentDto
import com.ridehailing.core.data.network.apiErrorFrom
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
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
 * P8-6 safety repository - emergency contacts (self-service CRUD) + SOS + check-in.
 *
 * Every call is a Result - failures carry the VERBATIM server error
 * (invalid_name / invalid_phone / contacts_limit_reached / contact_not_found /
 * ride_not_found / not_your_ride / sos_not_allowed / checkin_not_allowed /
 * checkin_note_too_long, B-04 policy). Not signed in fails typed BEFORE any network
 * (auth_required), exactly like ChatRepository.
 *
 * T-06 honesty: the SOS-time contacts SNAPSHOT lives server-side and comes back in
 * the incident DTO; ride events only carry the contact COUNT. B-04: this self-hosted
 * stack has no SMS/VoIP dispatch - triggering SOS/check-in alert is the notify
 * surface (the admin safety queue + the snapshot), nothing is sent to the contacts.
 */
@Singleton
class SafetyRepository @Inject constructor(
    @ApiClient private val http: HttpClient,
    private val auth: AuthRepository,
    private val db: AppDatabase,
) {
    private suspend fun bearer(): String = auth.accessToken() ?: throw ApiRequestException(
        ApiError("auth_required", "Sign in first", null),
    )

    /**
     * Rider flow passes the LOCAL ride id (serverId resolved exactly like
     * ChatRepository/RideRepository.rateRide); a bare server id passes through.
     */
    private suspend fun serverId(rideId: String): String =
        db.rideDao().byId(rideId)?.serverId ?: rideId

    private suspend fun respondOrThrow(response: HttpResponse): HttpResponse =
        if (response.status.isSuccess()) response else throw ApiRequestException(
            apiErrorFrom(response),
        )

    /** LIST the user's emergency contacts (200; [ContactListDto.limit] echoes the cap). */
    suspend fun contacts(): Result<ContactListDto> = runCatching {
        val response = http.get("/v1/me/contacts") {
            header("Authorization", "Bearer ${bearer()}")
        }
        respondOrThrow(response).body<ContactListDto>()
    }

    /** ADD a contact (201 = the canonical stored row; 400/409 verbatim). */
    suspend fun addContact(name: String, phone: String): Result<EmergencyContactDto> = runCatching {
        val response = http.post("/v1/me/contacts") {
            header("Authorization", "Bearer ${bearer()}")
            contentType(ContentType.Application.Json)
            setBody(ContactCreateRequestDto(name = name.trim(), phone = phone.trim()))
        }
        respondOrThrow(response).body<EmergencyContactDto>()
    }

    /** REMOVE a contact (204; 404 contact_not_found covers unknown AND other users' rows). */
    suspend fun removeContact(contactId: String): Result<Unit> = runCatching {
        val response = http.delete("/v1/me/contacts/$contactId") {
            header("Authorization", "Bearer ${bearer()}")
        }
        respondOrThrow(response)
        Unit
    }

    /**
     * SOS on an ACTIVE ride (201 = OPEN incident with the contacts snapshot baked in;
     * 404 ride_not_found / 403 not_your_ride / 409 sos_not_allowed verbatim). No body.
     */
    suspend fun sos(rideId: String): Result<SafetyIncidentDto> = runCatching {
        val response = http.post("/v1/rides/${serverId(rideId)}/sos") {
            header("Authorization", "Bearer ${bearer()}")
            contentType(ContentType.Application.Json)
        }
        respondOrThrow(response).body<SafetyIncidentDto>()
    }

    /**
     * Check-in: ok=true -> 200 with incident NULL (all-well; the event chain carries
     * it); ok=false -> 201 with the opened CHECKIN_ALERT. An empty/blank note sends NO
     * note key (the DTO omits nulls); 409 checkin_not_allowed / 400
     * checkin_note_too_long surface verbatim.
     */
    suspend fun checkin(rideId: String, ok: Boolean, note: String? = null): Result<SafetyIncidentDto?> =
        runCatching {
            val response = http.post("/v1/rides/${serverId(rideId)}/checkin") {
                header("Authorization", "Bearer ${bearer()}")
                contentType(ContentType.Application.Json)
                setBody(CheckinRequestDto(ok = ok, note = note?.trim()?.takeIf { it.isNotEmpty() }))
            }
            respondOrThrow(response).body<CheckinResultDto>().incident
        }

    companion object {
        /** Server cap (SafetyService.MAX_CONTACTS) - surfaced in the contacts UI. */
        const val CONTACTS_LIMIT = 5
        const val NAME_MAX_CODE_POINTS = 64
        const val PHONE_MIN = 6
        const val PHONE_MAX = 24

        /** Code points of [raw] (surrogate pairs count as ONE - server rule). */
        fun countCodePoints(raw: String): Int {
            var i = 0
            var count = 0
            while (i < raw.length) {
                i += Character.charCount(Character.codePointAt(raw, i))
                count++
            }
            return count
        }

        /** Client mirror of SafetyService.addContact name validation (1..64 cp trimmed). */
        fun isValidName(name: String): Boolean {
            val trimmed = name.trim()
            return trimmed.isNotEmpty() && countCodePoints(trimmed) <= NAME_MAX_CODE_POINTS
        }

        /**
         * Client mirror of SafetyService.addContact phone validation: 6..24 chars,
         * first char '+' or a digit, every char a digit or '+'.
         */
        fun isValidPhone(phone: String): Boolean {
            val trimmed = phone.trim()
            if (trimmed.length !in PHONE_MIN..PHONE_MAX) return false
            if (trimmed[0] != '+' && !trimmed[0].isDigit()) return false
            return trimmed.all { it.isDigit() || it == '+' }
        }
    }
}
