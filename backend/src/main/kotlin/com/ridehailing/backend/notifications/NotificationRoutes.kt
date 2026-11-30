package com.ridehailing.backend.notifications

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.withUser
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * P9-1 notification routes (creator-scoped, any authenticated user - no new RBAC
 * perm; the inbox is the user's own projection).
 *
 * - GET /v1/notifications?only=UNREAD (+ D49 pagination, limit 1..500 default 25)
 *   -> 200 {notifications, unread, limit, offset}; 400 invalid_filter /
 *   invalid_pagination.
 * - POST /v1/notifications/{id}/read -> 200 {notification, unread}; 404
 *   notification_not_found (foreign ids answer 404 - no enumeration); 409
 *   already_read.
 * - POST /v1/notifications/read-all -> 200 {marked}.
 * - GET /v1/notifications/preferences -> 200 (effective prefs: stored or defaults).
 * - PUT /v1/notifications/preferences {categories:[...], quietStartHour,
 *   quietEndHour} -> 200 (D75 FULL-REPLACE); 400 invalid_categories /
 *   invalid_quiet_hours. Quiet-hours semantics: the window mutes the LIVE WS push
 *   only, rows are always stored; start == end disables the window.
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class NotificationDto(
    val id: String,
    val category: String,
    val title: String,
    val body: String,
    val rideId: String?,
    val ticketId: String?,
    val readAtEpochSec: Long?,
    val createdAtEpochSec: Long,
)

@Serializable
data class NotificationListDto(
    val notifications: List<NotificationDto>,
    val unread: Int,
    val limit: Int,
    val offset: Int,
)

@Serializable
data class NotificationReadDto(
    val notification: NotificationDto,
    val unread: Int,
)

@Serializable
data class MarkAllReadDto(val marked: Int)

@Serializable
data class NotificationPrefsDto(
    val categories: List<String>,
    val quietStartHour: Int,
    val quietEndHour: Int,
    val updatedAtEpochSec: Long,
)

internal fun Notification.toDto() = NotificationDto(
    id = id, category = category, title = title, body = body,
    rideId = rideId, ticketId = ticketId,
    readAtEpochSec = readAtEpochSec, createdAtEpochSec = createdAtEpochSec,
)

private fun NotificationPrefs.toDto() = NotificationPrefsDto(
    categories = categories.sorted(),
    quietStartHour = quietStartHour,
    quietEndHour = quietEndHour,
    updatedAtEpochSec = updatedAtEpochSec,
)

/** D49 pagination check; returns null after responding 400 invalid_pagination. */
private suspend fun ApplicationCall.paginationOrNull(): Pair<Int, Int>? {
    val rawLimit = request.queryParameters["limit"]
    val rawOffset = request.queryParameters["offset"]
    val limit = rawLimit?.toIntOrNull()
    val offset = rawOffset?.toIntOrNull()
    if (rawLimit != null && (limit == null || limit < 1 || limit > NotificationService.MAX_LIMIT)) {
        respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..${NotificationService.MAX_LIMIT}"))
        return null
    }
    if (rawOffset != null && (offset == null || offset < 0)) {
        respond(HttpStatusCode.BadRequest, err("invalid_pagination", "offset must be a non-negative integer"))
        return null
    }
    return (limit ?: NotificationService.DEFAULT_LIMIT) to (offset ?: 0)
}

/** Prefs body: D75 FULL-REPLACE - every key required, arrays must be strings. */
private sealed class PrefsBody {
    data class Ok(val categories: Set<String>, val quietStartHour: Int, val quietEndHour: Int) : PrefsBody()
    data class Bad(val message: String) : PrefsBody()
}

private suspend fun ApplicationCall.decodePrefsBody(): PrefsBody {
    val raw = receiveText()
    if (raw.isBlank()) return PrefsBody.Bad("prefs body must be a JSON object with categories, quietStartHour and quietEndHour")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return PrefsBody.Bad("prefs body must be a JSON object with categories, quietStartHour and quietEndHour")
    }
    if (obj !is JsonObject) {
        return PrefsBody.Bad("prefs body must be a JSON object with categories, quietStartHour and quietEndHour")
    }
    val cats = (obj["categories"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull
    } ?: return PrefsBody.Bad("categories is required and must be an array of strings")
    val start = (obj["quietStartHour"] as? JsonPrimitive)?.content?.toIntOrNull()
        ?: return PrefsBody.Bad("quietStartHour is required and must be an integer 0..23")
    val end = (obj["quietEndHour"] as? JsonPrimitive)?.content?.toIntOrNull()
        ?: return PrefsBody.Bad("quietEndHour is required and must be an integer 0..23")
    return PrefsBody.Ok(cats.toSet(), start, end)
}

fun Route.notificationRoutes(service: AuthService, notifications: NotificationService) {
    route("/v1/notifications") {
        get {
            call.withUser(service) { user ->
                val only = call.request.queryParameters["only"]
                val onlyUnread = when (only) {
                    null -> false
                    "UNREAD" -> true
                    else -> {
                        call.respond(HttpStatusCode.BadRequest, err("invalid_filter", "only must be UNREAD when present"))
                        return@withUser
                    }
                }
                val (limit, offset) = call.paginationOrNull() ?: return@withUser
                val page = notifications.list(user, onlyUnread, limit, offset)
                call.respond(
                    HttpStatusCode.OK,
                    NotificationListDto(
                        notifications = page.notifications.map { it.toDto() },
                        unread = page.unread,
                        limit = page.limit,
                        offset = page.offset,
                    ),
                )
            }
        }
        post("/{id}/read") {
            call.withUser(service) { user ->
                when (val r = notifications.markRead(user, call.parameters["id"] ?: "")) {
                    is NotificationService.ReadResult.Read ->
                        call.respond(
                            HttpStatusCode.OK,
                            NotificationReadDto(r.notification.toDto(), r.unread),
                        )
                    is NotificationService.ReadResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Read receipt refused: ${r.code}"))
                }
            }
        }
        post("/read-all") {
            call.withUser(service) { user ->
                call.respond(HttpStatusCode.OK, MarkAllReadDto(notifications.markAllRead(user)))
            }
        }
        get("/preferences") {
            call.withUser(service) { user ->
                call.respond(HttpStatusCode.OK, notifications.effectivePrefs(user).toDto())
            }
        }
        put("/preferences") {
            call.withUser(service) { user ->
                val decoded = call.decodePrefsBody()
                if (decoded is PrefsBody.Bad) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", decoded.message))
                    return@withUser
                }
                val b = decoded as PrefsBody.Ok
                when (val r = notifications.putPrefs(user, b.categories, b.quietStartHour, b.quietEndHour)) {
                    is NotificationService.PrefsResult.Saved ->
                        call.respond(HttpStatusCode.OK, r.prefs.toDto())
                    is NotificationService.PrefsResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Preferences refused: ${r.code}"))
                }
            }
        }
    }
}
