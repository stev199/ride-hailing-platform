package com.ridehailing.core.data.network

import kotlinx.serialization.Serializable

/**
 * P9-1 notification wire DTOs - byte-mirrors of the backend contract
 * (NotificationRoutes.kt / openapi P9-1 section). Unknown keys are ignored (D46).
 */

/** One inbox row; [readAtEpochSec] is null while unread. */
@Serializable
data class NotificationDto(
    val id: String,
    /** RIDES | CHAT | SUPPORT | SAFETY. */
    val category: String,
    val title: String,
    val body: String,
    val rideId: String? = null,
    val ticketId: String? = null,
    val readAtEpochSec: Long? = null,
    val createdAtEpochSec: Long,
)

/** 200 response of GET /v1/notifications (D49 offset pagination, server default 25). */
@Serializable
data class NotificationListDto(
    val notifications: List<NotificationDto>,
    val unread: Int,
    val limit: Int,
    val offset: Int,
)

/** 200 response of POST /v1/notifications/{id}/read (row + remaining unread). */
@Serializable
data class NotificationReadDto(
    val notification: NotificationDto,
    val unread: Int,
)

/** 200 response of POST /v1/notifications/read-all. */
@Serializable
data class MarkAllReadDto(val marked: Int)

/** Effective (stored-or-default) preferences; hours 0..23, start == end disables. */
@Serializable
data class NotificationPrefsDto(
    val categories: List<String>,
    val quietStartHour: Int,
    val quietEndHour: Int,
    val updatedAtEpochSec: Long,
)

/** D75 FULL-REPLACE body of PUT /v1/notifications/preferences (every key required). */
@Serializable
data class NotificationPrefsRequestDto(
    val categories: List<String>,
    val quietStartHour: Int,
    val quietEndHour: Int,
)
