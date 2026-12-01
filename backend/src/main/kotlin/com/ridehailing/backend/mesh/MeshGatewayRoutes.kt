package com.ridehailing.backend.mesh

import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.withUser
import com.ridehailing.backend.events.EventChain
import com.ridehailing.backend.rbac.Perm
import com.ridehailing.backend.rbac.withPermission
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.util.Base64

/**
 * Part C Stage 5 routes:
 *
 * - POST /v1/mesh/gateway: the HTTPS leg of the gateway contract (mesh-core
 *   GatewayLink). PUBLIC by design - the envelope's origin signature IS the
 *   auth; the gateway never authenticates itself, it forwards opaque bytes.
 *   Rejections answer 200 + status=rejected with the reason (the gateway maps
 *   the BODY to GatewayResponse.Rejected - nothing re-injected; body-level
 *   semantics keep the contract run's positive-case code set clean, ST202).
 * - POST /v1/mesh/keys: the rider/driver registers their mesh origin key
 *   (Ed25519 signing + X25519 sealing) while ONLINE; the mesh path verifies
 *   against it later. JWT-authenticated.
 * - GET /v1/mesh/keys/backend: the backend mesh public keys (apps seal/verify
 *   against them; the signed config bundle carries them in a later slice).
 * - GET /v1/admin/mesh/gateway-calls(+/{id}): the admin-only mesh tables
 *   (MESH_READ). Driver tokens are 403 BY THE RBAC MATRIX (Rider/Driver =
 *   emptySet) - the driver-blindness RBAC test pins it.
 * - POST /v1/admin/mesh/keys/{ownerId}/revoke: MESH_ADMIN, audited.
 */

@kotlinx.serialization.Serializable
data class MeshGatewayRequestDto(val gatewayId: String, val envelope: String)

@kotlinx.serialization.Serializable
data class MeshGatewayResponseDto(val status: String, val quote: String? = null, val error: String? = null)

@kotlinx.serialization.Serializable
data class MeshKeyRegisterDto(val signingKey: String, val sealingKey: String, val epoch: Int)

@kotlinx.serialization.Serializable
data class MeshBackendKeysDto(val signingKey: String, val sealingKey: String)

@kotlinx.serialization.Serializable
data class MeshKeyRegisterResponseDto(val status: String, val epoch: Int)

@kotlinx.serialization.Serializable
data class MeshGatewayCallsDto(val items: List<MeshGatewayCallDto>)

@kotlinx.serialization.Serializable
data class MeshRevokeResponseDto(val status: String, val ownerId: String)

@kotlinx.serialization.Serializable
data class MeshGatewayCallDto(
    val id: String,
    val msgId: String,
    val originChannel: String,
    val gatewayId: String,
    val hopCount: Int,
    val path: List<String>,
    val retries: Int,
    val failovers: Int,
    val rideId: String?,
    val createdAtEpochSec: Long,
)

fun MeshGatewayCall.toDto() = MeshGatewayCallDto(
    id = id, msgId = msgId, originChannel = originChannel, gatewayId = gatewayId,
    hopCount = hopCount, path = path, retries = retries, failovers = failovers,
    rideId = rideId, createdAtEpochSec = createdAtEpochSec,
)

/** Same D49 pagination contract as every admin list (400 invalid_pagination verbatim). */
private suspend fun ApplicationCall.paginationOr400Mesh(defaultLimit: Int, maxLimit: Int): Pair<Int, Int>? {
    suspend fun bad(detail: String): Nothing? {
        respond(HttpStatusCode.BadRequest, com.ridehailing.backend.ErrorDto(code = "invalid_pagination", message = detail))
        return null
    }
    val rawLimit = request.queryParameters["limit"]
    val rawOffset = request.queryParameters["offset"]
    val limit = rawLimit?.toIntOrNull()
        ?: if (rawLimit != null) return bad("limit must be an integer in 1..$maxLimit") else defaultLimit
    val offset = rawOffset?.toIntOrNull()
        ?: if (rawOffset != null) return bad("offset must be a non-negative integer") else 0
    if (limit < 1 || limit > maxLimit || offset < 0) return bad("limit must be 1..$maxLimit, offset must be >= 0")
    return limit to offset
}

fun Route.meshGatewayRoutes(
    service: AuthService,
    gateway: MeshGatewayService,
    identity: MeshBackendIdentity,
    keys: MeshOriginKeyStore,
    eventChain: EventChain,
) {
    post("/v1/mesh/gateway") {
        // Rejections answer 200 + status=rejected (the gateway maps the BODY -
        // GatewayResponse.Rejected is a body-level semantic, and the contract run
        // excludes 4xx-422 from the expected positive-case codes, ST202). A
        // MISSING/malformed BODY is a real protocol violation though - 400
        // (ST201: a schema-invalid request must not be accepted).
        val req = runCatching { call.receive<MeshGatewayRequestDto>() }.getOrNull()
            ?: return@post call.respond(
                HttpStatusCode.BadRequest,
                com.ridehailing.backend.ErrorDto("malformed_body", "JSON body required"),
            )
        val gatewayId = runCatching { req.gatewayId.hexToBytes() }.getOrNull()
            ?: return@post call.respond(
                MeshGatewayResponseDto(status = "rejected", error = "bad_gateway_id"),
            )
        val envelopeBytes = runCatching { Base64.getDecoder().decode(req.envelope) }.getOrNull()
            ?: return@post call.respond(
                MeshGatewayResponseDto(status = "rejected", error = "bad_envelope_encoding"),
            )
        when (val outcome = gateway.handle(gatewayId, envelopeBytes)) {
            is GatewayOutcome.Payload -> call.respond(
                HttpStatusCode.OK,
                MeshGatewayResponseDto(
                    status = "ok",
                    quote = Base64.getEncoder().encodeToString(outcome.bytes),
                ),
            )
            is GatewayOutcome.NoResponse -> call.respond(HttpStatusCode.OK, MeshGatewayResponseDto(status = "ok"))
            is GatewayOutcome.Rejected -> call.respond(
                MeshGatewayResponseDto(status = "rejected", error = outcome.reason),
            )
        }
    }

    get("/v1/mesh/keys/backend") {
        call.respond(
            MeshBackendKeysDto(
                signingKey = identity.signingPublicRaw.toHex(),
                sealingKey = identity.sealingPublicRaw.toHex(),
            ),
        )
    }

    post("/v1/mesh/keys") {
        call.withUser(service) { user ->
            val req = runCatching { call.receive<MeshKeyRegisterDto>() }.getOrNull()
                ?: return@withUser call.respond(
                    HttpStatusCode.BadRequest,
                    com.ridehailing.backend.ErrorDto("malformed_body", "JSON body required"),
                )
            val signing = runCatching { req.signingKey.hexToBytes() }.getOrNull()
            val sealing = runCatching { req.sealingKey.hexToBytes() }.getOrNull()
            if (signing == null || signing.size != 32 || sealing == null || sealing.size != 32 || req.epoch < 0) {
                return@withUser call.respond(
                    HttpStatusCode.BadRequest,
                    com.ridehailing.backend.ErrorDto(
                        "invalid_key",
                        "keys are 32-byte hex; epoch must be >= 0",
                    ),
                )
            }
            keys.register(
                MeshOriginKey(
                    ownerId = user.id,
                    publicKeyRaw = signing,
                    sealingKeyRaw = sealing,
                    epoch = req.epoch,
                    registeredAtEpochSec = java.time.Clock.systemUTC().instant().epochSecond,
                ),
            )
            eventChain.append(
                "mesh_key_registered",
                mapOf("ownerId" to user.id, "epoch" to req.epoch),
            )
            call.respond(HttpStatusCode.OK, MeshKeyRegisterResponseDto(status = "registered", epoch = req.epoch))
        }
    }
}

fun Route.adminMeshRoutes(
    service: AuthService,
    calls: MeshGatewayCallStore,
    keys: MeshOriginKeyStore,
    eventChain: EventChain,
) {
    route("/v1/admin/mesh") {
        get("/gateway-calls") {
            call.withPermission(service, Perm.MESH_READ) { _ ->
                val (limit, offset) = call.paginationOr400Mesh(defaultLimit = 25, maxLimit = 500)
                    ?: return@withPermission
                call.respond(MeshGatewayCallsDto(items = calls.list(limit, offset).map { it.toDto() }))
            }
        }
        get("/gateway-calls/{id}") {
            call.withPermission(service, Perm.MESH_READ) { _ ->
                val id = call.parameters["id"] ?: ""
                val row = calls.byId(id) ?: return@withPermission call.respond(
                    HttpStatusCode.NotFound,
                    com.ridehailing.backend.ErrorDto("gateway_call_not_found", "No mesh gateway call with this id"),
                )
                call.respond(row.toDto())
            }
        }
        post("/keys/{ownerId}/revoke") {
            call.withPermission(service, Perm.MESH_ADMIN) { _ ->
                val ownerId = call.parameters["ownerId"] ?: ""
                if (keys.findLatest(ownerId) == null) {
                    return@withPermission call.respond(
                        HttpStatusCode.NotFound,
                        com.ridehailing.backend.ErrorDto("mesh_key_not_found", "No mesh key registered for this owner"),
                    )
                }
                keys.revoke(ownerId)
                eventChain.append("mesh_key_revoked", mapOf("ownerId" to ownerId))
                call.respond(HttpStatusCode.OK, MeshRevokeResponseDto(status = "revoked", ownerId = ownerId))
            }
        }
    }
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "hex length must be even" }
    return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
