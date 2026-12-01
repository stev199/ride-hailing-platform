package com.ridehailing.mesh.android

import com.ridehailing.mesh.crypto.MeshCrypto
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.DestKind
import com.ridehailing.mesh.protocol.Destination
import com.ridehailing.mesh.protocol.Flags
import com.ridehailing.mesh.protocol.MessageType
import com.ridehailing.mesh.protocol.Validator
import java.security.KeyPair
import java.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Stage 5 slice C-1 (client gateway glue): the PURE halves of the rider's
 * gateway path. The rider:
 * 1. builds the inner [MeshRideRequestPayload] and SEALS it to the backend's
 *    X25519 key (fetched from /v1/mesh/keys/backend or the config bundle);
 * 2. builds the RIDE_REQUEST envelope with mesh-core (origin-signed Ed25519
 *    with the DEVICE's mesh identity - the key the rider registered at
 *    POST /v1/mesh/keys while online);
 * 3. the HTTP leg POSTs {gatewayId, envelope} to /v1/mesh/gateway (core-data
 *    owns the wire - MeshGatewayRepository);
 * 4. the response QUOTE envelope is verified under the BACKEND signing key,
 *    seal-opened under the DEVICE's X25519 key, and parsed into a
 *    [MeshQuotePayload] for [MeshRideSource.onQuoteReceived].
 *
 * The gateway sees opaque bytes only (gateway opacity by construction, D60).
 * Driver blindness: nothing here carries an origin marker - the request rides
 * the same backend service as the online path.
 */

@Serializable
data class MeshRideRequestPayload(
    val riderId: String,
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val city: String,
    val rideType: String,
    val paymentMethod: String,
    val note: String? = null,
    val pickupName: String? = null,
    val dropoffName: String? = null,
    val nonce: String,
    val createdAtSec: Long,
)

@Serializable
data class MeshQuotePayload(
    val rideId: String,
    val status: String,
    val amountMinor: Long,
    val currency: String,
    val validUntilEpochSec: Long,
    val signatureHex: String,
    val msgId: String,
)

/** The backend's mesh public keys (hex) - GET /v1/mesh/keys/backend shape. */
data class MeshBackendKeys(
    val signingKeyRaw: ByteArray,
    val sealingKeyRaw: ByteArray,
)

sealed class GatewayRequestBuild {
    /** The envelope bytes for the gateway POST. */
    data class Ok(val envelopeBytes: ByteArray, val msgIdHex: String) : GatewayRequestBuild()
    data class Invalid(val reason: String) : GatewayRequestBuild()
}

sealed class QuoteParse {
    data class Ok(val quote: MeshQuotePayload) : QuoteParse()
    data class Invalid(val reason: String) : QuoteParse()
}

class MeshGatewayCodec(
    private val clock: Clock = Clock.systemUTC(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) {

    /** Step 1-2: seal the request to the backend key, origin-sign the envelope. */
    fun buildRideRequest(
        deviceSigning: KeyPair,
        deviceSealing: KeyPair,
        backend: MeshBackendKeys,
        payload: MeshRideRequestPayload,
        /** The device's CURRENT rotating origin id (MeshOriginKeyStore, 8B). */
        originId: ByteArray,
        originEpoch: Int = 1,
        maxHops: Int = 4,
        ttlSec: Int = 120,
    ): GatewayRequestBuild {
        if (backend.signingKeyRaw.size != 32 || backend.sealingKeyRaw.size != 32) {
            return GatewayRequestBuild.Invalid("bad_backend_keys")
        }
        if (originId.size != 8) return GatewayRequestBuild.Invalid("bad_origin_id")
        val body = runCatching {
            json.encodeToString(MeshRideRequestPayload.serializer(), payload).toByteArray()
        }.getOrNull() ?: return GatewayRequestBuild.Invalid("unencodable_request")
        val sealed = runCatching {
            MeshCrypto.seal(MeshCrypto.x25519PublicFromRaw(backend.sealingKeyRaw), body)
        }.getOrNull() ?: return GatewayRequestBuild.Invalid("seal_failed")
        val env = Validator.buildEnvelope(
            type = MessageType.RIDE_REQUEST,
            flags = Flags.ENCRYPTED,
            destination = Destination(DestKind.GATEWAY_ANY),
            payload = sealed,
            maxHops = maxHops,
            ttlSec = ttlSec,
            identity = deviceSigning,
            originId = originId.copyOf(),
            originEpoch = originEpoch,
            createdAtSec = clock.instant().epochSecond.toInt(),
        )
        val bytes = Codec.encode(env)
        return GatewayRequestBuild.Ok(bytes, env.msgId.toHexCompact())
    }

    /**
     * Step 4: verify the QUOTE envelope under the backend's signing key, open
     * the payload under the DEVICE's X25519 key, parse the quote.
     */
    fun parseQuote(
        quoteEnvelopeBytes: ByteArray,
        deviceSealing: KeyPair,
        backendSigningKeyRaw: ByteArray,
    ): QuoteParse {
        val env = when (val decoded = Codec.decode(quoteEnvelopeBytes)) {
            is DecodeResult.Ok -> decoded.envelope
            else -> return QuoteParse.Invalid("undecodable_quote")
        }
        if (env.type != MessageType.QUOTE) return QuoteParse.Invalid("not_a_quote")
        val backendPub = runCatching { MeshCrypto.ed25519PublicKeyFromRaw(backendSigningKeyRaw) }.getOrNull()
            ?: return QuoteParse.Invalid("bad_backend_key")
        val signatureOk = runCatching {
            MeshCrypto.verify(backendPub, Codec.immutableRegion(env), env.originSignature)
        }.getOrDefault(false)
        if (!signatureOk) return QuoteParse.Invalid("backend_signature_invalid")
        val opened = runCatching {
            MeshCrypto.open(deviceSealing.private, deviceSealing.public, env.payload)
        }.getOrNull() ?: return QuoteParse.Invalid("quote_unopenable")
        val quote = runCatching { json.decodeFromString(MeshQuotePayload.serializer(), opened.decodeToString()) }
            .getOrNull() ?: return QuoteParse.Invalid("quote_malformed")
        return QuoteParse.Ok(quote)
    }
}

fun ByteArray.toHexCompact(): String = joinToString("") { "%02x".format(it) }
