package com.ridehailing.backend.config

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.rbac.Perm
import com.ridehailing.backend.rbac.withPermission
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * P8-4 rider-limits config routes (scheduling/fares/wallet/promos/cancellation
 * pattern): GET (CONFIG_READ) + PATCH (CONFIG_WRITE, D75 FULL-REPLACE). Every
 * accepted patch bumps the signed bundle version and appends a
 * `config.rider_limits.updated` audit event.
 *
 * Contract lessons carried over verbatim from the scheduling section (D49/D75
 * lineage): presence-strict decode of the required key, D49 integral-float
 * leniency (1.0 -> 1, 1.5 -> null), additionalProperties: false, and per-field
 * bounds riding RiderLimitsConfig.validationErrors -> 400 invalid_rider_limits
 * (the single write path keeps the store in-bounds, round-33 ST108/ST201 lesson).
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

/** D49 integral-float leniency (scheduling pattern): 1.0 -> 1, 1.5 -> null. */
private fun JsonObject.integralLong(name: String): Long? {
    val v = this[name] as? JsonPrimitive ?: return null
    if (v.isString) return null
    return v.longOrNull ?: v.doubleOrNull
        ?.takeIf { it == kotlin.math.floor(it) && it.isFinite() && kotlin.math.abs(it) <= 9.0e15 }
        ?.toLong()
}

private val KNOWN_SECTION_KEYS = setOf("maxConcurrentTrips")

@Serializable
data class RiderLimitsConfigUpdatedDto(
    val version: Long,
    val config: RiderLimitsConfig,
)

fun Route.riderLimitsConfigRoutes(service: AuthService, config: ConfigService) {
    route("/v1/admin/config/rider-limits") {
        get {
            call.withPermission(service, Perm.CONFIG_READ) { _ ->
                call.respond(HttpStatusCode.OK, config.riderLimits)
            }
        }
        patch {
            call.withPermission(service, Perm.CONFIG_WRITE) { user ->
                val obj = call.receive<JsonObject>()
                // additionalProperties: false - unknown keys are schema violations -> reject.
                if (obj.keys.any { it !in KNOWN_SECTION_KEYS }) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", "unknown key in the rider-limits section"))
                    return@withPermission
                }
                val maxTrips = obj.integralLong("maxConcurrentTrips")
                    ?: return@withPermission call.respond(
                        HttpStatusCode.BadRequest,
                        err("invalid_body", "maxConcurrentTrips is required and must be an integer"),
                    )
                when (
                    val res = config.updateRiderLimits(
                        user.id,
                        RiderLimitsConfig(maxConcurrentTrips = maxTrips.toInt()),
                    )
                ) {
                    is ConfigService.UpdateResult.Updated ->
                        call.respond(
                            HttpStatusCode.OK,
                            RiderLimitsConfigUpdatedDto(version = res.entry.version, config = config.riderLimits),
                        )
                    is ConfigService.UpdateResult.Invalid ->
                        call.respond(HttpStatusCode.BadRequest, err("invalid_rider_limits", res.code))
                }
            }
        }
    }
}
