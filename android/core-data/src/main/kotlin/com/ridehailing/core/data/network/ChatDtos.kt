package com.ridehailing.core.data.network

import kotlinx.serialization.Serializable

/**
 * P8-5 live-trip comms wire DTOs - byte-mirrors of the backend contracts
 * (ChatRoutes.kt, ShareRoutes.kt, DriverRoutes.kt position). Unknown keys are
 * ignored (D46) so the backend can add fields ahead of the app release.
 */

/** Body of POST /v1/rides/{id}/chat (1..500 code points enforced server-side). */
@Serializable
data class ChatSendRequestDto(val body: String)

/** One chat message; [seq] is per-ride monotonic 1..N and doubles as the WS replay cursor. */
@Serializable
data class ChatMessageDto(
    val id: String,
    val rideId: String,
    val senderId: String,
    /** "RIDER" | "DRIVER" (backend CHECK constraint). */
    val senderRole: String,
    val seq: Long,
    val body: String,
    val createdAtEpochSec: Long,
)

/** 200 response of GET /v1/rides/{id}/chat?after=&limit= (messages oldest-first, seq > after). */
@Serializable
data class ChatTranscriptDto(
    val messages: List<ChatMessageDto>,
    val limit: Int,
    val after: Long,
)

/** 201 response of POST /v1/rides/{id}/share - idempotent mint (same token returned). */
@Serializable
data class ShareMintedDto(
    val rideId: String,
    /** 32 lowercase hex chars. */
    val shareToken: String,
)

/** PII-free public snapshot of GET /v1/share/{token} (no auth; no ids/coords/money). */
@Serializable
data class SharedTripDto(
    val status: String,
    val city: String,
    val rideType: String,
    val pickupName: String? = null,
    val dropoffName: String? = null,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
)

/** 200 response of POST /v1/driver/rides/{id}/position (mid-trip deviation verdict). */
@Serializable
data class DriverPositionDto(
    val deviation: Boolean,
    /** Planar-approx distance to the pickup->dropoff corridor, 2 decimals. */
    val distanceKm: Double,
    /** Server threshold (2.0 km). */
    val thresholdKm: Double,
)

/** Optional body of POST /v1/rides/{id}/start (absent = the legacy no-body start). */
@Serializable
data class StartPinRequestDto(val pin: String)
