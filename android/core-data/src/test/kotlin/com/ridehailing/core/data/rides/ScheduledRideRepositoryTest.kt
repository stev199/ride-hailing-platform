package com.ridehailing.core.data.rides

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.ridehailing.core.data.network.ApiClientFactory
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.ScheduledRideDto
import com.ridehailing.core.data.pricing.FareBundleCache
import com.ridehailing.core.data.pricing.FareBundleEnvelopeDto
import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.SessionStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * P8-3 scheduled-rides repository on plain JVM (MockEngine wire, SessionStore +
 * FareBundleCache DataStores; NO Room - the intent surface is server-owned, honest
 * online-only v1). Pins: the schedule POST body shape (pickup/dropoff names ride the
 * draft labels), list/reschedule/cancel round-trips, VERBATIM error surfacing
 * (scheduled_too_soon) and the scheduling section decode from the signed bundle.
 */
class ScheduledRideRepositoryTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private lateinit var tmp: TemporaryFolder
    private lateinit var scope: CoroutineScope
    private lateinit var sessionFile: File
    private lateinit var fareFile: File
    private lateinit var sessions: SessionStore
    private lateinit var cache: FareBundleCache

    /** Fixed clock: 2024-11-25T12:00:00Z. */
    private val fixedClock: Clock = Clock.fixed(Instant.ofEpochSecond(1_732_540_800), ZoneOffset.UTC)

    private data class FakeResponse(val status: Int, val text: String)

    private var responder: suspend (method: String, path: String, body: String) -> FakeResponse = { _, _, _ ->
        throw AssertionError("unexpected request")
    }

    private fun bodyText(body: io.ktor.client.request.HttpRequestData): String =
        (body.body as? TextContent)?.text ?: ""

    private fun client(): HttpClient = ApiClientFactory.create(
        engine = MockEngine { request ->
            val raw = responder(request.method.value, request.url.encodedPath, bodyText(request))
            respond(
                content = ByteReadChannel(raw.text),
                status = HttpStatusCode.fromValue(raw.status),
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    )

    @Before
    fun setUp() {
        tmp = tmpFolder
        tmp.create()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        sessionFile = File(tmp.root, "session_sched_test.preferences_pb")
        fareFile = File(tmp.root, "farebundle_sched_test.preferences_pb")
        // ONE DataStore instance per file for the whole test (second instance throws).
        sessions = SessionStore(
            PreferenceDataStoreFactory.create(scope = scope) { sessionFile },
        )
        cache = FareBundleCache(
            PreferenceDataStoreFactory.create(scope = scope) { fareFile },
            clockMs = { fixedClock.millis() },
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        tmp.delete()
    }

    private fun newRepo(http: HttpClient): ScheduledRideRepository {
        val auth = AuthRepository(http, sessions)
        return ScheduledRideRepository(
            auth = auth,
            http = http,
            fareCache = cache,
            bundleFetcher = com.ridehailing.core.data.pricing.FareBundleFetcher(http, cache),
        )
    }

    private val draft = RideDraft(
        pickupLabel = "Hotel gate", pickupLat = 43.7384, pickupLng = 7.4246,
        dropoffLabel = "Airport T1", dropoffLat = 43.7543, dropoffLng = 7.4312,
        city = "monaco", rideType = "standard", paymentMethod = "CASH", note = "gate 12",
    )

    private fun schedJson(id: String, status: String = "SCHEDULED") = """
        {"id":"$id","status":"$status","city":"monaco","rideType":"standard","paymentMethod":"CASH",
         "note":"gate 12","pickupLat":43.7384,"pickupLon":7.4246,"dropoffLat":43.7543,"dropoffLon":7.4312,
         "pickupName":"Hotel gate","dropoffName":"Airport T1","scheduledForEpochSec":1732551600,
         "rideId":null,"attempts":0,"reminderSent":false,
         "createdAtEpochSec":1732540800,"updatedAtEpochSec":1732540800}
    """.trimIndent()

    private suspend fun signIn(http: HttpClient) {
        sessions.save(Session(accessToken = "tok-1", refreshToken = "ref-1", userId = "u1", phone = null))
        responder = { _, _, _ -> FakeResponse(500, """{"code":"http_500","message":"boom"}""") }
    }

    @Test
    fun `schedule posts the intent and decodes the server row`() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        var seenBody = ""
        responder = { method, path, body ->
            seenBody = body
            when {
                method == "POST" && path == "/v1/scheduled-rides" -> FakeResponse(201, schedJson("sr-1"))
                else -> FakeResponse(500, """{"code":"http_500","message":"boom"}""")
            }
        }
        val out = repo.schedule(draft, scheduledForEpochSec = 1_732_551_600)
        assertTrue("got $out", out.isSuccess)
        val sr = out.getOrThrow()
        assertEquals("sr-1", sr.id)
        assertEquals("SCHEDULED", sr.status)
        assertNull("no real ride at creation", sr.rideId)
        // The POST body carries the draft labels as pickup/dropoff names + the window target.
        assertTrue("$seenBody", seenBody.contains("\"scheduledForEpochSec\":1732551600"))
        assertTrue("$seenBody", seenBody.contains("\"pickupName\":\"Hotel gate\""))
        assertTrue("$seenBody", seenBody.contains("\"city\":\"monaco\""))
    }

    @Test
    fun `window errors surface verbatim (scheduled_too_soon)`() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        responder = { method, path, _ ->
            if (method == "POST" && path == "/v1/scheduled-rides") {
                FakeResponse(400, """{"code":"scheduled_too_soon","message":"too soon"}""")
            } else {
                FakeResponse(500, """{"code":"http_500","message":"boom"}""")
            }
        }
        val out = repo.schedule(draft, scheduledForEpochSec = 1_732_540_860)
        assertTrue(out.isFailure)
        assertEquals("scheduled_too_soon", (out.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun `list - reschedule - cancel round-trip against the three endpoints`() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        var rescheduleBody = ""
        responder = { method, path, body ->
            when {
                method == "GET" && path == "/v1/scheduled-rides" ->
                    FakeResponse(200, """{"scheduledRides":[${schedJson("sr-1")},${schedJson("sr-2", "DISPATCHED")}],"limit":20,"offset":0}""")
                method == "PATCH" && path == "/v1/scheduled-rides/sr-1" -> {
                    rescheduleBody = body
                    FakeResponse(200, schedJson("sr-1"))
                }
                method == "POST" && path == "/v1/scheduled-rides/sr-1/cancel" ->
                    FakeResponse(200, schedJson("sr-1", "CANCELLED_BY_RIDER"))
                method == "POST" && path == "/v1/scheduled-rides/sr-2/cancel" ->
                    FakeResponse(409, """{"code":"scheduled_not_cancellable","message":"nope"}""")
                else -> FakeResponse(500, """{"code":"http_500","message":"boom"}""")
            }
        }
        val list = repo.list().getOrThrow()
        assertEquals(listOf("sr-1", "sr-2"), list.map { it.id })
        assertEquals("DISPATCHED", list[1].status)

        val rescheduled = repo.reschedule("sr-1", 1_732_555_200).getOrThrow()
        assertEquals("sr-1", rescheduled.id)
        assertTrue("$rescheduleBody", rescheduleBody.contains("\"scheduledForEpochSec\":1732555200"))

        val cancelled = repo.cancel("sr-1").getOrThrow()
        assertEquals("CANCELLED_BY_RIDER", cancelled.status)

        // Post-dispatch cancel -> 409 verbatim.
        val refused = repo.cancel("sr-2")
        assertTrue(refused.isFailure)
        assertEquals("scheduled_not_cancellable", (refused.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun `schedulingConfig decodes the bundle section - older bundles yield null`() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        // v1 bundle WITHOUT the scheduling section -> null (generic UI text).
        assertNull(repo.schedulingConfig())
        // v2 bundle WITH the scheduling section -> decoded values.
        cache.save(envelopeWithScheduling(), signatureVerified = null)
        val cfg = repo.schedulingConfig()
        assertNotNull(cfg)
        assertEquals(900L, cfg!!.minLeadTimeSec)
        assertEquals(14L, cfg.maxHorizonDays)
        assertEquals(300L, cfg.dispatchLeadTimeSec)
        assertEquals(8, cfg.maxAttempts)
    }

    /** Bundle fixture (v2) carrying the P8-3 scheduling section at ROOT level. */
    private fun envelopeWithScheduling(version: Long = 2) = FareBundleEnvelopeDto(
        version = version,
        issuedAtEpochSec = fixedClock.instant().epochSecond,
        config = """{"fares":{"cities":{"monaco":{"currency":"EUR","rideTypes":{"standard":{""" +
            """"base":2.5,"perKm":1.8,"perMinute":0.45,"minimumFare":8.0,"bookingFee":1.5,""" +
            """"cancelFee":3.0,"waitFeePerMinute":0.5,"night":{"multiplier":1.0,"startHourUtc":0,"endHourUtc":0},""" +
            """"peak":{"multiplier":1.0,"startHourUtc":0,"endHourUtc":0}}}}},""" +
            """"straightLine":{"detourFactor":1.3,"assumedAvgSpeedKmh":22.0},""" +
            """"quote":{"validitySeconds":90,"mode":"upfront_locked","meteredCapMultiplier":1.5}""" +
            "},\"scheduling\":{\"minLeadTimeSec\":900,\"maxHorizonDays\":14," +
            "\"dispatchLeadTimeSec\":300,\"maxAttempts\":8}" +
            "}",
        signature = "00",
        publicKey = "00",
    )
}
