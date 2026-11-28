package com.ridehailing.core.data.network

import kotlinx.serialization.Serializable

/**
 * P8-2 ratings/tips/reports wire DTOs - byte-mirrors of the backend contract
 * (RatingRoutes.kt + openapi RatingRequest/MyRating/RatingSummary/ReportRequest/
 * ReportDto, docs/api/openapi.yaml). Unknown keys are ignored (D46) so the backend
 * can add fields ahead of the app release. Errors surface VERBATIM (B-04): the
 * documented codes are already_rated / rating_not_allowed / invalid_tip /
 * invalid_stars / comment_too_long (rating), report_not_allowed / invalid_category /
 * description_required / description_too_long (report).
 */

/**
 * P8-2 report category enum mirror (openapi ReportRequest.category
 * LOST_ITEM|ISSUE|OTHER): kotlinx serializes the NAME, which is exactly the wire
 * value; unknown wire values surface as the verbatim 400 invalid_category.
 */
enum class ReportCategory { LOST_ITEM, ISSUE, OTHER }

/**
 * POST /v1/rides/{id}/rating body (BOTH roles): stars 1..5 (400 invalid_stars),
 * optional comment <= 200 CODE POINTS (400 comment_too_long - blank folds to null
 * server-side; explicit nulls are never sent because ApiJson sets explicitNulls=false)
 * and the optional RIDER->DRIVER tip tipMinor >= 0 (400 invalid_tip when a DRIVER
 * sends tip > 0 or the value is out of range). ONE rating per rater per ride
 * (409 already_rated).
 */
@Serializable
data class RatingRequestDto(
    val stars: Int,
    val comment: String? = null,
    val tipMinor: Long = 0,
)

/**
 * POST /v1/rides/{id}/report body (participant-only): description is REQUIRED,
 * 1..500 CODE POINTS (400 description_required / description_too_long).
 */
@Serializable
data class ReportRequestDto(
    val category: ReportCategory,
    val description: String,
)

/** The caller's own rating for one ride (additive nullable RideDto.myRating). */
@Serializable
data class MyRatingDto(
    val stars: Int,
    val comment: String? = null,
    val tipMinor: Long = 0,
)

/** 201 response of POST /v1/rides/{id}/rating. */
@Serializable
data class RatingDto(
    val id: String,
    val rideId: String,
    val raterId: String,
    val raterRole: String,
    val rateeId: String,
    val stars: Int,
    val comment: String? = null,
    val tipMinor: Long = 0,
    val createdAtEpochSec: Long,
)

/** 201 response of POST /v1/rides/{id}/report (participant-facing shape). */
@Serializable
data class ReportDto(
    val id: String,
    val rideId: String,
    val category: String,
    val description: String,
    val status: String,
    val createdAtEpochSec: Long,
)

/**
 * GET /v1/users/{id}/rating aggregate: avg is rounded half-up to 2 decimals and NULL
 * when the user has no ratings yet (documented); count >= 0.
 */
@Serializable
data class RatingSummaryDto(
    val avg: Double? = null,
    val count: Int,
)
