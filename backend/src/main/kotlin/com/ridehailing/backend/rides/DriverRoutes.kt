package com.ridehailing.backend.rides

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.withUser
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.request.receiveText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * P5 driver routes (spec delivery plan 5 - driver app flow):
 * - POST /v1/driver/duty - DRIVER only; toggles the per-process duty registry with the
 *   driver's last position (audited; persistence lands with Phase 7 store work).
 * - GET /v1/driver/rides/available - DRIVER on duty; REQUESTED rides closest first.
 * - GET /v1/driver/rides - rides assigned to THIS driver, newest first.
 * - POST /v1/rides/{id}/accept|arrive|start|complete - driver-owned trip transitions;
 *   accept is the ATOMIC single-winner claim (409 already_accepted for the loser).
 * - POST /v1/rides/{id}/cancel (P8-1) - driver abort of an ACCEPTED/ARRIVED ride,
 *   FEE-FREE for the rider (hold released, rider never charged): the REGISTRATION is
 *   shared with the rider cancel in RideRoutes.kt - Ktor resolves the FIRST route at
 *   equal quality (the module catch-all comment documents the same rule), so a second
 *   registration here would be dead code. The route-level role dispatch sends DRIVER
 *   tokens to [respondDriverCancel]; RideService.driverCancel re-checks the role
 *   (403 driver_role_required) so a rider token can never reach the driver flow.
 *
 * DRIVER-DTO PARITY (spec verification item 2): driver DTOs carry NO rider PII - no
 * riderId, no contact data. The quote the rider agreed to rides verbatim (amount,
 * currency, mode) so the driver sees exactly what the rider sees about price.
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

/** P8-5c start-body shapes: absent/empty, a pin, or a malformed body. */
private sealed class DriverRoutesStartBody {
    object Empty : DriverRoutesStartBody()
    data class Pin(val pin: String) : DriverRoutesStartBody()
    data class Bad(val message: String) : DriverRoutesStartBody()
}

private suspend fun io.ktor.server.application.ApplicationCall.decodeStartBody(): DriverRoutesStartBody {
    val raw = receiveText()
    if (raw.isBlank()) return DriverRoutesStartBody.Empty
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return DriverRoutesStartBody.Bad("start body must be a JSON object with an optional string pin")
    }
    if (obj !is JsonObject) return DriverRoutesStartBody.Bad("start body must be a JSON object with an optional string pin")
    return when (val p = obj["pin"]) {
        null, is JsonNull -> DriverRoutesStartBody.Empty
        is JsonPrimitive -> if (p.isString) DriverRoutesStartBody.Pin(p.content) else DriverRoutesStartBody.Bad("pin must be a string")
        else -> DriverRoutesStartBody.Bad("pin must be a string")
    }
}

@Serializable
data class DriverDutyRequest(val online: Boolean, val lat: Double, val lon: Double)

@Serializable
data class DriverDutyDto(
    val online: Boolean,
    val lat: Double,
    val lon: Double,
    val updatedAtEpochSec: Long,
)

@Serializable
data class DriverQuoteDto(
    val amountMinor: Long,
    val currency: String,
    val mode: String,
    val meteredCapMinor: Long,
    val validUntilEpochSec: Long,
)

@Serializable
data class DriverRideDto(
    val id: String,
    val status: String,
    val city: String,
    val rideType: String,
    val paymentMethod: String,
    val note: String?,
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val pickupName: String?,
    val dropoffName: String?,
    val quote: DriverQuoteDto,
    val cancelFeeMinor: Long,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
    val distanceMeters: Double? = null,
    /** P7-6: the amount actually charged/owed (quote minus promo discount). */
    val chargeAmountMinor: Long,
)

private fun Ride.toDriverDto(distanceMeters: Double? = null) = DriverRideDto(
    id = id,
    status = status.name,
    city = city,
    rideType = rideType,
    paymentMethod = paymentMethod,
    note = note,
    pickupLat = pickupLat,
    pickupLon = pickupLon,
    dropoffLat = dropoffLat,
    dropoffLon = dropoffLon,
    pickupName = pickupName,
    dropoffName = dropoffName,
    quote = DriverQuoteDto(
        amountMinor = quoteAmountMinor,
        currency = quoteCurrency,
        mode = quoteMode,
        meteredCapMinor = quoteMeteredCapMinor,
        validUntilEpochSec = quoteValidUntilEpochSec,
    ),
    cancelFeeMinor = cancelFeeMinor,
    createdAtEpochSec = createdAtEpochSec,
    updatedAtEpochSec = updatedAtEpochSec,
    distanceMeters = distanceMeters,
    chargeAmountMinor = chargeAmountMinor,
)

@Serializable
data class DriverRideListDto(
    val rides: List<DriverRideDto>,
    val limit: Int,
    val offset: Int,
)

private suspend fun actionResult(call: io.ktor.server.application.ApplicationCall, r: RideService.DriverActionResult) {
    when (r) {
        is RideService.DriverActionResult.Ok -> call.respond(HttpStatusCode.OK, r.ride.toDriverDto())
        is RideService.DriverActionResult.Error ->
            call.respond(
                HttpStatusCode.fromValue(r.status),
                err(r.code, "Driver action refused: ${r.code}"),
            )
    }
}

/**
 * P8-1 driver-cancel mapping (called from the SHARED POST /v1/rides/{id}/cancel
 * registration in RideRoutes.kt - see the file KDoc for the single-winner Ktor
 * resolution rationale). Responds the DRIVER DTO (no rider PII); a rider token
 * dispatched here by a future routing change would still be stopped by the service
 * role guard (403 driver_role_required).
 */
internal suspend fun respondDriverCancel(
    call: io.ktor.server.application.ApplicationCall,
    rides: RideService,
    driver: com.ridehailing.backend.auth.User,
    id: String,
    reason: String?,
) {
    when (val r = rides.driverCancel(driver, id, reason)) {
        is RideService.CancelResult.Cancelled -> call.respond(HttpStatusCode.OK, r.ride.toDriverDto())
        is RideService.CancelResult.Error ->
            call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Driver action refused: ${r.code}"))
    }
}

fun Route.driverRoutes(service: AuthService, rides: RideService, store: RideStore) {
    route("/v1/driver") {
        post("/duty") {
            call.withUser(service) { driver ->
                val req = call.receive<DriverDutyRequest>()
                when (val r = rides.setDuty(driver, req.online, req.lat, req.lon)) {
                    is RideService.DutyResult.Set ->
                        call.respond(
                            HttpStatusCode.OK,
                            DriverDutyDto(r.state.online, r.state.lat, r.state.lon, r.state.updatedAtEpochSec),
                        )
                    is RideService.DutyResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Duty refused: ${r.code}"))
                }
            }
        }
        get("/rides/available") {
            call.withUser(service) { driver ->
                val limitRaw = call.request.queryParameters["limit"]
                val limit = limitRaw?.toIntOrNull()
                if (limitRaw != null && (limit == null || limit !in 1..50)) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..50"))
                    return@withUser
                }
                when (val r = rides.availableRides(driver, limit ?: 20)) {
                    is RideService.AvailableResult.Ok ->
                        call.respond(
                            HttpStatusCode.OK,
                            DriverRideListDto(
                                rides = r.rides.map { it.ride.toDriverDto(it.distanceMeters) },
                                limit = limit ?: 20,
                                offset = 0,
                            ),
                        )
                    is RideService.AvailableResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Available rides refused: ${r.code}"))
                }
            }
        }
        get("/rides") {
            call.withUser(service) { driver ->
                val limitRaw = call.request.queryParameters["limit"]
                val offsetRaw = call.request.queryParameters["offset"]
                val limit = limitRaw?.toIntOrNull()
                val offset = offsetRaw?.toIntOrNull()
                val lim = limit ?: 20
                val off = offset ?: 0
                val malformed = (limitRaw != null && limit == null) || (offsetRaw != null && offset == null)
                if (malformed || (limitRaw != null && lim !in 1..100) || (offsetRaw != null && off < 0)) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..100, offset must be an integer >= 0"))
                    return@withUser
                }
                val list = rides.forDriver(driver.id, lim, off)
                call.respond(HttpStatusCode.OK, DriverRideListDto(list.map { it.toDriverDto() }, lim, off))
            }
        }
        get("/rides/history") {
            // P9-5 filterable driver history (same filters as the rider history).
            call.withUser(service) { driver ->
                val limitRaw = call.request.queryParameters["limit"]
                val offsetRaw = call.request.queryParameters["offset"]
                val limit = limitRaw?.toIntOrNull() ?: 20
                val offset = offsetRaw?.toIntOrNull() ?: 0
                if ((limitRaw != null && limitRaw.toIntOrNull() == null) ||
                    (offsetRaw != null && offsetRaw.toIntOrNull() == null) ||
                    limit !in 1..100 || offset < 0
                ) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_pagination", "limit must be an integer in 1..100, offset must be an integer >= 0"))
                    return@withUser
                }
                val statusRaw = call.request.queryParameters["status"]
                if (statusRaw != null && RideStatus.entries.none { it.name == statusRaw }) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_status", "Unknown ride status: $statusRaw"))
                    return@withUser
                }
                val typeRaw = call.request.queryParameters["type"]?.trim()?.takeIf { it.isNotEmpty() }
                if (typeRaw != null && typeRaw.length > 32) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_type", "type must be at most 32 characters"))
                    return@withUser
                }
                val fromRaw = call.request.queryParameters["from"]
                val toRaw = call.request.queryParameters["to"]
                val from = fromRaw?.toLongOrNull()
                val to = toRaw?.toLongOrNull()
                if ((fromRaw != null && from == null) || (toRaw != null && to == null) ||
                    (from != null && from < 0) || (to != null && to < 0)
                ) {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_date_range", "from/to must be non-negative epoch seconds"))
                    return@withUser
                }
                val rows = store.history(
                    RideStore.HistoryScope.DRIVER, driver.id,
                    statusRaw?.let { RideStatus.valueOf(it) }, typeRaw, from, to, limit, offset,
                )
                call.respond(HttpStatusCode.OK, DriverRideListDto(rows.map { it.toDriverDto() }, limit, offset))
            }
        }
    }
    post("/v1/rides/{id}/accept") {
        call.withUser(service) { driver ->
            actionResult(call, rides.accept(driver, call.parameters["id"] ?: ""))
        }
    }
    post("/v1/rides/{id}/arrive") {
        call.withUser(service) { driver ->
            actionResult(call, rides.driverAction(driver, call.parameters["id"] ?: "", RideStatus.ARRIVED))
        }
    }
    post("/v1/rides/{id}/start") {
        call.withUser(service) { driver ->
            // P8-5c: the body is OPTIONAL {"pin": "123456"} (a legacy no-body start
            // still parses - the SERVICE decides whether this ride requires the pin;
            // 400 pin_required / 403 pin_invalid are the documented refusals).
            when (val body = call.decodeStartBody()) {
                is DriverRoutesStartBody.Bad -> {
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", body.message))
                }
                is DriverRoutesStartBody.Pin ->
                    actionResult(call, rides.driverAction(driver, call.parameters["id"] ?: "", RideStatus.IN_PROGRESS, body.pin))
                DriverRoutesStartBody.Empty ->
                    actionResult(call, rides.driverAction(driver, call.parameters["id"] ?: "", RideStatus.IN_PROGRESS))
            }
        }
    }
    post("/v1/rides/{id}/complete") {
        call.withUser(service) { driver ->
            actionResult(call, rides.driverAction(driver, call.parameters["id"] ?: "", RideStatus.COMPLETED))
        }
    }
    // P8-5c: driver position ping mid-trip -> server-side route-deviation check.
    post("/v1/driver/rides/{id}/position") {
        call.withUser(service) { driver ->
            val id = call.parameters["id"] ?: ""
            when (val body = call.decodePositionBody()) {
                is DriverPositionBody.Bad ->
                    call.respond(HttpStatusCode.BadRequest, err("invalid_body", body.message))
                is DriverPositionBody.Ok -> when (val r = rides.checkDeviation(driver, id, body.lat, body.lon)) {
                    is RideService.DeviationResult.Error ->
                        call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Position refused: ${r.code}"))
                    is RideService.DeviationResult.Checked -> call.respond(
                        HttpStatusCode.OK,
                        DriverPositionDto(deviation = r.deviating, distanceKm = r.distanceKm, thresholdKm = r.thresholdKm),
                    )
                }
            }
        }
    }
}

/** P8-5c position-ping body shapes. */
private sealed class DriverPositionBody {
    data class Ok(val lat: Double, val lon: Double) : DriverPositionBody()
    data class Bad(val message: String) : DriverPositionBody()
}

private suspend fun io.ktor.server.application.ApplicationCall.decodePositionBody(): DriverPositionBody {
    val raw = receiveText()
    if (raw.isBlank()) return DriverPositionBody.Bad("position body must be a JSON object with lat and lon")
    val obj = try {
        Json.parseToJsonElement(raw)
    } catch (_: Exception) {
        return DriverPositionBody.Bad("position body must be a JSON object with lat and lon")
    }
    if (obj !is JsonObject) return DriverPositionBody.Bad("position body must be a JSON object with lat and lon")
    val lat = (obj["lat"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
        ?: return DriverPositionBody.Bad("lat is required and must be a number")
    val lon = (obj["lon"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
        ?: return DriverPositionBody.Bad("lon is required and must be a number")
    return DriverPositionBody.Ok(lat, lon)
}

@Serializable
data class DriverPositionDto(
    /** True when the reported position is beyond the corridor threshold (alert state). */
    val deviation: Boolean,
    /** Perpendicular distance from the pickup->dropoff corridor line, km (2-decimal). */
    val distanceKm: Double,
    val thresholdKm: Double,
)
