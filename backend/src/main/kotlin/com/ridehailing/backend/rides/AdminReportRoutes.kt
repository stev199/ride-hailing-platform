package com.ridehailing.backend.rides

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.rbac.Perm
import com.ridehailing.backend.rbac.withPermission
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * P8-2 admin report queue (support-center semantics, RBAC choice documented in
 * Rbac.kt): REPORTS_READ for the queue reads (ADMIN_SUPPORT/ADMIN_OPS/ADMIN_SUPER),
 * REPORTS_WRITE for the resolve (spec A-16 lost-and-found + issue workflow).
 * Every resolve is audited by the SERVICE (report.resolved event) - the routes
 * only translate outcomes.
 * - GET /v1/admin/reports - newest first, optional ?status=OPEN|RESOLVED filter
 *   (unknown filter = 400 invalid_status, admin rides precedent) + offset
 *   pagination (limit 1..500 default 50, D49 generator-precision).
 * - GET /v1/admin/reports/{id} - one report; 404 report_not_found for unknown ids.
 * - POST /v1/admin/reports/{id}/resolve - body {resolution 1..500 code points}
 *   required (400 resolution_required / resolution_too_long); already-resolved =
 *   409 already_resolved (single-winner store guard).
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class AdminReportDto(
    val id: String,
    val rideId: String,
    val reporterId: String,
    val category: String,
    val description: String,
    val status: String,
    val resolution: String?,
    val createdAtEpochSec: Long,
    val resolvedBy: String?,
    val resolvedAtEpochSec: Long?,
)

@Serializable
data class AdminReportListDto(
    val reports: List<AdminReportDto>,
    val limit: Int,
    val offset: Int,
)

private fun Report.toAdminDto() = AdminReportDto(
    id = id, rideId = rideId, reporterId = reporterId, category = category,
    description = description, status = status, resolution = resolution,
    createdAtEpochSec = createdAtEpochSec, resolvedBy = resolvedBy, resolvedAtEpochSec = resolvedAtEpochSec,
)

/**
 * Pagination contract copied from AdminTrips (D49 generator-precision): a PRESENT
 * limit/offset must parse as an integer; out-of-range = 400 invalid_pagination.
 */
private suspend fun ApplicationCall.paginationOr400(defaultLimit: Int, maxLimit: Int): Pair<Int, Int>? {
    suspend fun bad(detail: String): Nothing? {
        respond(HttpStatusCode.BadRequest, err("invalid_pagination", detail))
        return null
    }
    val rawLimit = request.queryParameters["limit"]
    val rawOffset = request.queryParameters["offset"]
    val limit = rawLimit?.toIntOrNull() ?: if (rawLimit != null) return bad("limit must be an integer in 1..$maxLimit") else defaultLimit
    val offset = rawOffset?.toIntOrNull() ?: if (rawOffset != null) return bad("offset must be a non-negative integer") else 0
    if (limit < 1 || limit > maxLimit || offset < 0) return bad("limit must be 1..$maxLimit, offset must be >= 0")
    return limit to offset
}

/**
 * Resolve body decode (manual JsonObject, promos pattern): `resolution` is a
 * REQUIRED string, so absent / explicit null / non-string / malformed JSON /
 * blank body all answer null (= 400 invalid_body). An EMPTY STRING is shape-valid
 * and passes through - the SERVICE answers 400 resolution_required for it (the
 * documented value-level code, distinct from the shape-level invalid_body).
 */
private suspend fun ApplicationCall.decodeResolution(): String? {
    val raw = receiveText()
    if (raw.isBlank()) return null
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return null
    }
    if (obj !is JsonObject) return null
    return (obj["resolution"] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

fun Route.adminReportRoutes(service: AuthService, ratings: RatingsService) {
    route("/v1/admin/reports") {
        get {
            call.withPermission(service, Perm.REPORTS_READ) { _ ->
                val (limit, offset) = call.paginationOr400(defaultLimit = 50, maxLimit = 500)
                    ?: return@withPermission
                val status = call.request.queryParameters["status"]?.let { raw ->
                    if (raw == Report.STATUS_OPEN || raw == Report.STATUS_RESOLVED) raw else run {
                        call.respond(HttpStatusCode.BadRequest, err("invalid_status", "Unknown report status: $raw"))
                        return@withPermission
                    }
                }
                val reports = ratings.listReports(status, limit, offset)
                call.respond(HttpStatusCode.OK, AdminReportListDto(reports = reports.map { it.toAdminDto() }, limit = limit, offset = offset))
            }
        }
        get("/{id}") {
            call.withPermission(service, Perm.REPORTS_READ) { _ ->
                val report = ratings.reportById(call.parameters["id"] ?: "")
                if (report == null) {
                    call.respond(HttpStatusCode.NotFound, err("report_not_found", "No such report"))
                } else {
                    call.respond(HttpStatusCode.OK, report.toAdminDto())
                }
            }
        }
        post("/{id}/resolve") {
            call.withPermission(service, Perm.REPORTS_WRITE) { admin ->
                val id = call.parameters["id"] ?: ""
                val resolution = call.decodeResolution() ?: run {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        err("invalid_body", "resolution is required and must be a string"),
                    )
                    return@withPermission
                }
                when (val r = ratings.resolveReport(admin.id, id, resolution)) {
                    is RatingsService.ResolveResult.Resolved ->
                        call.respond(HttpStatusCode.OK, r.report.toAdminDto())
                    is RatingsService.ResolveResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Resolve refused: ${r.code}"))
                }
            }
        }
    }
}
