package com.ridehailing.backend.rides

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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * P8-2 rating/report routes (spec "rating, tip" + A-16):
 * - POST /v1/rides/{id}/rating - BOTH roles (the participant guard lives in the
 *   service): body {stars 1..5, comment?, tipMinor?}. The tip is an IMMEDIATE
 *   commission-free rider->driver ledger transfer (rider DEBIT allowNegative=true,
 *   driver CREDIT, refType 'ride.tip', reason "tip for ride"); CASH and WALLET
 *   rides both tip in the quote currency (for WALLET the hold was captured at
 *   completion - the tip is separate). ONE rating per rater per ride (409
 *   already_rated); ride must be COMPLETED (409 rating_not_allowed).
 * - POST /v1/rides/{id}/report - participant-only, any non-terminal or COMPLETED
 *   ride (409 report_not_allowed otherwise), category enum + 1..500 code-point
 *   description; feeds the admin support queue (/v1/admin/reports).
 * - GET /v1/users/{id}/rating - authenticated ANY role: {avg 2-decimal|null,
 *   count} aggregate over every rating where ratee_id = id (avg null when empty).
 *
 * Body decoding is the promos pattern (manual JsonObject, round-36 lessons):
 * integral-float leniency for the int64 tipMinor (1.0 -> 1, 1.5 -> 400) and
 * explicit-JSON-null folding for the nullable comment. Unknown keys are ignored
 * (D46 forward-compat, same as RideCreateRequest). Value-level rules (stars
 * range, comment length, tip sign/cap) live in [RatingsService] with the verbatim
 * documented codes; shape-level failures answer 400 invalid_body.
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class MyRatingDto(
    val stars: Int,
    val comment: String?,
    val tipMinor: Long,
)

@Serializable
data class RatingDto(
    val id: String,
    val rideId: String,
    val raterId: String,
    val raterRole: String,
    val rateeId: String,
    val stars: Int,
    val comment: String?,
    val tipMinor: Long,
    val createdAtEpochSec: Long,
)

@Serializable
data class ReportDto(
    val id: String,
    val rideId: String,
    val category: String,
    val description: String,
    val status: String,
    val createdAtEpochSec: Long,
)

@Serializable
data class RatingSummaryDto(
    /** Rounded half-up to 2 decimals; null when the user has no ratings (documented). */
    val avg: Double?,
    val count: Int,
)

private fun Rating.toDto() = RatingDto(
    id = id, rideId = rideId, raterId = raterId, raterRole = raterRole, rateeId = rateeId,
    stars = stars, comment = comment, tipMinor = tipMinor, createdAtEpochSec = createdAtEpochSec,
)

private fun Report.toDto() = ReportDto(
    id = id, rideId = rideId, category = category, description = description,
    status = status, createdAtEpochSec = createdAtEpochSec,
)

/**
 * D49 integral-float leniency (PromoConfigRoutes.integralLong pattern): 1.0 -> 1,
 * 1.5 -> null (schema-invalid anyway). JsonNull IS a JsonPrimitive with
 * isString=false - the explicit-null arm folds BEFORE the numeric decode.
 */
private fun JsonObject.integralLong(name: String): Long? {
    val v = this[name] as? JsonPrimitive ?: return null
    if (v.isString) return null
    return v.longOrNull ?: v.doubleOrNull
        ?.takeIf { it == kotlin.math.floor(it) && it.isFinite() && kotlin.math.abs(it) <= 9.0e15 }
        ?.toLong()
}

private sealed class RatingBody {
    data class Ok(val stars: Int, val comment: String?, val tipMinor: Long) : RatingBody()
    data class Bad(val message: String) : RatingBody()
}

private suspend fun ApplicationCall.decodeRatingBody(): RatingBody {
    val raw = receiveText()
    if (raw.isBlank()) return RatingBody.Bad("rating body must be a JSON object with an integer stars")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return RatingBody.Bad("rating body must be a JSON object with an integer stars")
    }
    if (obj !is JsonObject) return RatingBody.Bad("rating body must be a JSON object with an integer stars")
    // stars: REQUIRED integer (schema 1..5 - the range itself is the service's
    // invalid_stars; a missing/non-numeric/explicit-null stars is shape-invalid).
    val starsLong = obj.integralLong("stars") ?: return RatingBody.Bad("stars is required and must be an integer")
    if (starsLong < Int.MIN_VALUE || starsLong > Int.MAX_VALUE) {
        return RatingBody.Bad("stars is required and must be an integer")
    }
    // comment: [string, null] optional - absent AND explicit null both fold to null.
    val comment = when (val c = obj["comment"]) {
        null, is JsonNull -> null
        is JsonPrimitive -> if (c.isString) c.content else return RatingBody.Bad("comment must be a string")
        else -> return RatingBody.Bad("comment must be a string")
    }
    // tipMinor: optional int64 - absent AND explicit null fold to 0; a PRESENT
    // value must decode integrally (1.0 ok, 1.5/string/bool -> invalid_body).
    val tip = when (val t = obj["tipMinor"]) {
        null, is JsonNull -> 0L
        else -> obj.integralLong("tipMinor") ?: return RatingBody.Bad("tipMinor must be an integer (int64)")
    }
    return RatingBody.Ok(starsLong.toInt(), comment, tip)
}

private sealed class ReportBody {
    data class Ok(val category: String, val description: String) : ReportBody()
    data class Bad(val message: String) : ReportBody()
}

private suspend fun ApplicationCall.decodeReportBody(): ReportBody {
    val raw = receiveText()
    if (raw.isBlank()) return ReportBody.Bad("report body must be a JSON object with category and description")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return ReportBody.Bad("report body must be a JSON object with category and description")
    }
    if (obj !is JsonObject) return ReportBody.Bad("report body must be a JSON object with category and description")
    val category = (obj["category"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return ReportBody.Bad("category is required and must be a string")
    val description = (obj["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return ReportBody.Bad("description is required and must be a string")
    return ReportBody.Ok(category, description)
}

fun Route.ratingRoutes(service: AuthService, ratings: RatingsService) {
    post("/v1/rides/{id}/rating") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            val body = call.decodeRatingBody()
            if (body is RatingBody.Bad) {
                call.respond(HttpStatusCode.BadRequest, err("invalid_body", body.message))
                return@withUser
            }
            val ok = body as RatingBody.Ok
            when (val r = ratings.rateRide(user, id, ok.stars, ok.comment, ok.tipMinor)) {
                is RatingsService.RateResult.Rated ->
                    call.respond(HttpStatusCode.Created, r.rating.toDto())
                is RatingsService.RateResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Rating refused: ${r.code}"))
            }
        }
    }
    post("/v1/rides/{id}/report") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            val body = call.decodeReportBody()
            if (body is ReportBody.Bad) {
                call.respond(HttpStatusCode.BadRequest, err("invalid_body", body.message))
                return@withUser
            }
            val ok = body as ReportBody.Ok
            when (val r = ratings.reportRide(user, id, ok.category, ok.description)) {
                is RatingsService.ReportResult.Reported ->
                    call.respond(HttpStatusCode.Created, r.report.toDto())
                is RatingsService.ReportResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Report refused: ${r.code}"))
            }
        }
    }
    get("/v1/users/{id}/rating") {
        call.withUser(service) { _ ->
            val id = call.parameters["id"] ?: ""
            val s = ratings.ratingSummary(id)
            call.respond(HttpStatusCode.OK, RatingSummaryDto(avg = s.avg, count = s.count))
        }
    }
}
