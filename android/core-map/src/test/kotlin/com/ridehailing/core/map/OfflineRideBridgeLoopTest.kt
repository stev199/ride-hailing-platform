package com.ridehailing.core.map

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.MeshGatewayRepository
import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.SessionStore
import com.ridehailing.core.data.pricing.FareBundleCache
import com.ridehailing.core.data.pricing.FareEstimator
import com.ridehailing.mesh.android.ConsentStore
import com.ridehailing.mesh.android.MeshBridgeChannel
import com.ridehailing.mesh.android.MeshRideSource
import com.ridehailing.mesh.android.OfflineRideState
import com.ridehailing.mesh.android.persist.MeshOriginKeyStore
import com.ridehailing.mesh.android.persist.MeshStateStore
import com.ridehailing.mesh.app.GatewayRelayService
import com.ridehailing.mesh.crypto.MeshCrypto
import com.ridehailing.mesh.app.GatewayResponse
import com.ridehailing.mesh.bridge.BridgeMeshTransport
import com.ridehailing.mesh.bridge.SimBridgeServer
import com.ridehailing.mesh.bridge.TopologyEngine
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
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * GATE 5 bridge leg on plain JVM (the emulator cell's JVM twin at the APP
 * layer): the OfflineRideViewModel drives the REAL MeshBridgeChannel (flood
 * node over BridgeMeshTransport) through a REAL SimBridgeServer topology with
 * a FORCED relay hop (the gateway sits OUT of the rider's range), a REAL
 * GatewayRelayService gateway node, and a stub backend that SPEAKS THE REAL
 * PROTOCOL (decrypts the sealed RIDE_REQUEST, answers a backend-signed QUOTE
 * sealed to the device; the accept leg answers a TRIP_UPDATE):
 *
 *   request() -> RIDE_REQUEST over the mesh -> relay -> gateway -> backend
 *             <- QUOTE (GATEWAY_RELAY wrapper) <- relay <- gateway
 *   accept()  -> QUOTE_ACCEPT over the same 2-hop mesh
 *             <- TRIP_UPDATE -> TripConfirmed(rideId)
 *
 * This is the loop the emulator cell (Gate5BridgeInstrumentedTest) repeats on
 * a real Android device - the JVM tier fails fast on protocol regressions.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OfflineRideBridgeLoopTest {

    private class FakeDataStore : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private val backendSigning = MeshCrypto.newIdentity()
    private val backendSealing = MeshCrypto.newX25519KeyPair()
    private var deviceSealingHex: String? = null
    private val inMemoryState = HashMap<String, ByteArray>()

    private val meshState = MeshStateStore(
        read = { name -> inMemoryState[name] },
        write = { name, bytes -> inMemoryState[name] = bytes },
        delete = { name -> inMemoryState.remove(name) },
    )

    /** MockEngine client: handler gets (path, requestBody); every response is JSON 200. */
    private fun mockClient(handler: (path: String, body: String?) -> String) = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            val bodyText = (request.body as? io.ktor.http.content.TextContent)?.text
            respond(
                content = ByteReadChannel(handler(path, bodyText)),
                status = HttpStatusCode.OK,
                headers = headersOf("Content-Type", "application/json"),
            )
        },
    ) {
        install(ContentNegotiation) {
            json(com.ridehailing.core.data.network.ApiJson)
        }
    }

    /**
     * The stub backend: registration captures the device sealing key; the
     * gateway POST decrypts the envelope and answers EXACTLY like the real
     * MeshGatewayService (RIDE_REQUEST -> sealed+signed QUOTE; QUOTE_ACCEPT ->
     * sealed+signed TRIP_UPDATE) as Base64 envelope in {"status":"ok","quote":...}.
     */
    private fun backendHandler() = { path: String, body: String? ->
        when {
            path == "/v1/mesh/keys/backend" -> "{\"signingKey\":\"" + MeshCrypto.rawEd25519(backendSigning.public).toHex() +
                "\",\"sealingKey\":\"" + MeshCrypto.rawX25519(backendSealing.public).toHex() + "\"}"
            path == "/v1/mesh/keys" -> {
                deviceSealingHex = Regex("\"sealingKey\":\"([0-9a-f]+)\"").find(body ?: "")?.groupValues?.get(1)
                "{\"status\":\"registered\",\"epoch\":1}"
            }
            path == "/v1/mesh/gateway" -> gatewayAnswer(body ?: "")
            else -> "{\"code\":\"not_found\",\"message\":\"no route\",\"traceId\":null}"
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray {
        val out = ByteArray(length / 2)
        for (i in out.indices) out[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    /** Decrypts the posted gateway call, then answers the REAL protocol shape. */
    private fun gatewayAnswer(gatewayBody: String): String {
        val envelopeB64 = Regex("\"envelope\":\"([^\"]+)\"").find(gatewayBody)!!.groupValues[1]
        val env = when (val d = Codec.decode(java.util.Base64.getDecoder().decode(envelopeB64))) {
            is DecodeResult.Ok -> d.envelope
            else -> throw AssertionError("posted envelope must decode")
        }
        val deviceSealingPub = MeshCrypto.x25519PublicFromRaw(deviceSealingHex!!.fromHex())
        val nowSec = (System.currentTimeMillis() / 1000).toInt()
        val (type, json) = when (env.type) {
            MessageType.RIDE_REQUEST -> {
                // The backend opens the sealed payload with ITS private key - wire proof.
                val opened = MeshCrypto.open(backendSealing.private, backendSealing.public, env.payload)!!
                val riderId = Regex("\"riderId\":\"([^\"]+)\"").find(opened.decodeToString())!!.groupValues[1]
                assertEquals("rider-1", riderId)
                MessageType.QUOTE to
                    "{\"rideId\":\"ride-9\",\"status\":\"REQUESTED\",\"amountMinor\":2500,\"currency\":\"EUR\"," +
                    "\"validUntilEpochSec\":${nowSec + 60L},\"signatureHex\":\"" + "ab".repeat(64) + "\",\"msgId\":\"m-1\"}"
            }
            MessageType.QUOTE_ACCEPT -> {
                val opened = MeshCrypto.open(backendSealing.private, backendSealing.public, env.payload)!!
                val rideId = Regex("\"rideId\":\"([^\"]+)\"").find(opened.decodeToString())!!.groupValues[1]
                assertEquals("ride-9", rideId)
                MessageType.TRIP_UPDATE to
                    "{\"riderId\":\"rider-1\",\"rideId\":\"$rideId\",\"nonce\":\"trip-update-1\",\"createdAtSec\":$nowSec}"
            }
            else -> throw AssertionError("unexpected type ${env.type}")
        }
        val sealed = MeshCrypto.seal(deviceSealingPub, json.toByteArray())
        val responseEnv = Validator.buildEnvelope(
            type = type,
            flags = Flags.CRITICAL or Flags.ENCRYPTED,
            destination = Destination(DestKind.NODE, env.originId),
            payload = sealed,
            maxHops = 4,
            ttlSec = 120,
            identity = backendSigning,
            originId = byteArrayOf(9, 9, 9, 9, 9, 9, 9, 9),
            originEpoch = 1,
            createdAtSec = nowSec,
        )
        val b64 = java.util.Base64.getEncoder().encodeToString(Codec.encode(responseEnv))
        return "{\"status\":\"ok\",\"quote\":\"$b64\"}"
    }

    /**
     * The gateway's HTTPS leg over the stub backend client (the same contract
     * the JVM GATE 5 proof pins: opaque bytes in, GatewayResponse out).
     */
    private class StubGatewayLink(private val client: HttpClient) : com.ridehailing.mesh.app.GatewayLink {
        override fun forward(requestEnvelopeBytes: ByteArray, gatewayId: ByteArray): GatewayResponse {
            val gwIdHex = gatewayId.joinToString("") { "%02x".format(it) }
            val body = """{"gatewayId":"$gwIdHex",""" +
                """"envelope":"${java.util.Base64.getEncoder().encodeToString(requestEnvelopeBytes)}"}"""
            val payload = runBlocking {
                val r = client.post("/v1/mesh/gateway") {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                r.bodyAsText()
            }
            val status = Regex("\"status\":\"([^\"]+)\"").find(payload)?.groupValues?.get(1) ?: return GatewayResponse.Rejected
            if (status != "ok") return GatewayResponse.Rejected
            val quote = Regex("\"quote\":\"([^\"]+)\"").find(payload)?.groupValues?.get(1) ?: return GatewayResponse.NoResponse
            return GatewayResponse.Payload(java.util.Base64.getDecoder().decode(quote))
        }
    }

    /** The flood node - the same shape the app MeshBridgeChannel + JVM proof run. */
    private class BridgeNode(
        private val nodeId: String,
        private val transport: BridgeMeshTransport,
        jitterSeed: Long,
        private val onAppEnvelope: (Envelope) -> Unit = {},
    ) {
        private val seen = SeenCache()
        private val flooder = Flooder(seen, OriginRateLimiter(), Flooder.Config(), RealTime.clock, Jitter(jitterSeed))
        private val pending = java.util.concurrent.ConcurrentHashMap<SeenCache.Key, CancelHandle>()
        private val originId = ByteArray(8) { (nodeId.hashCode() and 0xFF).toByte() }

        fun start() {
            transport.start(object : com.ridehailing.mesh.transport.MeshTransport.Listener {
                override fun onEnvelopeReceived(envelope: Envelope, from: NodeAddress) {
                    handle(envelope)
                }
            })
        }

        fun stop() = transport.stop()

        fun originate(env: Envelope) {
            seen.see(SeenCache.Key(env.originId, env.msgId), RealTime.clock.nowMs())
            transport.broadcast(env)
        }

        private fun handle(envelope: Envelope) {
            val key = SeenCache.Key(envelope.originId, envelope.msgId)
            val alreadySeen = seen.seen(key, RealTime.clock.nowMs())
            if (!alreadySeen) onAppEnvelope(envelope)
            val isOriginSelf = envelope.originId.contentEquals(originId)
            when (val d = flooder.onReceive(envelope, isOriginSelf, neighborCount = 1)) {
                is Flooder.Decision.Rebroadcast -> if (!alreadySeen) {
                    pending[key] = RealTime.scheduler.schedule(d.delayMs) {
                        pending.remove(key)
                        transport.broadcast(envelope)
                    }
                }
                is Flooder.Decision.Suppress -> pending.remove(key)?.cancel()
                is Flooder.Decision.Drop -> {}
            }
        }
    }

    private fun vm(bridge: MeshBridgeChannel): OfflineRideViewModel {
        val consent = ConsentStore(FakeDataStore())
        runBlocking { consent.setRiderUseOfflineNetwork(true) }
        val sessionStore = SessionStore(FakeDataStore())
        runBlocking {
            sessionStore.save(Session(accessToken = "tok-1", refreshToken = "rt", userId = "rider-1", phone = null))
        }
        val auth = AuthRepository(
            mockClient { _, _ -> "{\"code\":\"unreachable\",\"message\":\"x\",\"traceId\":null}" },
            sessionStore,
        )
        val estimator = FareEstimator(FareBundleCache(FakeDataStore(), { 0L }), { 0L })
        val keys = MeshOriginKeyStore(meshState, wrap = { it }, unwrap = { it })
        return OfflineRideViewModel(
            meshRide = MeshRideSource(),
            estimator = estimator,
            consent = consent,
            identity = keys,
            gateway = MeshGatewayRepository(mockClient(backendHandler())),
            bridge = bridge,
            sessionStore = sessionStore,
            auth = auth,
        )
    }

    private fun seedEstimate(vm: OfflineRideViewModel, low: Double, high: Double) {
        val field = OfflineRideViewModel::class.java.getDeclaredField("meshRide")
        field.isAccessible = true
        val source = field.get(vm) as MeshRideSource
        source.onEstimateReady("standard", "EUR", low, high)
    }

    private fun awaitRideState(vm: OfflineRideViewModel, deadlineMs: Long, want: Class<out OfflineRideState>): OfflineRideState {
        val deadline = System.currentTimeMillis() + deadlineMs
        var latest = vm.state.value.ride
        while (!want.isInstance(latest) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
            latest = vm.state.value.ride
        }
        return latest
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        deviceSealingHex = null
    }

    @Test
    fun `full bridge loop - request over 2-hop mesh, quote back, accept confirmed`() {
        // The mesh: rider(0) - relay(40) - gateway(90), radio range 60 -> the
        // gateway is OUT of the rider's range: the relay hop is FORCED.
        val engine = TopologyEngine(seed = 11, rangeMeters = 60.0, lossProbability = 0.0)
        val server = SimBridgeServer(engine, port = 0, clock = { 0.0 })

        val backendClient = mockClient(backendHandler())
        var gatewayRelay: GatewayRelayService? = null
        val gwOriginId = ByteArray(8) { 9 }
        val riderNodeId = "rider-app"

        // The RIDER's position: the engine delivers only to nodes it can place.
        engine.addStatic(riderNodeId, Position(0.0, 0.0))

        // Gateway node: relays relayable envelopes to the stub backend, re-injects.
        engine.addStatic("gw", Position(90.0, 0.0))
        val gwNode = BridgeNode(
            "gw", BridgeMeshTransport("gw", "127.0.0.1", server.boundPort), 42L,
        ) { env -> gatewayRelay?.onEnvelope(env) }
        gwNode.start()
        gatewayRelay = GatewayRelayService(
            gatewayId = gwOriginId,
            identity = MeshCrypto.newIdentity(),
            link = StubGatewayLink(backendClient),
            forwardIntoMesh = { wrapped -> gwNode.originate(wrapped) },
            clock = { (System.currentTimeMillis() / 1000).toInt() },
        )

        // Relay node: plain flood (a rider WITHOUT internet forwarding for others).
        engine.addStatic("relay", Position(40.0, 0.0))
        val relayNode = BridgeNode("relay", BridgeMeshTransport("relay", "127.0.0.1", server.boundPort), 7L)
        relayNode.start()

        Thread.sleep(150) // bridge registrations settle (the JVM proof's grace)

        // The APP's own node: the real MeshBridgeChannel the ViewModel drives.
        val bridge = MeshBridgeChannel()
        bridge.activate("127.0.0.1", server.boundPort, nodeId = riderNodeId)
        assertTrue("bridge channel must be active", bridge.active)

        val vm = vm(bridge)
        seedEstimate(vm, 190.0, 250.0)
        vm.request()

        val ride = awaitRideState(vm, 15_000, OfflineRideState.QuoteReady::class.java)
        assertTrue("expected QuoteReady over the mesh, got $ride", ride is OfflineRideState.QuoteReady)
        val quote = ride as OfflineRideState.QuoteReady
        assertEquals("EUR", quote.currency)
        assertEquals(25.0, quote.amount, 0.001)

        // The accept leg: QUOTE_ACCEPT over the SAME 2-hop mesh -> TRIP_UPDATE.
        vm.accept()
        val confirmed = awaitRideState(vm, 15_000, OfflineRideState.TripConfirmed::class.java)
        assertTrue("expected TripConfirmed over the mesh, got $confirmed", confirmed is OfflineRideState.TripConfirmed)
        assertEquals("ride-9", (confirmed as OfflineRideState.TripConfirmed).rideId)

        bridge.deactivate()
        gwNode.stop()
        relayNode.stop()
        server.close()
    }
}
