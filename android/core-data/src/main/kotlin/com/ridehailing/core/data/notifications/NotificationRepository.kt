package com.ridehailing.core.data.notifications

import com.ridehailing.core.data.network.ApiClient
import com.ridehailing.core.data.network.ApiError
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.MarkAllReadDto
import com.ridehailing.core.data.network.NotificationListDto
import com.ridehailing.core.data.network.NotificationPrefsDto
import com.ridehailing.core.data.network.NotificationPrefsRequestDto
import com.ridehailing.core.data.network.NotificationReadDto
import com.ridehailing.core.data.network.apiErrorFrom
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import javax.inject.Inject
import javax.inject.Singleton

/**
 * P9-1 notification repository - the rider/driver inbox + preference center
 * (/v1/notifications*). Every call is a Result - failures carry the VERBATIM
 * server error (invalid_filter / invalid_pagination / notification_not_found /
 * already_read / invalid_categories / invalid_quiet_hours, B-04). Not signed in
 * fails typed BEFORE any network (auth_required), exactly like
 * SupportRepository/SafetyRepository.
 *
 * Honest UX notes for the UI layer: notifications are DERIVED server-side from
 * the event chain (never user-writable); [readAtEpochSec] is null while unread.
 * Quiet hours mute only the LIVE WS push - rows are ALWAYS stored, so the inbox
 * shows everything and a muted push is recovered on the next inbox read.
 */
@Singleton
class NotificationRepository @Inject constructor(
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

    /** LIST the caller's inbox, newest first (D49 pagination; server default 25). */
    suspend fun inbox(onlyUnread: Boolean = false, limit: Int = PAGE_SIZE, offset: Int = 0): Result<NotificationListDto> =
        runCatching {
            val query = buildString {
                append("/v1/notifications?limit=$limit&offset=$offset")
                if (onlyUnread) append("&only=UNREAD")
            }
            val response = http.get(query) {
                header("Authorization", "Bearer ${bearer()}")
            }
            respondOrThrow(response).body<NotificationListDto>()
        }

    /** ONE read receipt (200 carries the row + the remaining unread). */
    suspend fun markRead(id: String): Result<NotificationReadDto> = runCatching {
        val response = http.post("/v1/notifications/$id/read") {
            header("Authorization", "Bearer ${bearer()}")
        }
        respondOrThrow(response).body<NotificationReadDto>()
    }

    /** Mark EVERY unread row read (200 marked = rows flipped; 0 = inbox clean). */
    suspend fun markAllRead(): Result<MarkAllReadDto> = runCatching {
        val response = http.post("/v1/notifications/read-all") {
            header("Authorization", "Bearer ${bearer()}")
        }
        respondOrThrow(response).body<MarkAllReadDto>()
    }

    /** Effective preferences: stored or the defaults (all categories, no window). */
    suspend fun preferences(): Result<NotificationPrefsDto> = runCatching {
        val response = http.get("/v1/notifications/preferences") {
            header("Authorization", "Bearer ${bearer()}")
        }
        respondOrThrow(response).body<NotificationPrefsDto>()
    }

    /** D75 FULL-REPLACE save (400 invalid_categories / invalid_quiet_hours verbatim). */
    suspend fun putPreferences(
        categories: Set<String>,
        quietStartHour: Int,
        quietEndHour: Int,
    ): Result<NotificationPrefsDto> = runCatching {
        val response = http.put("/v1/notifications/preferences") {
            header("Authorization", "Bearer ${bearer()}")
            contentType(ContentType.Application.Json)
            setBody(
                NotificationPrefsRequestDto(
                    categories = categories.sorted(),
                    quietStartHour = quietStartHour,
                    quietEndHour = quietEndHour,
                ),
            )
        }
        respondOrThrow(response).body<NotificationPrefsDto>()
    }

    companion object {
        /** D49 pagination default - the UI page size matches the server default. */
        const val PAGE_SIZE = 25

        /** The platform category set (mirrors the backend enum). */
        val CATEGORIES = listOf("RIDES", "CHAT", "SUPPORT", "SAFETY")

        /** Client mirror of the prefs validation: non-empty subset of CATEGORIES. */
        fun isValidCategories(categories: Set<String>): Boolean =
            categories.isNotEmpty() && categories.all { it in CATEGORIES }

        /** Client mirror of the quiet-hours validation: 0..23 (start == end disables). */
        fun isValidQuietHours(start: Int, end: Int): Boolean = start in 0..23 && end in 0..23
    }
}
