package com.ridehailing.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable

/**
 * Stage 5 slice C-1 (client gateway glue, HTTP leg): the rider's gateway
 * client against POST /v1/mesh/gateway (mesh-core GatewayLink contract) and
 * GET /v1/mesh/keys/backend. The ENVELOPE bytes are opaque here - building,
 * sealing and signing happen in mesh-android's MeshGatewayCodec; parsing the
 * response QUOTE back happens there too (MeshGatewayCodec.parseQuote). This
 * repository is the HTTPS leg only: no origin header, no gateway-side
 * decryption, gateway opacity by construction (D60).
 */

@Serializable
data class MeshGatewayForwardRequest(
    /** 8-byte hex gateway identity (accounting only). */
    val gatewayId: String,
    /** base64 of the full mesh envelope bytes, forwarded opaquely. */
    val envelope: String,
)

@Serializable
data class MeshGatewayForwardResponse(
    val status: String,
    /** base64 QUOTE envelope bytes to feed MeshGatewayCodec.parseQuote (ok only). */
    val quote: String? = null,
    /** Rejection reason verbatim (rejected only). */
    val error: String? = null,
)

@Serializable
data class MeshKeyRegisterRequestDto(
    val signingKey: String,
    val sealingKey: String,
    val epoch: Int,
)

@Serializable
data class MeshBackendKeysDto(
    /** Backend Ed25519 public key, raw 32-byte hex. */
    val signingKey: String,
    /** Backend X25519 public key, raw 32-byte hex. */
    val sealingKey: String,
)

sealed class MeshGatewayResult {
    /** status=ok with a QUOTE envelope to verify/open/parse. */
    data class Quote(val envelopeBase64: String) : MeshGatewayResult()
    /** status=ok without a quote (accepted, nothing to return). */
    data object Accepted : MeshGatewayResult()
    /** 422 rejected - the reason is the backend's verbatim code. */
    data class Rejected(val reason: String) : MeshGatewayResult()
}

@javax.inject.Singleton
class MeshGatewayRepository @javax.inject.Inject constructor(
    @ApiClient private val client: HttpClient,
) {

    /** GET /v1/mesh/keys/backend - the apps need it to seal/verify. */
    suspend fun backendKeys(): MeshBackendKeysDto = client.getTyped("/v1/mesh/keys/backend")

    /**
     * POST /v1/mesh/keys - register/rotate the device's mesh origin keys while
     * ONLINE (the mesh path verifies against them later). JWT-authenticated;
     * 400 invalid_key verbatim. Idempotent upsert per (owner, epoch) server-side.
     */
    suspend fun registerOriginKeys(
        bearer: String,
        signingKeyHex: String,
        sealingKeyHex: String,
        epoch: Int,
    ) {
        client.post("/v1/mesh/keys") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer $bearer")
            setBody(MeshKeyRegisterRequestDto(signingKeyHex, sealingKeyHex, epoch))
        }.let { response ->
            if (!response.status.isSuccess()) throw ApiRequestException(apiErrorFrom(response))
        }
    }

    /**
     * POST /v1/mesh/gateway. 200 -> Quote/Accepted; 422 -> Rejected(reason -
     * the body is MeshGatewayResponse{status,error}, NOT the Error{code,message}
     * schema, so this endpoint maps its own body instead of postTyped); any
     * other non-2xx -> typed ApiError exception (the standard mapping).
     */
    suspend fun forward(gatewayId: ByteArray, envelopeBytes: ByteArray): MeshGatewayResult {
        val response = client.post("/v1/mesh/gateway") {
            contentType(ContentType.Application.Json)
            setBody(
                MeshGatewayForwardRequest(
                    gatewayId = gatewayId.toHex(),
                    envelope = java.util.Base64.getEncoder().encodeToString(envelopeBytes),
                ),
            )
        }
        val status: HttpStatusCode = response.status
        if (status == HttpStatusCode.UnprocessableEntity) {
            val body = runCatching { response.body<MeshGatewayForwardResponse>() }.getOrNull()
            return MeshGatewayResult.Rejected(body?.error ?: "rejected")
        }
        if (!status.isSuccess()) throw ApiRequestException(apiErrorFrom(response))
        val body = response.body<MeshGatewayForwardResponse>()
        return when {
            body.status == "ok" && body.quote != null -> MeshGatewayResult.Quote(body.quote)
            body.status == "ok" -> MeshGatewayResult.Accepted
            else -> MeshGatewayResult.Rejected(body.error ?: "rejected")
        }
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
