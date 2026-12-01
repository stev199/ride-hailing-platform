package com.ridehailing.backend.mesh

import com.ridehailing.backend.AuthGraph
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.module
import com.ridehailing.mesh.crypto.MeshCrypto
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.DestKind
import com.ridehailing.mesh.protocol.Destination
import com.ridehailing.mesh.protocol.Flags
import com.ridehailing.mesh.protocol.MessageType
import com.ridehailing.mesh.protocol.Validator
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.time.Clock
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Part C Stage 5: the backend mesh-gateway end-to-end over the REAL routes.
 * The rider registers their mesh keys (POST /v1/mesh/keys), builds a REAL
 * RIDE_REQUEST envelope with mesh-core (origin-signed Ed25519, payload sealed
 * to the backend X25519 key fetched from /v1/mesh/keys/backend), and the
 * gateway posts it (POST /v1/mesh/gateway). Asserts:
 *
 * - the happy path creates a NORMAL ride through the same internal service
 *   (the ride exists in the rider's own history) and returns a QUOTE envelope
 *   whose signature verifies under the backend's key and whose payload opens
 *   under the rider's sealing key with the validity window intact;
 * - the admin-only mesh table recorded the call (origin channel, gateway id,
 *   hop count) and MESH_READ is required for it;
 * - DRIVER BLINDNESS: the mesh-origin ride's DTO carries NO origin/channel/hop
 *   field - byte-identical field set to the online path;
 * - replays are rejected once per msgId; revoked keys are rejected; a wrong
 *   epoch is rejected.
 */
class MeshGatewayTest {

    private fun user(role: Role, id: String = Ids.newId()) = User(
        id = id, phone = null, email = null, passwordHash = null,
        displayName = "U-$id", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private fun withApp(block: suspend (HttpClient, AuthGraph) -> Unit) {
        val graph = AuthGraph()
        testApplication {
            application { module(testProfile = false, auth = graph) }
            block(client, graph)
        }
    }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.postLogin(identifier: String, password: String): HttpResponse =
        post("/v1/auth/login/password") {
            contentType(io.ktor.http.ContentType.Application.Json)
            setBody("""{"identifier":"$identifier","password":"$password"}""")
        }

    private suspend fun HttpResponse.token(): String {
        assertEquals(HttpStatusCode.OK, status)
        return Json.parseToJsonElement(bodyAsText()).jsonObject["tokens"]!!
            .jsonObject["accessToken"]!!.jsonPrimitive.content
    }

    private fun seedUser(graph: AuthGraph, role: Role, phone: String): User {
        val u = User(
            id = Ids.newId(), phone = phone, email = null,
            passwordHash = graph.passwords.hash("password-1"),
            displayName = "U-$phone", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        graph.users.insert(u)
        return u
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun String.unhex(): ByteArray {
        val out = ByteArray(length / 2)
        for (i in out.indices) out[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    /** Builds a REAL RIDE_REQUEST envelope the way the rider app would. */
    private fun buildRideRequest(
        riderSigning: java.security.KeyPair,
        riderSealingPub: java.security.PublicKey,
        backendSealingKeyHex: String,
        riderId: String,
        nowSec: Int,
        epoch: Int = 1,
        hopCount: Int = 0,
    ): ByteArray {
        val backendSealing = MeshCrypto.x25519PublicFromRaw(backendSealingKeyHex.unhex())
        val requestJson = MeshGatewayService.meshJson.encodeToString(
            MeshRideRequest.serializer(),
            MeshRideRequest(
                riderId = riderId,
                pickupLat = 43.7384, pickupLon = 7.4246,
                dropoffLat = 43.7543, dropoffLon = 7.4312,
                city = "monaco", rideType = "standard", paymentMethod = "CASH",
                nonce = Ids.newId(),
                createdAtSec = nowSec.toLong(),
            ),
        )
        val sealed = MeshCrypto.seal(backendSealing, requestJson.toByteArray())
        var env = Validator.buildEnvelope(
            type = MessageType.RIDE_REQUEST,
            flags = Flags.ENCRYPTED,
            destination = Destination(DestKind.GATEWAY_ANY),
            payload = sealed,
            maxHops = 4,
            ttlSec = 120,
            identity = riderSigning,
            originId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
            originEpoch = epoch,
            createdAtSec = nowSec,
        )
        // Simulate `hopCount` relays so the admin table sees a real path.
        repeat(hopCount) {
            val relayed = Validator.relay(
                envelope = env,
                ourConfiguredMaxHops = 4,
                nowSec = nowSec,
                hopIdHash = ByteArray(4) { it.toByte() },
                linkQuality = 200,
                loadClass = 1,
                nextLinkKey = null,
                originPublicKey = null,
            )
            if (relayed is Validator.RelayResult.Forwarded) env = relayed.envelope
        }
        return Codec.encode(env)
    }

    private suspend fun HttpClient.registerMeshKeys(token: String, signing: java.security.KeyPair, sealing: java.security.KeyPair, epoch: Int): HttpResponse =
        post("/v1/mesh/keys") {
            contentType(io.ktor.http.ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(
                """{"signingKey":"${MeshCrypto.rawEd25519(signing.public).hex()}",""" +
                    """"sealingKey":"${MeshCrypto.rawX25519(sealing.public).hex()}","epoch":$epoch}""",
            )
        }

    private suspend fun HttpClient.postGateway(envelope: ByteArray): HttpResponse =
        post("/v1/mesh/gateway") {
            contentType(io.ktor.http.ContentType.Application.Json)
            setBody("""{"gatewayId":"0102030405060708","envelope":"${Base64.getEncoder().encodeToString(envelope)}"}""")
        }

    @Test
    fun `gateway happy path - ride created through the same service, quote signed and sealed back`() = withApp { client, graph ->
        val riderUser = seedUser(graph, Role.RIDER, "336${(10000000..99999999).random()}")
        val riderToken = client.postLogin(riderUser.phone!!, "password-1").token()

        // Register the rider's mesh keys (while online).
        val riderSigning = MeshCrypto.newIdentity()
        val riderSealing = MeshCrypto.newX25519KeyPair()
        assertEquals(HttpStatusCode.OK, client.registerMeshKeys(riderToken, riderSigning, riderSealing, epoch = 1).status)

        // The backend's mesh public keys (public route - the apps need it to seal).
        val backendKeys = client.get("/v1/mesh/keys/backend").json()
        val backendSealingKey = backendKeys["sealingKey"]!!.jsonPrimitive.content
        val backendSigningKey = backendKeys["signingKey"]!!.jsonPrimitive.content

        val nowSec = Clock.systemUTC().instant().epochSecond.toInt()
        val envelopeBytes = buildRideRequest(
            riderSigning, riderSealing.public, backendSealingKey, riderUser.id, nowSec, hopCount = 2,
        )
        val response = client.postGateway(envelopeBytes)
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.json()
        assertEquals("ok", body["status"]!!.jsonPrimitive.content)
        val quoteBytes = Base64.getDecoder().decode(body["quote"]!!.jsonPrimitive.content)

        // The QUOTE envelope: decodes, verifies under the BACKEND signing key.
        val quote = Codec.decode(quoteBytes)
        assertTrue(quote is DecodeResult.Ok)
        val quoteEnv = (quote as DecodeResult.Ok).envelope
        assertEquals(MessageType.QUOTE, quoteEnv.type)
        assertTrue(
            MeshCrypto.verify(
                MeshCrypto.ed25519PublicKeyFromRaw(backendSigningKey.unhex()),
                Codec.immutableRegion(quoteEnv),
                quoteEnv.originSignature,
            ),
            "backend signature must verify",
        )

        // The quote payload opens under the RIDER's sealing key with the window intact.
        val opened = MeshCrypto.open(riderSealing.private, riderSealing.public, quoteEnv.payload)
        assertNotNull(opened, "quote payload must open with the rider's sealing key")
        val quoteResponse = MeshGatewayService.meshJson.decodeFromString(MeshQuoteResponse.serializer(), opened.decodeToString())
        assertTrue(quoteResponse.amountMinor > 0)
        assertTrue(quoteResponse.validUntilEpochSec > nowSec)

        // The ride EXISTS through the rider's own history (same internal service).
        val history = client.get("/v1/rides/history") { header(HttpHeaders.Authorization, "Bearer $riderToken") }
        assertEquals(HttpStatusCode.OK, history.status)
        val rides = history.json()["rides"]!!.jsonArray
        assertEquals(1, rides.size)
        assertEquals(quoteResponse.rideId, rides[0].jsonObject["id"]!!.jsonPrimitive.content)

        // The admin-only mesh table recorded the call.
        val admin = seedUser(graph, Role.ADMIN_SUPER, "33600000001")
        val adminToken = client.postLogin("33600000001", "password-1").token()
        val calls = client.get("/v1/admin/mesh/gateway-calls") { header(HttpHeaders.Authorization, "Bearer $adminToken") }
        assertEquals(HttpStatusCode.OK, calls.status)
        val rows = calls.json()["items"]!!.jsonArray
        assertEquals(1, rows.size)
        assertEquals(2, rows[0].jsonObject["hopCount"]!!.jsonPrimitive.content.toInt())
        assertEquals("mesh:direct", rows[0].jsonObject["originChannel"]!!.jsonPrimitive.content)
        assertEquals("0102030405060708", rows[0].jsonObject["gatewayId"]!!.jsonPrimitive.content)
        assertEquals(quoteResponse.rideId, rows[0].jsonObject["rideId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `driver blindness - the mesh-origin ride DTO carries NO origin or channel field`() = withApp { client, graph ->
        val riderUser = seedUser(graph, Role.RIDER, "336${(10000000..99999999).random()}")
        val riderToken = client.postLogin(riderUser.phone!!, "password-1").token()
        val riderSigning = MeshCrypto.newIdentity()
        val riderSealing = MeshCrypto.newX25519KeyPair()
        client.registerMeshKeys(riderToken, riderSigning, riderSealing, epoch = 1)
        val backendSealingKey = client.get("/v1/mesh/keys/backend").json()["sealingKey"]!!.jsonPrimitive.content
        val nowSec = Clock.systemUTC().instant().epochSecond.toInt()

        // One ride ONLINE (the standard REST path), one MESH-ORIGIN.
        client.post("/v1/rides") {
            contentType(io.ktor.http.ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $riderToken")
            setBody(
                """{"pickupLat":43.7384,"pickupLon":7.4246,"dropoffLat":43.7543,"dropoffLon":7.4312,""" +
                    """"city":"monaco","rideType":"standard","paymentMethod":"CASH"}""",
            )
        }
        val envelopeBytes = buildRideRequest(riderSigning, riderSealing.public, backendSealingKey, riderUser.id, nowSec)
        val meshResponse = client.postGateway(envelopeBytes)
        assertEquals(HttpStatusCode.OK, meshResponse.status)
        assertEquals(
            "ok", meshResponse.json()["status"]!!.jsonPrimitive.content,
            "the mesh booking must succeed (a rejection here is a silent regression)",
        )

        val history = client.get("/v1/rides/history") { header(HttpHeaders.Authorization, "Bearer $riderToken") }
        val rides = history.json()["rides"]!!.jsonArray
        assertEquals(2, rides.size)
        val onlineKeys = rides[0].jsonObject.keys.toSortedSet()
        val meshKeys = rides[1].jsonObject.keys.toSortedSet()
        assertEquals(
            onlineKeys.toList(), meshKeys.toList(),
            "BYTE-IDENTICAL rider/driver-facing schema: the mesh-origin ride must expose the exact same field set",
        )
        assertFalse(
            (onlineKeys + meshKeys).any {
                it.lowercase().contains("origin") || it.lowercase().contains("mesh") ||
                    it.lowercase().contains("channel") || it.lowercase().contains("hop")
            },
            "no origin leakage anywhere in the DTO",
        )
    }

    @Test
    fun `replay, wrong epoch and revoked keys are rejected verbatim`() = withApp { client, graph ->
        val riderUser = seedUser(graph, Role.RIDER, "336${(10000000..99999999).random()}")
        val riderToken = client.postLogin(riderUser.phone!!, "password-1").token()
        val riderSigning = MeshCrypto.newIdentity()
        val riderSealing = MeshCrypto.newX25519KeyPair()
        client.registerMeshKeys(riderToken, riderSigning, riderSealing, epoch = 3)
        val backendSealingKey = client.get("/v1/mesh/keys/backend").json()["sealingKey"]!!.jsonPrimitive.content
        val nowSec = Clock.systemUTC().instant().epochSecond.toInt()

        // Wrong epoch (registered 3, envelope says 2) -> rejected.
        val wrongEpoch = buildRideRequest(riderSigning, riderSealing.public, backendSealingKey, riderUser.id, nowSec, epoch = 2)
        val wrongEpochResponse = client.postGateway(wrongEpoch)
        assertEquals(HttpStatusCode.OK, wrongEpochResponse.status)
        assertEquals("rejected", wrongEpochResponse.json()["status"]!!.jsonPrimitive.content)

        // Correct epoch -> accepted.
        val envelope = buildRideRequest(riderSigning, riderSealing.public, backendSealingKey, riderUser.id, nowSec, epoch = 3)
        assertEquals(HttpStatusCode.OK, client.postGateway(envelope).status)
        // SAME envelope again -> replay (durable; rejections are 200 + status=rejected).
        val replay = client.postGateway(envelope)
        assertEquals(HttpStatusCode.OK, replay.status)
        assertEquals("rejected", replay.json()["status"]!!.jsonPrimitive.content)
        assertEquals("replay", replay.json()["error"]!!.jsonPrimitive.content)

        // Revocation (admin route, audited) -> every subsequent request rejected.
        val revoke = client.post("/v1/admin/mesh/keys/${riderUser.id}/revoke") {
            header(HttpHeaders.Authorization, "Bearer $riderToken")
        }
        // A RIDER has no MESH_ADMIN - this is 403 by the RBAC matrix (also pinned).
        assertEquals(HttpStatusCode.Forbidden, revoke.status)
        val admin = seedUser(graph, Role.ADMIN_SUPER, "33600000003")
        val adminToken = client.postLogin("33600000003", "password-1").token()
        assertEquals(
            HttpStatusCode.OK,
            client.post("/v1/admin/mesh/keys/${riderUser.id}/revoke") { header(HttpHeaders.Authorization, "Bearer $adminToken") }.status,
        )
        val afterRevoke = buildRideRequest(riderSigning, riderSealing.public, backendSealingKey, riderUser.id, nowSec + 5, epoch = 3)
        val afterRevokeResponse = client.postGateway(afterRevoke)
        assertEquals(HttpStatusCode.OK, afterRevokeResponse.status)
        assertEquals("signature_or_key_invalid", afterRevokeResponse.json()["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `mesh admin tables need MESH_READ - a driver token is 403 by the RBAC matrix`() = withApp { client, graph ->
        val driver = seedUser(graph, Role.DRIVER, "33600000002")
        val driverToken = client.postLogin("33600000002", "password-1").token()
        val forbidden = client.get("/v1/admin/mesh/gateway-calls") { header(HttpHeaders.Authorization, "Bearer $driverToken") }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        val revoked = client.post("/v1/admin/mesh/keys/${driver.id}/revoke") {
            header(HttpHeaders.Authorization, "Bearer $driverToken")
        }
        assertEquals(HttpStatusCode.Forbidden, revoked.status)
    }
}
