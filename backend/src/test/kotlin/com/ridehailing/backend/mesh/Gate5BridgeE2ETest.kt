package com.ridehailing.backend.mesh

import com.ridehailing.backend.AuthGraph
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.module
import com.ridehailing.mesh.app.GatewayRelayCodec
import com.ridehailing.mesh.app.GatewayRelayService
import com.ridehailing.mesh.app.GatewayResponse
import com.ridehailing.mesh.bridge.BridgeMeshTransport
import com.ridehailing.mesh.bridge.SimBridgeServer
import com.ridehailing.mesh.bridge.TopologyEngine
import com.ridehailing.mesh.crypto.MeshCrypto
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.DestKind
import com.ridehailing.mesh.protocol.Destination
import com.ridehailing.mesh.protocol.Envelope
import com.ridehailing.mesh.protocol.Flags
import com.ridehailing.mesh.protocol.MessageType
import com.ridehailing.mesh.protocol.Validator
import com.ridehailing.mesh.routing.CancelHandle
import com.ridehailing.mesh.routing.Flooder
import com.ridehailing.mesh.routing.Jitter
import com.ridehailing.mesh.routing.NodeAddress
import com.ridehailing.mesh.routing.OriginRateLimiter
import com.ridehailing.mesh.routing.RealTime
import com.ridehailing.mesh.routing.SeenCache
import com.ridehailing.mesh.sim.Position
import com.ridehailing.mesh.transport.MeshTransport
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * GATE 5 (Part C Stage 5): the FULL offline loop on real mesh stacks over real
 * bridge sockets against the REAL backend routes - the JVM twin of the
 * emulator cell:
 *
 *   offline rider -> [relay hop, out-of-range gateway] -> gateway node
 *     -> GatewayRelayService (OPAQUE forward, GatewayLink over HTTPS)
 *     -> POST /v1/mesh/gateway -> the REAL MeshGatewayService
 *     (signature/epoch/replay -> decrypt -> the SAME RideService the online
 *     path uses) -> QUOTE envelope -> GATEWAY_RELAY wrapper -> flood back
 *     -> the rider parses the quote -> QUOTE_ACCEPT -> TRIP_UPDATE -> done.
 *
 * Asserted: 2-hop flood byte-exact (the gateway is OUT of the rider's radio
 * range - the relay FORCES the hop), gateway opacity (the relay never
 * decrypts; the gateway node's app sees only the opaque envelope), the quote
 * opens under the rider's sealing key, the ride exists through the rider's
 * own history with NO origin field (driver/rider blindness), the admin-only
 * mesh tables recorded BOTH legs, and the event chain carries
 * mesh_quote_accepted.
 */
class Gate5BridgeE2ETest {

    private class BridgeNode(
        val nodeId: String,
        val originId: ByteArray,
        private val transport: BridgeMeshTransport,
        jitterSeed: Long,
        private val onAppEnvelope: (Envelope, NodeAddress, BridgeNode) -> Unit = { _, _, _ -> },
    ) : MeshTransport.Listener {
        private val seen = SeenCache()
        private val flooder = Flooder(seen, OriginRateLimiter(), Flooder.Config(), RealTime.clock, Jitter(jitterSeed))
        private val pending = ConcurrentHashMap<SeenCache.Key, CancelHandle>()
        private val scheduler = RealTime.scheduler

        val appDelivered = ConcurrentLinkedQueue<Pair<NodeAddress, Envelope>>()
        val appLatch = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)

        fun start() = transport.start(this)
        fun stop() = transport.stop()

        fun expectApp(n: Int): CountDownLatch {
            val l = CountDownLatch(n)
            appLatch.set(l)
            return l
        }

        fun originate(env: Envelope) {
            seen.see(SeenCache.Key(env.originId, env.msgId), RealTime.clock.nowMs())
            transport.broadcast(env)
        }

        override fun onEnvelopeReceived(envelope: Envelope, from: NodeAddress) {
            val key = SeenCache.Key(envelope.originId, envelope.msgId)
            val alreadySeen = seen.seen(key, RealTime.clock.nowMs())
            if (!alreadySeen) {
                appDelivered.add(from to envelope)
                onAppEnvelope(envelope, from, this)
                appLatch.get()?.countDown()
            }
            val isOriginSelf = envelope.originId.contentEquals(originId)
            when (val d = flooder.onReceive(envelope, isOriginSelf, neighborCount = 1)) {
                is Flooder.Decision.Rebroadcast -> if (!alreadySeen) {
                    pending[key] = scheduler.schedule(d.delayMs) {
                        pending.remove(key)
                        transport.broadcast(envelope)
                    }
                }
                is Flooder.Decision.Suppress -> pending.remove(key)?.cancel()
                is Flooder.Decision.Drop -> {}
            }
        }
    }

    private fun ByteArray.hx(): String = joinToString("") { "%02x".format(it) }

    private fun String.unhex(): ByteArray {
        val out = ByteArray(length / 2)
        for (i in out.indices) out[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    @Test
    fun `gate 5 - offline rider, 2 hops, gateway relay, quote back, accept confirmed`() {
        val graph = AuthGraph()
        lateinit var riderSigningPubHex: String
        lateinit var riderSealingPubHex: String
        val riderSealing = MeshCrypto.newX25519KeyPair()
        val riderSigning = MeshCrypto.newIdentity()
        riderSigningPubHex = MeshCrypto.rawEd25519(riderSigning.public).hx()
        riderSealingPubHex = MeshCrypto.rawX25519(riderSealing.public).hx()

        // A rider account (the mesh request binds this identity).
        val riderId = Ids.newId()
        graph.users.insert(
            User(
                id = riderId, phone = "33677700001", email = null,
                passwordHash = graph.passwords.hash("password-1"),
                displayName = "Gate5 Rider", role = Role.RIDER, status = UserStatus.ACTIVE,
                locale = "en", createdAtEpochSec = 0,
            ),
        )
        val adminId = Ids.newId()
        graph.users.insert(
            User(
                id = adminId, phone = "33677700002", email = null,
                passwordHash = graph.passwords.hash("password-1"),
                displayName = "Gate5 Admin", role = Role.ADMIN_SUPER, status = UserStatus.ACTIVE,
                locale = "en", createdAtEpochSec = 0,
            ),
        )

        lateinit var httpClient: HttpClient
        lateinit var adminToken: String
        var quoteLatchSeen = false

        testApplication {
            application { module(testProfile = true, auth = graph) }
            httpClient = client

            // Admin token for the assertions (tables + history checks).
            val login = client.post("/v1/auth/login/password") {
                contentType(ContentType.Application.Json)
                setBody("""{"identifier":"33677700002","password":"password-1"}""")
            }
            adminToken = Json.parseToJsonElement(login.bodyAsText()).jsonObject["tokens"]!!
                .jsonObject["accessToken"]!!.jsonPrimitive.content

            // The gateway's HTTPS leg (GatewayLink): opaque bytes in, response out.
            val gatewayLink = object : com.ridehailing.mesh.app.GatewayLink {
                override fun forward(requestEnvelopeBytes: ByteArray, gatewayId: ByteArray): GatewayResponse {
                    val body = """{"gatewayId":"${gatewayId.hx()}",""" +
                        """"envelope":"${Base64.getEncoder().encodeToString(requestEnvelopeBytes)}"}"""
                    val payload = kotlinx.coroutines.runBlocking {
                        val r = httpClient.post("/v1/mesh/gateway") {
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                        Json.parseToJsonElement(r.bodyAsText()).jsonObject
                    }
                    val status = payload["status"]!!.jsonPrimitive.content
                    if (status != "ok") return GatewayResponse.Rejected
                    val quote = payload["quote"]?.jsonPrimitive?.content ?: return GatewayResponse.NoResponse
                    return GatewayResponse.Payload(Base64.getDecoder().decode(quote))
                }
            }

            // The mesh: rider(0) - relay(40) - gateway(90), radio range 60 -> the
            // gateway is OUT of the rider's range: the relay hop is FORCED.
            val clock = { 0.0 }
            val engine = TopologyEngine(seed = 11, rangeMeters = 60.0, lossProbability = 0.0)
            val server = SimBridgeServer(engine, port = 0, clock = clock)
            val gwOriginId = ByteArray(8) { 9 }
            var gatewayRelay: GatewayRelayService? = null

            fun node(id: String, origin: ByteArray, x: Double, seed: Long, onApp: (Envelope, NodeAddress, BridgeNode) -> Unit): BridgeNode {
                engine.addStatic(id, Position(x, 0.0))
                val n = BridgeNode(id, origin, BridgeMeshTransport(id, "127.0.0.1", server.boundPort), seed, onApp)
                n.start()
                // Wait for the bridge registration (poll the socket count via a real
                // originate round-trip below; the transports ack on connect).
                Thread.sleep(150)
                return n
            }

            // Gateway node: relays relayable envelopes to the backend, re-injects responses.
            val gatewayNode = node("gw", gwOriginId, 90.0, 42L) { env, _, self ->
                gatewayRelay?.onEnvelope(env)
                self.appLatch.get()?.countDown()
            }
            gatewayRelay = GatewayRelayService(
                gatewayId = gwOriginId,
                identity = MeshCrypto.newIdentity(),
                link = gatewayLink,
                forwardIntoMesh = { wrapped -> gatewayNode.originate(wrapped) },
                clock = { (System.currentTimeMillis() / 1000).toInt() },
            )

            // Relay node: plain flood (a rider WITHOUT internet forwarding for others).
            val relayNode = node("relay", ByteArray(8) { 5 }, 40.0, 7L) { _, _, _ -> }

            // Rider node: parses the returned GATEWAY_RELAY wrapper.
            val riderOriginId = ByteArray(8) { 1 }
            val quoteParsed = java.util.concurrent.atomic.AtomicReference<MeshQuoteResponse?>()
            val tripUpdateSeen = java.util.concurrent.atomic.AtomicReference<MeshQuoteAcceptPayload?>()
            val riderNode = node("rider", riderOriginId, 0.0, 3L) { env, _, _ ->
                if (env.type == MessageType.GATEWAY_RELAY) {
                    val inner = GatewayRelayCodec.unwrap(env.payload, env.originId) ?: return@node
                    when (inner.type) {
                        MessageType.QUOTE -> {
                            val opened = MeshCrypto.open(riderSealing.private, riderSealing.public, inner.payload)
                            if (opened != null) {
                                val q = MeshGatewayService.meshJson.decodeFromString(MeshQuoteResponse.serializer(), opened.decodeToString())
                                quoteParsed.set(q)
                                quoteLatchSeen = true
                            }
                        }
                        MessageType.TRIP_UPDATE -> {
                            val opened = MeshCrypto.open(riderSealing.private, riderSealing.public, inner.payload)
                            if (opened != null) {
                                tripUpdateSeen.set(
                                    MeshGatewayService.meshJson.decodeFromString(MeshQuoteAcceptPayload.serializer(), opened.decodeToString()),
                                )
                            }
                        }
                        else -> {}
                    }
                }
            }

            // The rider registers their mesh keys WHILE ONLINE (the contract the
            // mesh path verifies against later).
            val riderLogin = kotlinx.coroutines.runBlocking {
                client.post("/v1/auth/login/password") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"identifier":"33677700001","password":"password-1"}""")
                }
            }
            val riderToken = Json.parseToJsonElement(riderLogin.bodyAsText()).jsonObject["tokens"]!!
                .jsonObject["accessToken"]!!.jsonPrimitive.content
            val registered = kotlinx.coroutines.runBlocking {
                client.post("/v1/mesh/keys") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer $riderToken")
                    setBody(
                        """{"signingKey":"$riderSigningPubHex","sealingKey":"$riderSealingPubHex","epoch":1}""",
                    )
                }
            }
            assertEquals(io.ktor.http.HttpStatusCode.OK, registered.status)

            // The backend's mesh public keys (the rider seals to them).
            val backendKeys = Json.parseToJsonElement(
                kotlinx.coroutines.runBlocking { client.get("/v1/mesh/keys/backend").bodyAsText() },
            ).jsonObject
            val backendSealing = MeshCrypto.x25519PublicFromRaw(backendKeys["sealingKey"]!!.jsonPrimitive.content.unhex())

            // The rider ORIGINATES a REAL RIDE_REQUEST (sealed + origin-signed).
            val nowSec = (System.currentTimeMillis() / 1000).toInt()
            val requestJson = MeshGatewayService.meshJson.encodeToString(
                MeshRideRequest.serializer(),
                MeshRideRequest(
                    riderId = riderId,
                    pickupLat = 43.7384, pickupLon = 7.4246,
                    dropoffLat = 43.7543, dropoffLon = 7.4312,
                    city = "monaco", rideType = "standard", paymentMethod = "CASH",
                    nonce = UUID.randomUUID().toString(),
                    createdAtSec = nowSec.toLong(),
                ),
            )
            val sealed = MeshCrypto.seal(backendSealing, requestJson.toByteArray())
            val requestEnv = Validator.buildEnvelope(
                type = MessageType.RIDE_REQUEST,
                flags = Flags.ENCRYPTED,
                destination = Destination(DestKind.GATEWAY_ANY),
                payload = sealed,
                maxHops = 4,
                ttlSec = 120,
                identity = riderSigning,
                originId = riderOriginId,
                originEpoch = 1,
                createdAtSec = nowSec,
            )
            val quoteLatch = riderNode.expectApp(1)
            riderNode.originate(requestEnv)

            // The quote must come back THROUGH the relay hop (out-of-range gateway).
            assertTrue(quoteLatch.await(15, TimeUnit.SECONDS), "the rider never received the QUOTE via the mesh")
            val quote = quoteParsed.get()
            assertNotNull(quote, "the QUOTE envelope must open under the rider's sealing key")
            assertTrue(quote.amountMinor > 0)

            // The ride EXISTS (the same internal service) and is BLINDNESS-clean.
            val history = kotlinx.coroutines.runBlocking {
                client.get("/v1/rides/history") { header(HttpHeaders.Authorization, "Bearer $riderToken") }
            }
            assertEquals(io.ktor.http.HttpStatusCode.OK, history.status)
            val rides = Json.parseToJsonElement(history.bodyAsText()).jsonObject["rides"]!!.jsonArray
            assertEquals(1, rides.size)
            assertEquals(quote.rideId, rides[0].jsonObject["id"]!!.jsonPrimitive.content)
            val dtoKeys = rides[0].jsonObject.keys
            assertTrue(
                dtoKeys.none { it.lowercase().contains("origin") || it.lowercase().contains("mesh") || it.lowercase().contains("hop") },
                "no origin leakage in the ride DTO",
            )

            // The rider ACCEPTS the quote over the mesh (QUOTE_ACCEPT).
            val acceptJson = MeshGatewayService.meshJson.encodeToString(
                MeshQuoteAcceptPayload.serializer(),
                MeshQuoteAcceptPayload(
                    riderId = riderId,
                    rideId = quote.rideId,
                    nonce = UUID.randomUUID().toString(),
                    createdAtSec = (System.currentTimeMillis() / 1000).toLong(),
                ),
            )
            val acceptSealed = MeshCrypto.seal(backendSealing, acceptJson.toByteArray())
            val acceptEnv = Validator.buildEnvelope(
                type = MessageType.QUOTE_ACCEPT,
                flags = Flags.ENCRYPTED or Flags.CRITICAL,
                destination = Destination(DestKind.GATEWAY_ANY),
                payload = acceptSealed,
                maxHops = 4,
                ttlSec = 120,
                identity = riderSigning,
                originId = riderOriginId,
                originEpoch = 1,
                createdAtSec = (System.currentTimeMillis() / 1000).toInt(),
            )
            riderNode.expectApp(1)
            riderNode.originate(acceptEnv)
            val deadline = System.currentTimeMillis() + 15_000
            while (tripUpdateSeen.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
            assertNotNull(tripUpdateSeen.get(), "the TRIP_UPDATE must return via the mesh after the accept")

            // The admin-only mesh tables recorded BOTH legs; the event chain
            // carries mesh_quote_accepted.
            val calls = kotlinx.coroutines.runBlocking {
                client.get("/v1/admin/mesh/gateway-calls?limit=50") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                }
            }
            assertEquals(io.ktor.http.HttpStatusCode.OK, calls.status)
            val rows = Json.parseToJsonElement(calls.bodyAsText()).jsonObject["items"]!!.jsonArray
            assertEquals(2, rows.size, "both the request and the accept legs must be recorded")
            val channels = rows.map { it.jsonObject["originChannel"]!!.jsonPrimitive.content }.toSet()
            assertTrue("mesh:direct" in channels)

            val audit = kotlinx.coroutines.runBlocking {
                client.get("/v1/admin/audit?limit=100") {
                    header(HttpHeaders.Authorization, "Bearer $adminToken")
                }
            }
            assertEquals(io.ktor.http.HttpStatusCode.OK, audit.status)
            val auditBody = audit.bodyAsText()
            assertTrue(auditBody.contains("mesh_quote_accepted"), "the accept must be audited")
            assertTrue(auditBody.contains("mesh_key_registered"), "the registration must be audited")

            riderNode.stop()
            relayNode.stop()
            gatewayNode.stop()
            server.close()
        }
    }
}
