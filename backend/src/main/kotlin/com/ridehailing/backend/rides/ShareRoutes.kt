package com.ridehailing.backend.rides

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.withUser
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

/**
 * P8-5c trip-share routes:
 * - POST /v1/rides/{id}/share - participant-only mint (403 not_your_ride, 404
 *   unknown); idempotent (the same token comes back). 201 with {shareToken}.
 * - GET /v1/share/{token} - PUBLIC (no auth; the link is the credential):
 *   PII-free snapshot {status, city, rideType, pickupName?, dropoffName?,
 *   createdAt/updatedAt}. 404 share_not_found for an unknown token (no
 *   enumeration signal beyond that; the token is 128-bit opaque).
 *
 * The snapshot NEVER carries ids/coords/note/money (ShareService KDoc; pinned
 * by the PII-absence assertions in ShareRoutesTest).
 */
private fun err(code: String, message: String) = ErrorDto(code = code, message = message)

@Serializable
data class ShareMintedDto(val rideId: String, val shareToken: String)

@Serializable
data class SharedTripDto(
    val status: String,
    val city: String,
    val rideType: String,
    val pickupName: String?,
    val dropoffName: String?,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
)

private fun ShareService.SharedTrip.toDto() = SharedTripDto(
    status = status, city = city, rideType = rideType,
    pickupName = pickupName, dropoffName = dropoffName,
    createdAtEpochSec = createdAtEpochSec, updatedAtEpochSec = updatedAtEpochSec,
)

fun Route.shareRoutes(service: AuthService, share: ShareService) {
    post("/v1/rides/{id}/share") {
        call.withUser(service) { user ->
            val id = call.parameters["id"] ?: ""
            when (val r = share.mintShare(user, id)) {
                is ShareService.MintResult.Minted ->
                    call.respond(HttpStatusCode.Created, ShareMintedDto(rideId = id, shareToken = r.token))
                is ShareService.MintResult.Error ->
                    call.respond(HttpStatusCode.fromValue(r.status), err(r.code, "Share refused: ${r.code}"))
            }
        }
    }
    get("/v1/share/{token}") {
        val token = call.parameters["token"] ?: ""
        val snapshot = share.snapshot(token)
        if (snapshot == null) {
            call.respond(HttpStatusCode.NotFound, err("share_not_found", "No such shared trip"))
        } else {
            call.respond(HttpStatusCode.OK, snapshot.toDto())
        }
    }
}
