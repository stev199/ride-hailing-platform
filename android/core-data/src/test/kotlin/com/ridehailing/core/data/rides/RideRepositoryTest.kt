package com.ridehailing.core.data.rides

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.ridehailing.core.data.db.AppDatabase
import com.ridehailing.core.data.db.statusFromServer
import com.ridehailing.core.data.network.DriverQuoteDto
import com.ridehailing.core.data.network.DriverRideDto
import com.ridehailing.core.data.network.DriverRideListDto
import com.ridehailing.core.data.network.FareBreakdownDto
import com.ridehailing.core.data.network.FareEstimateResponseDto
import com.ridehailing.core.data.network.MyRatingDto
import com.ridehailing.core.data.network.RideDto
import com.ridehailing.core.data.network.RideListDto
import com.ridehailing.core.data.network.RideTypeEstimateDto
import com.ridehailing.core.data.network.ReportCategory
import com.ridehailing.core.data.network.QuoteDto
import com.ridehailing.core.data.network.ApiClientFactory
import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.pricing.FareBundleCache
import com.ridehailing.core.data.pricing.FareBundleEnvelopeDto
import com.ridehailing.core.data.pricing.FareEstimator
import com.ridehailing.core.data.pricing.CachedRoute
import com.ridehailing.core.data.pricing.RideTypeEstimate
import com.ridehailing.core.data.pricing.FareMath
import com.ridehailing.core.data.pricing.OfflineEstimateOutcome
import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.SessionStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P4-4 rides repository end-to-end on plain JVM (Robolectric for Room + DataStore,
 * MockEngine for the wire - AuthRepositoryTest pattern). Pins the offline-first book
 * path (local truth -> outbox -> server ack backfill), estimate server-first with
 * route caching + offline fallback, cancel status flip, and history dedupe by serverId.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RideRepositoryTest {
    private lateinit var tmp: TemporaryFolder
    private lateinit var scope: CoroutineScope
    private lateinit var db: AppDatabase
    private lateinit var sessionFile: File
    private lateinit var fareFile: File
    private lateinit var sessions: SessionStore
    private lateinit var cache: FareBundleCache

    /** Fixed clock: 2024-11-25T12:00:00Z. */
    private val fixedClock: Clock = Clock.fixed(Instant.ofEpochSecond(1_732_540_800), ZoneOffset.UTC)

    private data class FakeResponse(val status: Int, val text: String, val contentType: String = "application/json")

    /** P8-1: the responder also sees the (possibly absent) JSON body of each request. */
    private var responder: suspend (method: String, path: String, body: String) -> FakeResponse = { _, _, _ ->
        throw AssertionError("unexpected request")
    }

    /** Serialized request body text when the client sent one (ContentNegotiation -> TextContent). */
    private fun bodyText(request: HttpRequestData): String =
        (request.body as? TextContent)?.text ?: ""

    private fun client(): HttpClient = ApiClientFactory.create(
        engine = MockEngine { request ->
            val raw = responder(request.method.value, request.url.encodedPath, bodyText(request))
            respond(
                content = ByteReadChannel(raw.text),
                status = HttpStatusCode.fromValue(raw.status),
                headers = headersOf(HttpHeaders.ContentType, raw.contentType),
            )
        },
    )

    @Before
    fun setUp() {
        tmp = TemporaryFolder()
        tmp.create()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sessionFile = File(tmp.root, "session_test.preferences_pb")
        fareFile = File(tmp.root, "farebundle_test.preferences_pb")
        // ONE DataStore instance per file for the whole test (a second instance on the
        // same file throws "multiple DataStores active").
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
        db.close()
        scope.cancel()
        tmp.delete()
    }

    private fun newRepo(http: HttpClient): RideRepository {
        val auth = AuthRepository(http, sessions)
        return RideRepository(
            dao = db.rideDao(),
            outbox = com.ridehailing.core.data.outbox.OutboxRepository(
                db.outboxDao(), fixedClock,
            ),
            auth = auth,
            http = http,
            fareCache = cache,
            bundleFetcher = com.ridehailing.core.data.pricing.FareBundleFetcher(http, cache),
            estimator = FareEstimator(cache, clockMs = { fixedClock.millis() }),
            ridesTransport = RidesOutboxTransport(http, auth, db, fixedClock),
            clock = fixedClock,
        )
    }

    private suspend fun signIn(http: HttpClient) {
        sessions.save(Session(accessToken = "tok-1", refreshToken = "ref-1", userId = "u1", phone = null))
        // Seed the fare bundle so the offline estimator has config (signature skip = null).
        cache.save(signedEnvelope(), signatureVerified = null)
        // Silence the wire unless a test overrides the responder below.
        responder = { method, path, _ ->
            when {
                method == "POST" && path == "/v1/rides" -> FakeResponse(201, rideJson("srv-1", "REQUESTED"))
                method == "POST" && path == "/v1/rides/estimate" ->
                    FakeResponse(200, estimateJson())
                method == "POST" && path == "/v1/rides/srv-1/cancel" ->
                    FakeResponse(200, rideJson("srv-1", "CANCELLED_BY_RIDER"))
                method == "GET" && path == "/v1/rides" ->
                    FakeResponse(200, historyJson())
                else -> FakeResponse(500, """{"code":"http_500","message":"boom"}""")
            }
        }
        Unit
    }

    private fun signedEnvelope(version: Long = 1, includeCancellation: Boolean = false) = FareBundleEnvelopeDto(
        version = version,
        issuedAtEpochSec = fixedClock.instant().epochSecond,
        config = """{"fares":{"cities":{"monaco":{"currency":"EUR","rideTypes":{"standard":{""" +
            """"base":2.5,"perKm":1.8,"perMinute":0.45,"minimumFare":8.0,"bookingFee":1.5,""" +
            """"cancelFee":3.0,"waitFeePerMinute":0.5,"night":{"multiplier":1.0,"startHourUtc":0,"endHourUtc":0},""" +
            """"peak":{"multiplier":1.0,"startHourUtc":0,"endHourUtc":0}}}}},""" +
            """"straightLine":{"detourFactor":1.3,"assumedAvgSpeedKmh":22.0},""" +
            """"quote":{"validitySeconds":90,"mode":"upfront_locked","meteredCapMultiplier":1.5}""" +
            // P8-1: optional cancellation section at ROOT level (v2 fixture for the
            // parse test) - the braces close fares BEFORE the section is appended.
            (if (includeCancellation) {
                "},\"cancellation\":{\"freeCancelWindowSec\":120,\"riderReasons\":" +
                    "[\"change_of_plans\",\"driver_delayed\"],\"driverReasons\":[\"traffic_jam\"]}"
            } else {
                "}"
            }) +
            "}",
        signature = "00",
        publicKey = "00",
    )

    private fun quote() = QuoteDto(
        amountMinor = 1882, currency = "EUR", mode = "upfront_locked",
        meteredCapMinor = 2823, issuedAtEpochSec = 1_732_540_800,
        validUntilEpochSec = 1_732_540_890, payload = "{}", signature = "aa", publicKeyHex = "bb",
    )

    private fun rideJson(id: String, status: String, myRating: MyRatingDto? = null): String {
        val dto = RideDto(
            id = id, status = status, city = "monaco", rideType = "standard",
            paymentMethod = "CASH", note = null,
            pickupLat = 43.7384, pickupLon = 7.4246, dropoffLat = 43.7543, dropoffLon = 7.4312,
            pickupName = "Pickup", dropoffName = "Dropoff", quote = quote(),
            cancelFeeMinor = 300, createdAtEpochSec = 1_732_540_800, updatedAtEpochSec = 1_732_540_800,
            myRating = myRating,
        )
        return ApiJson.encodeToString(RideDto.serializer(), dto)
    }

    private fun estimateJson(): String {
        val dto = FareEstimateResponseDto(
            city = "monaco", routeSource = "osrm", distanceMeters = 5234.5, durationSeconds = 720.0,
            estimates = listOf(
                RideTypeEstimateDto(
                    rideType = "standard", currency = "EUR",
                    lowTotal = 18.82, highTotal = 18.82, surgeMultiplier = 1.0, surgeReason = null,
                    breakdown = FareBreakdownDto(
                        base = 2.5, distanceCost = 9.42, timeCost = 5.4,
                        surgeMultiplier = 1.0, surgeReason = null, minimumApplied = false,
                        bookingFee = 1.5, total = 18.82,
                    ),
                ),
            ),
        )
        return ApiJson.encodeToString(FareEstimateResponseDto.serializer(), dto)
    }

    private fun historyJson(): String {
        val dto = RideListDto(
            rides = listOf(
                RideDto(
                    id = "srv-1", status = "REQUESTED", city = "monaco", rideType = "standard",
                    paymentMethod = "CASH", note = null,
                    pickupLat = 43.7384, pickupLon = 7.4246, dropoffLat = 43.7543, dropoffLon = 7.4312,
                    pickupName = "Pickup", dropoffName = "Dropoff", quote = quote(),
                    cancelFeeMinor = 300, createdAtEpochSec = 1_732_540_800,
                    updatedAtEpochSec = 1_732_540_800,
                ),
                RideDto(
                    id = "srv-2", status = "COMPLETED", city = "monaco", rideType = "van",
                    paymentMethod = "CASH", note = null,
                    pickupLat = 43.74, pickupLon = 7.42, dropoffLat = 43.75, dropoffLon = 7.43,
                    pickupName = "Old", dropoffName = "Trip",
                    quote = quote().copy(amountMinor = 2426), cancelFeeMinor = 0,
                    createdAtEpochSec = 1_732_400_000, updatedAtEpochSec = 1_732_400_500,
                ),
            ),
            limit = 20, offset = 0,
        )
        return ApiJson.encodeToString(RideListDto.serializer(), dto)
    }

    private fun driverHistoryJson(): String {
        val dto = DriverRideListDto(
            rides = listOf(
                DriverRideDto(
                    id = "drv-srv-1", status = "REQUESTED", city = "monaco", rideType = "standard",
                    paymentMethod = "CASH", note = null,
                    pickupLat = 43.7384, pickupLon = 7.4246, dropoffLat = 43.7543, dropoffLon = 7.4312,
                    pickupName = "Pickup", dropoffName = "Dropoff",
                    quote = DriverQuoteDto(
                        amountMinor = 1200, currency = "EUR", mode = "STRAIGHT_LINE",
                        meteredCapMinor = 5000, validUntilEpochSec = 1_732_550_800,
                    ),
                    cancelFeeMinor = 300,
                    createdAtEpochSec = 1_732_540_800, updatedAtEpochSec = 1_732_540_800,
                    chargeAmountMinor = 1200,
                ),
                DriverRideDto(
                    id = "drv-srv-2", status = "COMPLETED", city = "monaco", rideType = "van",
                    paymentMethod = "CASH", note = null,
                    pickupLat = 43.74, pickupLon = 7.42, dropoffLat = 43.75, dropoffLon = 7.43,
                    pickupName = "Old", dropoffName = "Trip",
                    quote = DriverQuoteDto(
                        amountMinor = 2426, currency = "EUR", mode = "STRAIGHT_LINE",
                        meteredCapMinor = 5000, validUntilEpochSec = 1_732_550_800,
                    ),
                    cancelFeeMinor = 0,
                    createdAtEpochSec = 1_732_400_000, updatedAtEpochSec = 1_732_400_500,
                    chargeAmountMinor = 2426,
                ),
            ),
            limit = 20, offset = 0,
        )
        return ApiJson.encodeToString(DriverRideListDto.serializer(), dto)
    }

    private val draft = RideDraft(
        pickupLabel = "Pickup", pickupLat = 43.7384, pickupLng = 7.4246,
        dropoffLabel = "Dropoff", dropoffLat = 43.7543, dropoffLng = 7.4312,
        city = "monaco", rideType = "standard",
    )

    @Test
    fun book_online_backfillsServerIdAndSignedQuote() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        val entity = db.rideDao().byId(rideId)
        val rows = db.outboxDao().observeUnsent().first()
        assertTrue(
            "serverId not backfilled; outbox rows=${rows.joinToString { "${it.type}/${it.state}/${it.lastError}" }}",
            entity != null && entity!!.serverId == "srv-1",
        )
        assertEquals("REQUESTED", entity!!.status.name)
        assertEquals(1882L, entity.fareMinor)
        assertEquals("EUR", entity.currency)
        assertNotNull(db.rideDao().byServerId("srv-1"))
    }

    @Test
    fun book_offline_keepsLocalTruthWithoutServerId() = runTest {
        val http = client()
        signIn(http)
        responder = { _, _, _ -> throw java.io.IOException("offline") }
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        val entity = db.rideDao().byId(rideId)
        assertNotNull(entity)
        assertNull("local truth first - no server id until a drain acks", entity!!.serverId)
        assertEquals("REQUESTED", entity.status.name)
    }

    @Test
    fun clearLocalRides_wipesActiveRowsForTheNextSession() = runTest {
        // r49l: trip rows are PER-USER - SessionViewModel.logout wipes them so a shared
        // device never leaks the previous user's active trips into the next session's
        // active-trips list (run 46495101941: a sibling class's leftover ACCEPTED ride
        // grew the booking column and clipped booking_pickup off-window).
        val http = client()
        signIn(http)
        responder = { _, _, _ -> throw java.io.IOException("offline") }
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        assertEquals(1, db.rideDao().activeRides().first().size)
        repo.clearLocalRides()
        assertTrue(
            "active trips must be empty after the sign-out wipe",
            db.rideDao().activeRides().first().isEmpty(),
        )
        assertNull("the ride row itself must be gone", db.rideDao().byId(rideId))
    }

    @Test
    fun estimate_online_cachesRouteForTheOfflineEstimator() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val out = repo.estimate(43.7384, 7.4246, 43.7543, 7.4312, "monaco")
        assertTrue("got $out", out is EstimateOutcome.Online)
        out as EstimateOutcome.Online
        assertEquals("osrm", out.response.routeSource)
        assertEquals(18.82, out.response.estimates[0].lowTotal, 0.0)
        val cached = cache.routeFor(43.7384, 7.4246, 43.7543, 7.4312)
        assertNotNull("estimate must cache the route for offline reuse", cached)
        assertEquals(5234.5, cached!!.distanceMeters, 0.0)
    }

    @Test
    fun estimate_offline_fallsBackToCachedRouteThenStraightLine() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        // Break ONLY the estimate endpoint (network down): bundle stays cached.
        responder = { method, path, _ ->
            if (method == "POST" && path == "/v1/rides/estimate") {
                throw java.io.IOException("offline")
            }
            FakeResponse(500, """{"code":"http_500","message":"boom"}""")
        }
        val out = repo.estimate(43.7384, 7.4246, 43.7543, 7.4312, "monaco")
        assertTrue("got $out", out is EstimateOutcome.Offline)
        out as EstimateOutcome.Offline
        // No cached route yet for this pair? There IS one from the Online cache above
        // only if estimateOnline ran first - here none was saved, so straight-line.
        assertEquals("straight_line", out.result.routeSource)
        assertEquals(
            FareMath.haversineMeters(43.7384, 7.4246, 43.7543, 7.4312) * 1.3,
            out.result.distanceMeters, 0.0,
        )
        // Now seed a cached route for the SAME pair -> offline estimator reuses it.
        cache.saveRoute(
            CachedRoute(
                pickupLat = 43.7384, pickupLon = 7.4246,
                dropoffLat = 43.7543, dropoffLon = 7.4312,
                distanceMeters = 5234.5, durationSeconds = 720.0,
                cachedAtEpochSec = fixedClock.instant().epochSecond,
            ),
        )
        val out2 = repo.estimate(43.7384, 7.4246, 43.7543, 7.4312, "monaco")
        assertTrue(out2 is EstimateOutcome.Offline)
        assertEquals("cached_route", (out2 as EstimateOutcome.Offline).result.routeSource)
        val rows = out2.result.estimates
        assertEquals("standard", rows[0].rideType)
        assertEquals(18.82, rows[0].lowTotal, 0.0)
    }

    @Test
    fun cancel_flipsLocalStatusThroughTheServerMapping() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        repo.cancel(rideId).getOrThrow()
        val entity = db.rideDao().byId(rideId)!!
        assertEquals(statusFromServer("CANCELLED_BY_RIDER"), entity.status)
        assertEquals("CANCELLED", entity.status.name)
    }

    @Test
    fun cancel_withCatalogReason_sendsTheOptionalBody() = runTest {
        val http = client()
        signIn(http)
        var sentBody: String? = null
        responder = { method, path, body ->
            if (method == "POST" && path == "/v1/rides/srv-1/cancel") sentBody = body
            FakeResponse(200, rideJson("srv-1", "CANCELLED_BY_RIDER"))
        }
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        repo.cancel(rideId, "change_of_plans").getOrThrow()
        assertEquals("""{"reason":"change_of_plans"}""", sentBody)
    }

    @Test
    fun cancel_emptyCatalog_sendsNoBodyAtAll() = runTest {
        val http = client()
        signIn(http)
        var sentBody: String? = null
        responder = { method, path, body ->
            if (method == "POST" && path == "/v1/rides/srv-1/cancel") sentBody = body
            FakeResponse(200, rideJson("srv-1", "CANCELLED_BY_RIDER"))
        }
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        repo.cancel(rideId, null).getOrThrow()
        // The legacy no-body path stays byte-identical (P8-1 optional-body contract).
        assertEquals("", sentBody)
    }

    @Test
    fun cancel_surfacesVerbatim409And400Codes() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        responder = { _, _, _ ->
            FakeResponse(409, """{"code":"cancel_not_allowed","message":"ride is in progress"}""")
        }
        val refused = repo.cancel(rideId).exceptionOrNull() as ApiRequestException
        assertEquals("cancel_not_allowed", refused.error.code)
        assertEquals("ride is in progress", refused.error.message)
        assertEquals(409, refused.error.httpStatus)
        responder = { _, _, _ ->
            FakeResponse(400, """{"code":"cancel_reason_not_allowed","message":"reason is not in the catalog"}""")
        }
        val badReason = repo.cancel(rideId, "made_up").exceptionOrNull() as ApiRequestException
        assertEquals("cancel_reason_not_allowed", badReason.error.code)
        assertEquals("reason is not in the catalog", badReason.error.message)
        assertEquals(400, badReason.error.httpStatus)
    }

    @Test
    fun cancellationConfig_parsesTheSectionFromTheBundle() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        // The signIn bundle has NO cancellation section (older bundle) -> honest null.
        assertNull(repo.cancellationConfig())
        // A v2 bundle WITH the section (anti-rollback demands a higher version) parses.
        cache.save(signedEnvelope(version = 2, includeCancellation = true), signatureVerified = null)
        val cfg = repo.cancellationConfig()
        assertNotNull(cfg)
        assertEquals(120L, cfg!!.freeCancelWindowSec)
        assertEquals(listOf("change_of_plans", "driver_delayed"), cfg.riderReasons)
        assertEquals(listOf("traffic_jam"), cfg.driverReasons)
    }

    @Test
    fun refreshHistory_dedupesByServerIdAndInsertsUnknownRides() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        repo.refreshHistory()
        // srv-1 already known locally (backfilled) -> ONE row, same local id.
        val local = db.rideDao().byId(rideId)!!
        assertEquals("srv-1", local.serverId)
        // srv-2 unknown -> inserted under its server id.
        assertNotNull(db.rideDao().byId("srv-2"))
        assertEquals(statusFromServer("COMPLETED"), db.rideDao().byId("srv-2")!!.status)
    }

    // ---- P8-2 ratings, tips, reports (verbatim-error contract, B-04) ----

    private fun ratingJson(id: String, stars: Int, tipMinor: Long): String =
        """{"id":"$id","rideId":"srv-1","raterId":"u1","raterRole":"RIDER","rateeId":"driver-1",""" +
            """"stars":$stars,"comment":"great","tipMinor":$tipMinor,"createdAtEpochSec":1732540800}"""

    private fun reportJson(id: String, category: String): String =
        """{"id":"$id","rideId":"srv-1","category":"$category","description":"left a backpack",""" +
            """"status":"OPEN","createdAtEpochSec":1732540800}"""

    @Test
    fun rateRide_postsStarsCommentTip_andParsesThe201Ack() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        // Book with the default responder first (acks srv-1), THEN aim the wire at the
        // rating endpoint - the rider's local ride id resolves to the SERVER id (cancel
        // pattern).
        val rideId = repo.book(draft)
        var sentBody: String? = null
        responder = { method, path, body ->
            if (method == "POST" && path == "/v1/rides/srv-1/rating") sentBody = body
            FakeResponse(201, ratingJson("rat-1", 5, 300))
        }
        val rating = repo.rateRide(rideId, stars = 5, comment = "great", tipMinor = 300).getOrThrow()
        assertTrue(sentBody!!.contains("\"stars\":5"))
        assertTrue(sentBody!!.contains("\"comment\":\"great\""))
        assertTrue(sentBody!!.contains("\"tipMinor\":300"))
        assertEquals("rat-1", rating.id)
        assertEquals("srv-1", rating.rideId)
        assertEquals(5, rating.stars)
        assertEquals("great", rating.comment)
        assertEquals(300L, rating.tipMinor)
        assertEquals("driver-1", rating.rateeId)
    }

    @Test
    fun rateRide_withoutComment_omitsTheKeyAndDefaultsTipZero() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        var sentBody: String? = null
        responder = { _, path, body ->
            if (path == "/v1/rides/srv-1/rating") sentBody = body
            FakeResponse(201, ratingJson("rat-1", 4, 0))
        }
        repo.rateRide(rideId, stars = 4).getOrThrow()
        // Byte-precise wire shape: comment=null folds away (explicitNulls=false) and
        // tipMinor=0 is the DEFAULT (encodeDefaults=false) - the server folds both to
        // null/0, so an untipped rating is byte-identical to a plain rating.
        assertEquals("""{"stars":4}""", sentBody)
    }

    @Test
    fun rateRide_surfacesVerbatim409And400Codes() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        responder = { _, _, _ ->
            FakeResponse(409, """{"code":"already_rated","message":"Rating refused: already_rated"}""")
        }
        val rated = repo.rateRide(rideId, stars = 5).exceptionOrNull() as ApiRequestException
        assertEquals("already_rated", rated.error.code)
        assertEquals(409, rated.error.httpStatus)
        responder = { _, _, _ ->
            FakeResponse(400, """{"code":"invalid_tip","message":"Rating refused: invalid_tip"}""")
        }
        val badTip = repo.rateRide(rideId, stars = 5, tipMinor = -1).exceptionOrNull() as ApiRequestException
        assertEquals("invalid_tip", badTip.error.code)
        assertEquals(400, badTip.error.httpStatus)
        responder = { _, _, _ ->
            FakeResponse(409, """{"code":"rating_not_allowed","message":"Rating refused: rating_not_allowed"}""")
        }
        val notAllowed = repo.rateRide(rideId, stars = 5).exceptionOrNull() as ApiRequestException
        assertEquals("rating_not_allowed", notAllowed.error.code)
    }

    @Test
    fun rateRide_unknownServerRide_surfacesVerbatim404() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        // Offline booking: no serverId. The id falls back AS the server id (driver flow
        // contract) - the server answers 404 ride_not_found VERBATIM.
        responder = { _, _, _ -> throw java.io.IOException("offline") }
        val rideId = repo.book(draft)
        responder = { _, _, _ ->
            FakeResponse(404, """{"code":"ride_not_found","message":"No such ride"}""")
        }
        val refused = repo.rateRide(rideId, stars = 5).exceptionOrNull() as ApiRequestException
        assertEquals("ride_not_found", refused.error.code)
        assertEquals(404, refused.error.httpStatus)
    }

    @Test
    fun reportRide_postsCategoryAndDescription_andParsesThe201Ack() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        var sentBody: String? = null
        responder = { method, path, body ->
            if (method == "POST" && path == "/v1/rides/srv-1/report") sentBody = body
            FakeResponse(201, reportJson("rep-1", "LOST_ITEM"))
        }
        val report = repo.reportRide(rideId, ReportCategory.LOST_ITEM, "left a backpack").getOrThrow()
        assertTrue(sentBody!!.contains("\"category\":\"LOST_ITEM\""))
        assertTrue(sentBody!!.contains("\"description\":\"left a backpack\""))
        assertEquals("rep-1", report.id)
        assertEquals("OPEN", report.status)
    }

    @Test
    fun reportRide_surfacesVerbatim409() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        responder = { _, _, _ ->
            FakeResponse(409, """{"code":"report_not_allowed","message":"Report refused: report_not_allowed"}""")
        }
        val refused = repo.reportRide(rideId, ReportCategory.OTHER, "x")
            .exceptionOrNull() as ApiRequestException
        assertEquals("report_not_allowed", refused.error.code)
        assertEquals(409, refused.error.httpStatus)
    }

    @Test
    fun ratingSummary_parsesAvgAndCount_withNullAvgWhenUnrated() = runTest {
        val http = client()
        signIn(http)
        var called: String? = null
        responder = { method, path, _ ->
            if (method == "GET" && path == "/v1/users/driver-1/rating") {
                called = path
                FakeResponse(200, """{"avg":null,"count":0}""")
            } else {
                FakeResponse(500, """{"code":"http_500","message":"boom"}""")
            }
        }
        val repo = newRepo(http)
        val empty = repo.ratingSummary("driver-1").getOrThrow()
        assertEquals("/v1/users/driver-1/rating", called)
        assertNull(empty.avg)
        assertEquals(0, empty.count)
        responder = { _, _, _ ->
            FakeResponse(200, """{"avg":4.85,"count":13}""")
        }
        val filled = repo.ratingSummary("driver-1").getOrThrow()
        assertEquals(4.85, filled.avg!!, 0.0)
        assertEquals(13, filled.count)
    }

    @Test
    fun rideDetail_parsesTheAdditiveMyRatingField() = runTest {
        val http = client()
        signIn(http)
        val repo = newRepo(http)
        val rideId = repo.book(draft)
        // List-shaped ride (no myRating) first: the additive field defaults to null.
        responder = { method, path, _ ->
            if (method == "GET" && path == "/v1/rides/srv-1") {
                FakeResponse(200, rideJson("srv-1", "COMPLETED"))
            } else {
                FakeResponse(500, """{"code":"http_500","message":"boom"}""")
            }
        }
        assertNull(repo.remoteRide(rideId)?.myRating)
        responder = { _, _, _ ->
            FakeResponse(200, rideJson("srv-1", "COMPLETED", myRating = MyRatingDto(5, "great", 300)))
        }
        val mine = repo.remoteRide(rideId)!!.myRating!!
        assertEquals(5, mine.stars)
        assertEquals("great", mine.comment)
        assertEquals(300L, mine.tipMinor)
    }

    @Test
    fun remoteHistory_ridesTheHistoryPathWithFilters_whenAnyIsSet() = runTest {
        // The shared responder only sees encodedPath - the QUERY is the assertion
        // target here, so this test rides its own MockEngine capturing the full URL.
        val captured = mutableListOf<String>()
        val http = ApiClientFactory.create(engine = MockEngine { request ->
            captured.add(request.url.encodedPathAndQuery)
            respond(
                content = ByteReadChannel(historyJson()),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        })
        val repo = newRepo(http)
        signIn(http)
        repo.remoteHistory(status = "COMPLETED", type = "van", fromSec = 100, toSec = 200)
        val path = captured.single()
        assertTrue("filtered sync rides the history endpoint: $path", path.startsWith("/v1/rides/history?"))
        assertTrue(path, path.contains("status=COMPLETED") && path.contains("type=van"))
        assertTrue(path, path.contains("from=100") && path.contains("to=200"))
        // The rows still upsert into Room (srv-2 COMPLETED van lands).
        val rows = repo.history().first()
        assertTrue("filtered rows land in Room", rows.any { it.serverId == "srv-2" })
    }

    @Test
    fun remoteHistory_withoutFilters_keepsThePlainRidesPath() = runTest {
        val captured = mutableListOf<String>()
        val http = ApiClientFactory.create(engine = MockEngine { request ->
            captured.add(request.url.encodedPathAndQuery)
            respond(
                content = ByteReadChannel(historyJson()),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        })
        val repo = newRepo(http)
        signIn(http)
        repo.remoteHistory()
        assertTrue("no filters = the legacy list path", captured.single().startsWith("/v1/rides?"))
    }

    @Test
    fun driverRemoteHistory_ridesTheDriverHistoryPathAndUpsertsRows() = runTest {
        // r52f driver half of the P9-5 history slice: ANY caller goes straight to
        // /v1/driver/rides/history (no legacy path - the endpoint needs no filter),
        // the query carries the chosen filters + the D49 paging defaults, and the
        // DriverRideListDto rows upsert into the SAME Room store the UI filters.
        val captured = mutableListOf<String>()
        val http = ApiClientFactory.create(engine = MockEngine { request ->
            captured.add(request.url.encodedPathAndQuery)
            respond(
                content = ByteReadChannel(driverHistoryJson()),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        })
        val repo = newRepo(http)
        signIn(http)
        repo.driverRemoteHistory(status = "COMPLETED", fromSec = 100)
        val path = captured.single()
        assertTrue(
            "driver sync rides the driver history endpoint: $path",
            path.startsWith("/v1/driver/rides/history?"),
        )
        assertTrue(path, path.contains("status=COMPLETED") && path.contains("from=100"))
        assertTrue(path, path.contains("limit=20") && path.contains("offset=0"))
        val rows = repo.history().first()
        assertTrue("driver rows land in Room", rows.any { it.serverId == "drv-srv-2" })
    }

    @Test
    fun fetchReceipt_parsesThePdfAndMapsTheErrorCodesVerbatim() = runTest {
        val http = client()
        val repo = newRepo(http)
        signIn(http)
        val pdf = "%PDF-1.4 ... RIDE RECEIPT ... %%EOF"
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/rides/srv-2/receipt" ->
                    FakeResponse(200, pdf, contentType = "application/pdf")
                method == "GET" && path == "/v1/rides/srv-1/receipt" ->
                    FakeResponse(409, """{"code":"receipt_not_ready","message":"not completed","traceId":null}""")
                method == "GET" && path.startsWith("/v1/rides/srv-3") ->
                    FakeResponse(403, """{"code":"receipt_forbidden","message":"not yours","traceId":null}""")
                else -> throw AssertionError("unexpected $method $path")
            }
        }
        val ok = repo.fetchReceipt("srv-2")
        assertTrue("COMPLETED ride serves the PDF", ok is RideRepository.ReceiptResult.Pdf)
        val pdfBytes = (ok as RideRepository.ReceiptResult.Pdf).bytes
        assertTrue("the bytes are the PDF", pdfBytes.decodeToString().startsWith("%PDF-1.4"))
        val notReady = repo.fetchReceipt("srv-1")
        assertTrue("verbatim 409 code", notReady is RideRepository.ReceiptResult.Error && notReady.code == "receipt_not_ready")
        val forbidden = repo.fetchReceipt("srv-3")
        assertTrue("verbatim 403 code", forbidden is RideRepository.ReceiptResult.Error && forbidden.code == "receipt_forbidden")
    }
}
