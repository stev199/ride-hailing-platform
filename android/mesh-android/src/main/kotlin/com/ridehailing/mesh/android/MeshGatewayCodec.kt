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

/** The sealed QUOTE_ACCEPT payload (device -> backend, GATE 5 accept leg). */
@Serializable
data class MeshQuoteAcceptPayload(
    val riderId: String,
    val rideId: String,
    val nonce: String,
    val createdAtSec: Long,
)

/**
 * The sealed TRIP_UPDATE return payload (backend -> device after the accept:
 * the backend echoes the accept with a "trip-update-" nonce - the ride is
 * CONFIRMED and dispatch has it).
 */
@Serializable
data class MeshTripUpdatePayload(
    val riderId: String,
    val rideId: String,
    val nonce: String,
    val createdAtSec: Long,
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

sealed class TripUpdateParse {
    data class Ok(val update: MeshTripUpdatePayload) : TripUpdateParse()
    data class Invalid(val reason: String) : TripUpdateParse()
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

    /**
     * GATE 5 accept leg: seal the QUOTE_ACCEPT payload to the backend's X25519
     * key and origin-sign the QUOTE_ACCEPT envelope (CRITICAL + ENCRYPTED - the
     * accept mutates trip state, the same flags the backend's TRIP_UPDATE echo
     * carries). The ride id comes from the parsed QUOTE; the request rides the
     * SAME trust chain as the RIDE_REQUEST (registered key, epoch, replay).
     */
    fun buildQuoteAccept(
        deviceSigning: KeyPair,
        deviceSealing: KeyPair,
        backend: MeshBackendKeys,
        payload: MeshQuoteAcceptPayload,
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
            json.encodeToString(MeshQuoteAcceptPayload.serializer(), payload).toByteArray()
        }.getOrNull() ?: return GatewayRequestBuild.Invalid("unencodable_accept")
        val sealed = runCatching {
            MeshCrypto.seal(MeshCrypto.x25519PublicFromRaw(backend.sealingKeyRaw), body)
        }.getOrNull() ?: return GatewayRequestBuild.Invalid("seal_failed")
        val env = Validator.buildEnvelope(
            type = MessageType.QUOTE_ACCEPT,
            flags = Flags.ENCRYPTED or Flags.CRITICAL,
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
     * GATE 5 accept leg step 2: the TRIP_UPDATE envelope the backend answers
     * with - verified under the backend's signing key, opened under the
     * DEVICE's X25519 key, parsed into the confirmed-ride payload.
     */
    fun parseTripUpdate(
        tripUpdateEnvelopeBytes: ByteArray,
        deviceSealing: KeyPair,
        backendSigningKeyRaw: ByteArray,
    ): TripUpdateParse {
        val env = when (val decoded = Codec.decode(tripUpdateEnvelopeBytes)) {
            is DecodeResult.Ok -> decoded.envelope
            else -> return TripUpdateParse.Invalid("undecodable_trip_update")
        }
        if (env.type != MessageType.TRIP_UPDATE) return TripUpdateParse.Invalid("not_a_trip_update")
        val backendPub = runCatching { MeshCrypto.ed25519PublicKeyFromRaw(backendSigningKeyRaw) }.getOrNull()
            ?: return TripUpdateParse.Invalid("bad_backend_key")
        val signatureOk = runCatching {
            MeshCrypto.verify(backendPub, Codec.immutableRegion(env), env.originSignature)
        }.getOrDefault(false)
        if (!signatureOk) return TripUpdateParse.Invalid("backend_signature_invalid")
        val opened = runCatching {
            MeshCrypto.open(deviceSealing.private, deviceSealing.public, env.payload)
        }.getOrNull() ?: return TripUpdateParse.Invalid("trip_update_unopenable")
        val update = runCatching { json.decodeFromString(MeshTripUpdatePayload.serializer(), opened.decodeToString()) }
            .getOrNull() ?: return TripUpdateParse.Invalid("trip_update_malformed")
        return TripUpdateParse.Ok(update)
    }
}

fun ByteArray.toHexCompact(): String = joinToString("") { "%02x".format(it) }
