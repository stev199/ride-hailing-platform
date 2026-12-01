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
import com.ridehailing.mesh.crypto.MeshCrypto
import com.ridehailing.mesh.android.MeshRideSource
import com.ridehailing.mesh.android.OfflineRideState
import com.ridehailing.mesh.android.QuoteCountdown
import com.ridehailing.mesh.android.persist.MeshOriginKeyStore
import com.ridehailing.mesh.android.persist.MeshStateStore
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.DestKind
import com.ridehailing.mesh.protocol.Destination
import com.ridehailing.mesh.protocol.Flags
import com.ridehailing.mesh.protocol.MessageType
import com.ridehailing.mesh.protocol.Validator
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Stage 5 slice C-2: the OfflineRideViewModel request() flow on plain JVM - the
 * FULL gateway loop against a stubbed backend that SPEAKS THE REAL PROTOCOL:
 * the stub DECRYPTS the posted envelope with the backend's X25519 private key
 * (proving the wire shape: seal-to-backend + payload binding), then returns a
 * QUOTE envelope sealed to the DEVICE's captured sealing key and signed with
 * the backend's Ed25519 key. The VM must parse it into QuoteReady.
 *
 * Gates pinned: consent off -> consent_required; no session -> auth_required.
 * The mesh never runs without the rider's explicit opt-in (consent-first at
 * the ACTION level, not just the UI toggle).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OfflineRideRequestFlowTest {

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
        install(io.ktor.client.plugins.contentnegotiation.ContentNegotiation) {
            json(com.ridehailing.core.data.network.ApiJson)
        }
    }

    private fun repository(): MeshGatewayRepository = MeshGatewayRepository(
        mockClient { path, body ->
            when {
                path == "/v1/mesh/keys/backend" -> "{\"signingKey\":\"" + MeshCrypto.rawEd25519(backendSigning.public).toHex() +
                    "\",\"sealingKey\":\"" + MeshCrypto.rawX25519(backendSealing.public).toHex() + "\"}"
                path == "/v1/mesh/keys" -> {
                    deviceSealingHex = Regex("\"sealingKey\":\"([0-9a-f]+)\"").find(body ?: "")?.groupValues?.get(1)
                    "{\"status\":\"registered\",\"epoch\":1}"
                }
                path == "/v1/mesh/gateway" -> quoteFor(body ?: "")
                else -> "{\"code\":\"not_found\",\"message\":\"no route\",\"traceId\":null}"
            }
        },
    )

    /** Decrypts the posted gateway call, then answers with a REAL sealed+signed QUOTE. */
    private fun quoteFor(gatewayBody: String): String {
        val envelopeB64 = Regex("\"envelope\":\"([^\"]+)\"").find(gatewayBody)!!.groupValues[1]
        val env = when (val d = Codec.decode(java.util.Base64.getDecoder().decode(envelopeB64))) {
            is DecodeResult.Ok -> d.envelope
            else -> throw AssertionError("posted envelope must decode")
        }
        assertEquals(MessageType.RIDE_REQUEST, env.type)
        // The backend opens the sealed payload with ITS private key - wire proof.
        val opened = MeshCrypto.open(backendSealing.private, backendSealing.public, env.payload)!!
        val riderId = Regex("\"riderId\":\"([^\"]+)\"").find(opened.decodeToString())!!.groupValues[1]
        assertEquals("rider-1", riderId)
        // Build the QUOTE sealed to the DEVICE's captured sealing key.
        val deviceSealingPub = MeshCrypto.x25519PublicFromRaw(deviceSealingHex!!.fromHex())
        val validUntil = System.currentTimeMillis() / 1000 + 60
        val quoteJson = "{\"rideId\":\"ride-9\",\"status\":\"REQUESTED\",\"amountMinor\":2500,\"currency\":\"EUR\"," +
            "\"validUntilEpochSec\":$validUntil,\"signatureHex\":\"" + "ab".repeat(64) + "\",\"msgId\":\"m-1\"}"
        val sealed = MeshCrypto.seal(deviceSealingPub, quoteJson.toByteArray())
        val quoteEnv = Validator.buildEnvelope(
            type = MessageType.QUOTE,
            flags = Flags.CRITICAL or Flags.ENCRYPTED,
            destination = Destination(DestKind.NODE, env.originId),
            payload = sealed,
            maxHops = 4,
            ttlSec = 120,
            identity = backendSigning,
            originId = byteArrayOf(9, 9, 9, 9, 9, 9, 9, 9),
            originEpoch = 1,
            createdAtSec = (System.currentTimeMillis() / 1000).toInt(),
        )
        val b64 = java.util.Base64.getEncoder().encodeToString(Codec.encode(quoteEnv))
        return "{\"status\":\"ok\",\"quote\":\"$b64\"}"
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray {
        val out = ByteArray(length / 2)
        for (i in out.indices) out[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    private fun vm(consentOn: Boolean, seededSession: Boolean): OfflineRideViewModel {
        val consent = ConsentStore(FakeDataStore())
        if (consentOn) runBlocking { consent.setRiderUseOfflineNetwork(true) }
        val sessionStore = SessionStore(FakeDataStore())
        if (seededSession) runBlocking {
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
            gateway = repository(),
            bridge = MeshBridgeChannel(),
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

    private suspend fun awaitState(vm: OfflineRideViewModel, deadlineMs: Long = 10_000): OfflineRideState {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (vm.state.value.ride is OfflineRideState.Idle &&
            vm.state.value.ride is OfflineRideState.EstimateReady == false &&
            System.currentTimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(50)
        }
        var latest = vm.state.value.ride
        val end = System.currentTimeMillis() + deadlineMs
        while ((latest is OfflineRideState.Idle || latest is OfflineRideState.RequestPending) && System.currentTimeMillis() < end) {
            kotlinx.coroutines.delay(50)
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
    fun `request without consent fails locally with consent_required`() = runBlocking {
        val vm = vm(consentOn = false, seededSession = true)
        vm.request()
        val ride = awaitState(vm)
        assertTrue("got $ride", ride is OfflineRideState.Failed)
        assertEquals("consent_required", (ride as OfflineRideState.Failed).reason)
    }

    @Test
    fun `request without a session fails with auth_required`() = runBlocking {
        val vm = vm(consentOn = true, seededSession = false)
        vm.request()
        val ride = awaitState(vm)
        assertTrue("got $ride", ride is OfflineRideState.Failed)
        assertEquals("auth_required", (ride as OfflineRideState.Failed).reason)
    }

    @Test
    fun `full gateway loop - consented rider gets a REAL quote into the timeline`() = runBlocking {
        val vm = vm(consentOn = true, seededSession = true)
        seedEstimate(vm, 190.0, 250.0)
        vm.request()
        val ride = awaitState(vm)
        assertTrue("expected QuoteReady, got $ride", ride is OfflineRideState.QuoteReady)
        val quote = ride as OfflineRideState.QuoteReady
        assertEquals("EUR", quote.currency)
        assertEquals(25.0, quote.amount, 0.001)
        assertTrue(quote.expiresAtMs > System.currentTimeMillis())
        assertTrue(QuoteCountdown.remainingSec(quote.expiresAtMs, System.currentTimeMillis()) > 0)
        // The identity persisted (restart-stable blob).
        assertTrue(inMemoryState.isNotEmpty())
    }
}
