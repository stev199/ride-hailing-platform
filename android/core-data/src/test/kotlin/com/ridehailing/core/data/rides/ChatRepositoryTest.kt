package com.ridehailing.core.data.rides

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.ridehailing.core.data.db.AppDatabase
import com.ridehailing.core.data.db.RideEntity
import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.data.network.ApiClientFactory
import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.ChatMessageDto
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P8-5 chat + share repository on plain JVM (Robolectric for Room, MockEngine for the
 * wire - RideRepositoryTest pattern). Pins: server-id resolution (local row -> serverId,
 * bare server id when no local row), the 201 message parse, transcript query params,
 * the idempotent share mint, and VERBATIM server errors (B-04).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatRepositoryTest {
    private lateinit var tmp: TemporaryFolder
    private lateinit var scope: CoroutineScope
    private lateinit var db: AppDatabase
    private lateinit var sessions: SessionStore

    private data class FakeResponse(val status: Int, val text: String)

    private var responder: suspend (method: String, path: String, body: String) -> FakeResponse = { _, _, _ ->
        throw AssertionError("unexpected request")
    }

    private fun bodyText(request: HttpRequestData): String =
        (request.body as? TextContent)?.text ?: ""

    /** Path + query (encodedPath alone drops the ?after=&limit= part). */
    private fun fullPath(request: HttpRequestData): String {
        val q = request.url.encodedQuery
        return if (q.isNullOrBlank()) request.url.encodedPath
        else "${request.url.encodedPath}?$q"
    }

    private fun client(): HttpClient = ApiClientFactory.create(
        engine = MockEngine { request ->
            val raw = responder(request.method.value, fullPath(request), bodyText(request))
            respond(
                content = ByteReadChannel(raw.text),
                status = HttpStatusCode.fromValue(raw.status),
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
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
        sessions = SessionStore(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "session.preferences_pb") },
        )
    }

    @After
    fun tearDown() {
        db.close()
        scope.cancel()
        tmp.delete()
    }

    private fun repo(http: HttpClient): ChatRepository =
        ChatRepository(http, AuthRepository(http, sessions), db)

    private suspend fun signIn() {
        sessions.save(Session(accessToken = "tok-1", refreshToken = "r", userId = "u1", phone = null))
    }

    private suspend fun seedLocalRide(localId: String, serverId: String) {
        db.rideDao().upsert(
            RideEntity(
                rideId = localId, serverId = serverId, riderId = "u1", driverId = null,
                status = RideStatus.IN_PROGRESS,
                pickupLabel = "Pickup", pickupLat = 43.7384, pickupLng = 7.4246,
                dropoffLabel = "Dropoff", dropoffLat = 43.7543, dropoffLng = 7.4312,
                fareMinor = 1882, currency = "EUR",
                createdAtMs = 1_732_540_800_000, updatedAtMs = 1_732_540_800_000,
            ),
        )
    }

    private fun messageJson(
        id: String,
        seq: Long,
        role: String = "RIDER",
        body: String = "hello",
    ): String = ApiJson.encodeToString(
        ChatMessageDto.serializer(),
        ChatMessageDto(
            id = id, rideId = "srv-1", senderId = "u1", senderRole = role,
            seq = seq, body = body, createdAtEpochSec = 1_732_540_800,
        ),
    )

    @Test
    fun send_localRow_resolvesTheServerId_andParsesThe201() = runBlocking {
        signIn()
        seedLocalRide(localId = "local-1", serverId = "srv-1")
        var sentPath: String? = null
        var sentBody: String? = null
        responder = { _, path, body ->
            sentPath = path
            sentBody = body
            FakeResponse(201, messageJson("m-1", seq = 1))
        }
        val r = repo(client()).send("local-1", "hello")
        assertTrue("got $r", r.isSuccess)
        val msg = r.getOrThrow()
        assertEquals("m-1", msg.id)
        assertEquals(1L, msg.seq)
        assertEquals("RIDER", msg.senderRole)
        assertEquals("/v1/rides/srv-1/chat", sentPath)
        assertEquals("""{"body":"hello"}""", sentBody)
    }

    @Test
    fun send_bareServerId_withoutALocalRow() = runBlocking {
        signIn()
        var sentPath: String? = null
        responder = { _, path, _ ->
            sentPath = path
            FakeResponse(201, messageJson("m-1", seq = 1, role = "DRIVER"))
        }
        val r = repo(client()).send("srv-9", "hi from driver")
        assertTrue("got $r", r.isSuccess)
        assertEquals("/v1/rides/srv-9/chat", sentPath)
    }

    @Test
    fun send_surfacesVerbatimServerErrors() = runBlocking {
        signIn()
        responder = { _, _, _ ->
            FakeResponse(400, """{"code":"chat_too_long","message":"max 500 code points"}""")
        }
        val r = repo(client()).send("srv-1", "x".repeat(501))
        assertTrue(r.isFailure)
        val e = r.exceptionOrNull() as ApiRequestException
        assertEquals("chat_too_long", e.error.code)
        assertEquals("max 500 code points", e.error.message)
    }

    @Test
    fun send_notSignedIn_failsTypedBeforeAnyNetwork() = runBlocking {
        val r = repo(client()).send("srv-1", "hi")
        assertTrue(r.isFailure)
        assertEquals("auth_required", (r.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun transcript_pullsHistory_withQueryParams_andParsesOldestFirst() = runBlocking {
        signIn()
        var sentPath: String? = null
        responder = { method, path, _ ->
            sentPath = path
            assertEquals("GET", method)
            FakeResponse(
                200,
                """{"messages":[${messageJson("m-1", 1)},${messageJson("m-2", 2, "DRIVER")}],""" +
                    """"limit":200,"after":0}""",
            )
        }
        val r = repo(client()).transcript("srv-1", after = 0, limit = 200)
        assertTrue("got $r", r.isSuccess)
        val t = r.getOrThrow()
        assertEquals(2, t.messages.size)
        assertEquals(1L, t.messages[0].seq)
        assertEquals(2L, t.messages[1].seq)
        assertEquals("DRIVER", t.messages[1].senderRole)
        assertEquals(0L, t.after)
        assertEquals("/v1/rides/srv-1/chat?after=0&limit=200", sentPath)
    }

    @Test
    fun transcript_afterCursor_isPassedThrough() = runBlocking {
        signIn()
        var sentPath: String? = null
        responder = { _, path, _ ->
            sentPath = path
            FakeResponse(200, """{"messages":[],"limit":50,"after":7}""")
        }
        val r = repo(client()).transcript("srv-1", after = 7, limit = 50)
        assertTrue("got $r", r.isSuccess)
        assertEquals(0, r.getOrThrow().messages.size)
        assertEquals("/v1/rides/srv-1/chat?after=7&limit=50", sentPath)
    }

    @Test
    fun mintShare_parsesTheToken_andRidesTheSharedRoute() = runBlocking {
        signIn()
        var sentPath: String? = null
        responder = { method, path, body ->
            sentPath = path
            assertEquals("POST", method)
            assertEquals("", body) // mint carries no body
            FakeResponse(201, """{"rideId":"srv-1","shareToken":"${"a".repeat(32)}"}""")
        }
        val r = repo(client()).mintShare("srv-1")
        assertTrue("got $r", r.isSuccess)
        val minted = r.getOrThrow()
        assertEquals("srv-1", minted.rideId)
        assertEquals(32, minted.shareToken.length)
        assertTrue(minted.shareToken.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals("/v1/rides/srv-1/share", sentPath)
    }
}
