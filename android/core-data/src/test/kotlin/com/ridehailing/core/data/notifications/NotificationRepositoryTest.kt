package com.ridehailing.core.data.notifications

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.ridehailing.core.data.network.ApiClientFactory
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.NotificationPrefsDto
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P9-1 notification repository on plain JVM (MockEngine for the wire -
 * SupportRepositoryTest pattern; Robolectric only for the DataStore file). Pins:
 * the list query (limit=25&offset=0, only=UNREAD appended when asked), the read
 * receipt POST path, read-all, the prefs PUT wire shape (categories sorted),
 * typed auth_required BEFORE any network, the VERBATIM 409 already_read + 400
 * invalid_quiet_hours, and the client-mirror validators.
 *
 * Lesson (pinned from the r45b review): the repository returns Result - tests
 * unwrap DIRECTLY (isSuccess/getOrThrow/exceptionOrNull); an extra runCatching
 * would see a nested success and the assertions would lie.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationRepositoryTest {
    private lateinit var tmp: TemporaryFolder
    private lateinit var scope: CoroutineScope
    private lateinit var sessions: SessionStore

    private data class FakeResponse(val status: Int, val text: String)

    private var responder: suspend (method: String, path: String, body: String) -> FakeResponse = { _, _, _ ->
        throw AssertionError("unexpected request")
    }

    private fun bodyText(request: HttpRequestData): String =
        (request.body as? TextContent)?.text ?: ""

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
        sessions = SessionStore(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "session.preferences_pb") },
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        tmp.delete()
    }

    private fun repo(): NotificationRepository = NotificationRepository(client(), AuthRepository(client(), sessions))

    private suspend fun signIn() {
        sessions.save(Session(accessToken = "tok-1", refreshToken = "r", userId = "u1", phone = null))
    }

    @Test
    fun `auth_required is typed BEFORE any network when signed out`() = runBlocking {
        // Deliberately NO session: any request would blow up the MockEngine responder.
        val r = repo().inbox()
        assertFalse(r.isSuccess)
        assertEquals("auth_required", (r.exceptionOrNull() as ApiRequestException).error.code)
        val p = repo().putPreferences(setOf("RIDES"), 0, 0)
        assertEquals("auth_required", (p.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun `inbox requests the D49 page and appends only=UNREAD when asked`() = runBlocking {
        signIn()
        var sentPath = ""
        val list = """{"notifications":[{"id":"n-1","category":"SUPPORT","title":"Ticket answered","body":"b","rideId":null,"ticketId":"t-1","readAtEpochSec":null,"createdAtEpochSec":1732540800}],"unread":1,"limit":25,"offset":0}"""
        responder = { _, path, _ ->
            sentPath = path
            FakeResponse(200, list)
        }
        val r = repo().inbox()
        assertTrue("res should succeed: ${r.exceptionOrNull()}", r.isSuccess)
        assertEquals("/v1/notifications?limit=25&offset=0", sentPath)
        assertEquals(1, r.getOrThrow().notifications.size)
        assertEquals(1, r.getOrThrow().unread)
        assertEquals(null, r.getOrThrow().notifications[0].readAtEpochSec)

        val unread = repo().inbox(onlyUnread = true)
        assertTrue("unread res should succeed: ${unread.exceptionOrNull()}", unread.isSuccess)
        assertEquals("/v1/notifications?limit=25&offset=0&only=UNREAD", sentPath)
    }

    @Test
    fun `markRead posts the receipt path and a double read answers 409 already_read VERBATIM`() = runBlocking {
        signIn()
        var sentPath = ""
        responder = { _, path, _ ->
            sentPath = path
            FakeResponse(409, """{"code":"already_read","message":"Read receipt refused: already_read","traceId":null}""")
        }
        val r = repo().markRead("n-1")
        assertFalse(r.isSuccess)
        assertEquals("/v1/notifications/n-1/read", sentPath)
        assertEquals("already_read", (r.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun `markAllRead posts the bulk path and parses the marked count`() = runBlocking {
        signIn()
        var sentPath = ""
        responder = { _, path, _ ->
            sentPath = path
            FakeResponse(200, """{"marked":3}""")
        }
        val r = repo().markAllRead()
        assertTrue("res should succeed: ${r.exceptionOrNull()}", r.isSuccess)
        assertEquals("/v1/notifications/read-all", sentPath)
        assertEquals(3, r.getOrThrow().marked)
    }

    @Test
    fun `putPreferences sends the D75 full-replace shape (categories sorted) and parses the echo`() = runBlocking {
        signIn()
        var sentBody = ""
        var sentMethod = ""
        responder = { method, _, body ->
            sentMethod = method
            sentBody = body
            FakeResponse(
                200,
                """{"categories":["RIDES","SAFETY"],"quietStartHour":22,"quietEndHour":7,"updatedAtEpochSec":1732540800}""",
            )
        }
        val r = repo().putPreferences(setOf("SAFETY", "RIDES"), 22, 7)
        assertTrue("res should succeed: ${r.exceptionOrNull()}", r.isSuccess)
        assertEquals("PUT", sentMethod)
        assertTrue("categories missing: $sentBody", sentBody.contains("\"categories\":[\"RIDES\",\"SAFETY\"]"))
        assertTrue("start missing: $sentBody", sentBody.contains("\"quietStartHour\":22"))
        assertTrue("end missing: $sentBody", sentBody.contains("\"quietEndHour\":7"))
        val prefs: NotificationPrefsDto = r.getOrThrow()
        assertEquals(22, prefs.quietStartHour)
        assertEquals(7, prefs.quietEndHour)
    }

    @Test
    fun `invalid quiet hours surface VERBATIM (invalid_quiet_hours)`() = runBlocking {
        signIn()
        responder = { _, _, _ ->
            FakeResponse(400, """{"code":"invalid_quiet_hours","message":"Preferences refused: invalid_quiet_hours","traceId":null}""")
        }
        val r = repo().putPreferences(setOf("RIDES"), 24, 0)
        assertFalse(r.isSuccess)
        assertEquals("invalid_quiet_hours", (r.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun `client-mirror validators - categories subset, quiet hours 0 to 23`() {
        assertFalse(NotificationRepository.isValidCategories(emptySet()))
        assertFalse(NotificationRepository.isValidCategories(setOf("BOGUS")))
        assertTrue(NotificationRepository.isValidCategories(setOf("RIDES", "CHAT", "SUPPORT", "SAFETY")))
        assertFalse(NotificationRepository.isValidQuietHours(24, 0))
        assertFalse(NotificationRepository.isValidQuietHours(0, -1))
        assertTrue(NotificationRepository.isValidQuietHours(22, 7))
        assertTrue("start == end disables the window - legal", NotificationRepository.isValidQuietHours(9, 9))
        assertEquals(25, NotificationRepository.PAGE_SIZE)
        assertEquals(listOf("RIDES", "CHAT", "SUPPORT", "SAFETY"), NotificationRepository.CATEGORIES)
    }
}
