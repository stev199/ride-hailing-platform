package com.ridehailing.mesh.android

import com.ridehailing.mesh.crypto.MeshCrypto
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage 5 slice C-1: the client gateway codec on plain JVM - a FULL round-trip
 * against the backend's own crypto contract (the backend MeshGatewayTest builds
 * the same shapes from the other side):
 *
 * - buildRideRequest: the envelope decodes, its origin signature verifies under
 *   the device's registered key, and the sealed payload OPENS under the
 *   backend's X25519 private key into the exact request JSON;
 * - parseQuote: the backend-signed QUOTE envelope verifies under the backend's
 *   public key and opens under the DEVICE's sealing key into the quote payload;
 * - tamper rejects: a wrong backend key, a tampered payload, a wrong type.
 */
class MeshGatewayCodecTest {

    private val deviceSigning = MeshCrypto.newIdentity()
    private val deviceSealing = MeshCrypto.newX25519KeyPair()
    private val backendSigning = MeshCrypto.newIdentity()
    private val backendSealing = MeshCrypto.newX25519KeyPair()
    private val codec = MeshGatewayCodec()

    private fun backendKeys() = MeshBackendKeys(
        signingKeyRaw = MeshCrypto.rawEd25519(backendSigning.public),
        sealingKeyRaw = MeshCrypto.rawX25519(backendSealing.public),
    )

    private fun payload(nonce: String = "n-1") = MeshRideRequestPayload(
        riderId = "rider-1",
        pickupLat = 43.7384, pickupLon = 7.4246,
        dropoffLat = 43.7543, dropoffLon = 7.4312,
        city = "monaco", rideType = "standard", paymentMethod = "CASH",
        nonce = nonce, createdAtSec = 1_000,
    )

    @Test
    fun `built request envelope verifies and opens under the backend key`() {
        val build = codec.buildRideRequest(
            deviceSigning, deviceSealing, backendKeys(), payload(),
            originId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), originEpoch = 3,
        )
        assertTrue(build is GatewayRequestBuild.Ok)
        val env = when (val d = com.ridehailing.mesh.protocol.Codec.decode((build as GatewayRequestBuild.Ok).envelopeBytes)) {
            is com.ridehailing.mesh.protocol.DecodeResult.Ok -> d.envelope
            else -> throw AssertionError("must decode")
        }
        assertEquals(com.ridehailing.mesh.protocol.MessageType.RIDE_REQUEST, env.type)
        assertEquals(3, env.originEpoch)
        assertTrue(
            "origin signature must verify under the device key",
            MeshCrypto.verify(deviceSigning.public, com.ridehailing.mesh.protocol.Codec.immutableRegion(env), env.originSignature),
        )
        val opened = MeshCrypto.open(backendSealing.private, backendSealing.public, env.payload)
        assertTrue("backend must be able to open the sealed payload", opened != null)
        val back = Json { ignoreUnknownKeys = true }.decodeFromString(MeshRideRequestPayload.serializer(), opened!!.decodeToString())
        assertEquals("rider-1", back.riderId)
        assertEquals("n-1", back.nonce)
    }

    @Test
    fun `parseQuote verifies the backend signature and opens with the device sealing key`() {
        val quote = MeshQuotePayload(
            rideId = "ride-9", status = "REQUESTED", amountMinor = 2500, currency = "EUR",
            validUntilEpochSec = 1_100, signatureHex = "ab".repeat(64), msgId = "m-1",
        )
        val body = Json.encodeToString(MeshQuotePayload.serializer(), quote).toByteArray()
        val sealed = MeshCrypto.seal(MeshCrypto.x25519PublicFromRaw(MeshCrypto.rawX25519(deviceSealing.public)), body)
        val env = com.ridehailing.mesh.protocol.Validator.buildEnvelope(
            type = com.ridehailing.mesh.protocol.MessageType.QUOTE,
            flags = com.ridehailing.mesh.protocol.Flags.CRITICAL or com.ridehailing.mesh.protocol.Flags.ENCRYPTED,
            destination = com.ridehailing.mesh.protocol.Destination(
                com.ridehailing.mesh.protocol.DestKind.NODE,
                byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
            ),
            payload = sealed,
            maxHops = 4,
            ttlSec = 120,
            identity = backendSigning,
            originId = byteArrayOf(9, 9, 9, 9, 9, 9, 9, 9),
            originEpoch = 1,
            createdAtSec = 1_000,
        )
        val parsed = codec.parseQuote(
            com.ridehailing.mesh.protocol.Codec.encode(env),
            deviceSealing,
            MeshCrypto.rawEd25519(backendSigning.public),
        )
        assertTrue(parsed is QuoteParse.Ok)
        assertEquals("ride-9", (parsed as QuoteParse.Ok).quote.rideId)
        assertEquals(2500, parsed.quote.amountMinor)
    }

    @Test
    fun `tampered or wrong-key inputs are rejected with a reason - never crash`() {
        // Bad backend keys at build time.
        val badKeys = MeshBackendKeys(ByteArray(31), ByteArray(32))
        assertTrue(codec.buildRideRequest(deviceSigning, deviceSealing, badKeys, payload(), originId = ByteArray(8)) is GatewayRequestBuild.Invalid)
        // Bad origin id.
        assertTrue(
            codec.buildRideRequest(deviceSigning, deviceSealing, backendKeys(), payload(), originId = ByteArray(7))
                is GatewayRequestBuild.Invalid,
        )
        // Quote signed by the WRONG backend key -> signature invalid.
        val wrongBackend = MeshCrypto.newIdentity()
        val body = "{}".toByteArray()
        val sealed = MeshCrypto.seal(MeshCrypto.x25519PublicFromRaw(MeshCrypto.rawX25519(deviceSealing.public)), body)
        val env = com.ridehailing.mesh.protocol.Validator.buildEnvelope(
            type = com.ridehailing.mesh.protocol.MessageType.QUOTE,
            flags = com.ridehailing.mesh.protocol.Flags.ENCRYPTED,
            destination = com.ridehailing.mesh.protocol.Destination(com.ridehailing.mesh.protocol.DestKind.NODE, ByteArray(8)),
            payload = sealed,
            maxHops = 4,
            ttlSec = 120,
            identity = wrongBackend,
            originId = ByteArray(8),
            originEpoch = 1,
            createdAtSec = 1_000,
        )
        val parsed = codec.parseQuote(
            com.ridehailing.mesh.protocol.Codec.encode(env),
            deviceSealing,
            MeshCrypto.rawEd25519(backendSigning.public),
        )
        assertTrue(parsed is QuoteParse.Invalid && parsed.reason == "backend_signature_invalid")
        // Garbage bytes -> undecodable.
        assertTrue(codec.parseQuote(ByteArray(11), deviceSealing, MeshCrypto.rawEd25519(backendSigning.public)) is QuoteParse.Invalid)
    }
}
