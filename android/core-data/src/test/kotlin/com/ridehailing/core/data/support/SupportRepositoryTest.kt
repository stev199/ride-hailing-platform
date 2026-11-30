package com.ridehailing.core.data.support

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.ridehailing.core.data.network.ApiClientFactory
import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.SupportTicketDetailDto
import com.ridehailing.core.data.network.SupportTicketDto
import com.ridehailing.core.data.network.SupportTicketListDto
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P8-7 support repository on plain JVM (MockEngine for the wire - SafetyRepositoryTest
 * pattern; no Room needed, the ticket surface is server-side only). Pins: the create
 * wire shape (trimmed fields, rideId OMITTED when null / present when linked), the
 * list query (limit=25&offset=0), thread parsing oldest-first, typed auth_required
 * BEFORE any network, the VERBATIM 409 ticket_resolved (B-04), and the client-mirror
 * validators (subject 1..200 cp / message 1..500 cp, surrogate pairs count once).
 *
 * Lesson (pinned from the r45b review): the repository returns Result - tests unwrap
 * DIRECTLY (isSuccess/getOrThrow/exceptionOrNull); an extra runCatching would see a
 * nested success and the assertions would lie.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SupportRepositoryTest {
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

    private fun repo(http: HttpClient): SupportRepository =
        SupportRepository(http, AuthRepository(http, sessions))

    private suspend fun signIn() {
        sessions.save(Session(accessToken = "tok-1", refreshToken = "r", userId = "u1", phone = null))
    }

    private fun ticketJson(id: String, status: String = "OPEN", breached: Boolean = false): String =
        ApiJson.encodeToString(
            SupportTicketDto.serializer(),
            SupportTicketDto(
                id = id, rideId = null, creatorId = "u1", creatorRole = "RIDER",
                category = "ISSUE", subject = "Driver never arrived", status = status,
                resolution = null, firstResponseAtEpochSec = null,
                firstResponseDueAtEpochSec = 1_732_549_200, firstResponseBreached = breached,
                resolvedAtEpochSec = null, createdAtEpochSec = 1_732_540_800,
                updatedAtEpochSec = 1_732_540_800,
            ),
        )

    private fun detailJson(id: String, status: String = "OPEN", msg2: String? = null): String {
        val second = msg2?.let {
            """{"id":"m2","ticketId":"$id","senderId":"admin-9","senderRole":"ADMIN_SUPPORT","body":"$it","createdAtEpochSec":1732541200}"""
        } ?: ""
        val messages = listOf(
            """{"id":"m1","ticketId":"$id","senderId":"u1","senderRole":"RIDER","body":"I waited 20 minutes.","createdAtEpochSec":1732540800}""",
            second,
        ).filter { it.isNotEmpty() }.joinToString(",")
        return """{"ticket":${ticketJson(id, status)},"messages":[$messages]}"""
    }

    private fun detailDto(json: String): SupportTicketDetailDto =
        ApiJson.decodeFromString(SupportTicketDetailDto.serializer(), json)

    @Test
    fun `auth_required is typed BEFORE any network when signed out`() = runBlocking {
        // Deliberately NO session: any request would blow up the MockEngine responder.
        val r = repo(client()).create("ISSUE", "s", "b")
        assertFalse(r.isSuccess)
        assertEquals("auth_required", (r.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun `create posts the trimmed shape, omits a null rideId, parses the 201 detail`() = runBlocking {
        signIn()
        var sentBody = ""
        var sentPath = ""
        val payload = detailJson("t-1")
        responder = { method, path, body ->
            sentPath = path
            sentBody = body
            FakeResponse(201, payload)
        }
        val r = repo(client()).create("  ISSUE  ", "  Driver never arrived  ", "  I waited 20 minutes.  ")
        assertTrue("res should succeed: ${r.exceptionOrNull()}", r.isSuccess)
        assertEquals("/v1/support/tickets", sentPath)
        assertTrue("category missing: $sentBody", sentBody.contains("\"category\":\"ISSUE\""))
        assertTrue("subject missing: $sentBody", sentBody.contains("\"subject\":\"Driver never arrived\""))
        assertTrue("body missing: $sentBody", sentBody.contains("\"body\":\"I waited 20 minutes.\""))
        assertFalse("null rideId must be omitted: $sentBody", sentBody.contains("rideId"))
        val detail = r.getOrThrow()
        assertEquals("t-1", detail.ticket.id)
        assertEquals("OPEN", detail.ticket.status)
        assertNull(detail.ticket.firstResponseAtEpochSec)
        assertEquals("I waited 20 minutes.", detail.messages.single().body)
    }

    @Test
    fun `create sends the ride link when provided and a 404 ride_not_found surfaces VERBATIM`() = runBlocking {
        signIn()
        var sentBody = ""
        responder = { _, _, body ->
            sentBody = body
            FakeResponse(404, """{"code":"ride_not_found","message":"Ticket refused: ride_not_found","traceId":null}""")
        }
        val r = repo(client()).create("LOST_ITEM", "Left my umbrella", "Black umbrella.", rideId = " ride-9 ")
        assertFalse(r.isSuccess)
        assertTrue("rideId missing: $sentBody", sentBody.contains("\"rideId\":\"ride-9\""))
        assertEquals("ride_not_found", (r.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun `myTickets requests the D49 page and parses the list`() = runBlocking {
        signIn()
        var sentPath = ""
        val list = """{"tickets":[${ticketJson("t-2", breached = true)},${ticketJson("t-3")}],"limit":25,"offset":0}"""
        responder = { _, path, _ ->
            sentPath = path
            FakeResponse(200, list)
        }
        val r = repo(client()).myTickets()
        assertTrue("res should succeed: ${r.exceptionOrNull()}", r.isSuccess)
        assertEquals("/v1/support/tickets?limit=25&offset=0", sentPath)
        val page: SupportTicketListDto = r.getOrThrow()
        assertEquals(2, page.tickets.size)
        assertTrue(page.tickets[0].firstResponseBreached)
        assertFalse(page.tickets[1].firstResponseBreached)
    }

    @Test
    fun `ticket parses the full thread oldest-first`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            assertEquals("GET", method)
            assertEquals("/v1/support/tickets/t-1", path)
            FakeResponse(200, detailJson("t-1", status = "ANSWERED", msg2 = "Investigating now."))
        }
        val r = repo(client()).ticket("t-1")
        val detail = r.getOrThrow()
        assertEquals("ANSWERED", detail.ticket.status)
        assertEquals(2, detail.messages.size)
        assertEquals("RIDER", detail.messages[0].senderRole)
        assertEquals("ADMIN_SUPPORT", detail.messages[1].senderRole)
        assertEquals("Investigating now.", detail.messages[1].body)
    }

    @Test
    fun `reply posts the body and a RESOLVED ticket answers 409 ticket_resolved VERBATIM`() = runBlocking {
        signIn()
        var sentBody = ""
        responder = { _, _, body ->
            sentBody = body
            FakeResponse(409, """{"code":"ticket_resolved","message":"Message refused: ticket_resolved","traceId":null}""")
        }
        val r = repo(client()).reply("t-1", "  hello?  ")
        assertFalse(r.isSuccess)
        assertTrue("body missing: $sentBody", sentBody.contains("\"body\":\"hello?\""))
        assertEquals("ticket_resolved", (r.exceptionOrNull() as ApiRequestException).error.code)
        assertEquals("Message refused: ticket_resolved", (r.exceptionOrNull() as ApiRequestException).error.message)
    }

    @Test
    fun `client-mirror validators - subject 1 to 200 cp, message 1 to 500 cp, surrogate pairs count once`() {
        assertFalse(SupportRepository.isValidSubject("   "))
        assertTrue(SupportRepository.isValidSubject("x".repeat(200)))
        assertFalse(SupportRepository.isValidSubject("x".repeat(201)))
        // 150 emoji = 300 UTF-16 chars but 150 code points -> INSIDE the limit.
        assertTrue(SupportRepository.isValidSubject("\uD83D\uDE00".repeat(150)))
        assertFalse(SupportRepository.isValidSubject("\uD83D\uDE00".repeat(201)))
        assertFalse(SupportRepository.isValidMessage("  "))
        assertTrue(SupportRepository.isValidMessage("b".repeat(500)))
        assertFalse(SupportRepository.isValidMessage("b".repeat(501)))
        assertEquals(25, SupportRepository.PAGE_SIZE)
        assertEquals(listOf("ISSUE", "LOST_ITEM", "BILLING", "SAFETY", "OTHER"), SupportRepository.CATEGORIES)
    }
}
