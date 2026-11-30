package com.ridehailing.core.map

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.ridehailing.core.data.network.ApiClientFactory
import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.SupportTicketDto
import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.SessionStore
import com.ridehailing.core.data.support.SupportRepository
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P8-7 SupportViewModel on plain JVM (PlacesCardViewModelTest shape + the
 * SupportRepositoryTest MockEngine harness). The repository is the CONCRETE
 * SupportRepository over MockEngine - no interface fake, so the test exercises the
 * exact Result-unwrap path the UI takes.
 *
 * HARNESS NOTE (why runBlocking + Unconfined Main, not runTest + a scheduler): the
 * MockEngine handler runs on real Default/IO threads, so a virtual-time scheduler
 * CANNOT await the network round-trip (runTest + advanceUntilIdle raced it - two
 * tests flaked before this harness was swapped). With Unconfined Main every
 * viewModelScope launch runs eagerly and state settles on real threads; tests await
 * the terminal UiState with a bounded poll ([awaitState]). Pins: client-mirror gates
 * fire BEFORE any network, verbatim server errors (invalid_category /
 * ticket_resolved), the ANSWERED reply re-open notice, the RESOLVED terminal thread
 * without a reply box in the UI contract (409 still surfaced verbatim if a reply is
 * forced), and the session-appears auto-reload.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SupportViewModelTest {

    private class FakeDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private data class FakeResponse(val status: Int, val text: String)

    private var responder: suspend (method: String, path: String, body: String) -> FakeResponse = { _, _, _ ->
        throw AssertionError("unexpected request")
    }

    private lateinit var sessions: SessionStore

    private fun bodyText(request: HttpRequestData): String =
        (request.body as? TextContent)?.text ?: ""

    private fun fullPath(request: HttpRequestData): String {
        val q = request.url.encodedQuery
        return if (q.isNullOrBlank()) request.url.encodedPath
        else "${request.url.encodedPath}?$q"
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        sessions = SessionStore(FakeDataStore())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(): SupportViewModel {
        // ONE client + ONE AuthRepository shared by the repo and the VM - exactly
        // the graph Hilt builds in production (SupportRepositoryTest harness shape).
        val http = ApiClientFactory.create(
            engine = MockEngine { request ->
                val raw = responder(request.method.value, fullPath(request), bodyText(request))
                respond(
                    content = ByteReadChannel(raw.text),
                    status = HttpStatusCode.fromValue(raw.status),
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        val auth = AuthRepository(http, sessions)
        return SupportViewModel(SupportRepository(http, auth), auth)
    }

    /** Bounded real-time wait for the terminal UiState (MockEngine settles on real threads). */
    private fun awaitState(
        vm: SupportViewModel,
        timeoutMs: Long = 5_000,
        predicate: (SupportViewModel.UiState) -> Boolean,
    ): SupportViewModel.UiState {
        val deadline = System.currentTimeMillis() + timeoutMs
        var s = vm.state.value
        while (!predicate(s) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            s = vm.state.value
        }
        return s
    }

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

    private fun detailJson(id: String, status: String = "OPEN", msg2Role: String? = null): String {
        val second = msg2Role?.let {
            """{"id":"m2","ticketId":"$id","senderId":"admin-9","senderRole":"$it","body":"Investigating now.","createdAtEpochSec":1732541200}"""
        } ?: ""
        val messages = listOf(
            """{"id":"m1","ticketId":"$id","senderId":"u1","senderRole":"RIDER","body":"I waited 20 minutes.","createdAtEpochSec":1732540800}""",
            second,
        ).filter { it.isNotEmpty() }.joinToString(",")
        return """{"ticket":${ticketJson(id, status)},"messages":[$messages]}"""
    }

    private fun listJson(): String =
        """{"tickets":[${ticketJson("t-1", breached = true)}],"limit":25,"offset":0}"""

    private fun listResponder(): suspend (String, String, String) -> FakeResponse = { method, path, _ ->
        if (method == "GET" && path == "/v1/support/tickets?limit=25&offset=0") {
            FakeResponse(200, listJson())
        } else throw AssertionError("unexpected $method $path")
    }

    @Test
    fun `signed-out load surfaces auth_required verbatim without touching the wire`() {
        // Deliberately NO session and a responder that would fail the test if hit.
        runBlocking {
            val vm = viewModel()
            val s = awaitState(vm) { it.error != null }
            assertTrue("state.error=${s.error}", s.error!!.startsWith("auth_required"))
            assertTrue(s.tickets.isEmpty())
        }
    }

    @Test
    fun `create refuses garbage client-side before any network`() = runBlocking {
        signIn()
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce }
        vm.setSubject("   ")
        vm.create()
        assertEquals("invalid_subject", vm.state.value.error)
        vm.setSubject("Driver never arrived")
        vm.setBody("  ")
        vm.create()
        assertEquals("invalid_message", vm.state.value.error)
        Unit
    }

    @Test
    fun `create posts, clears the form, refreshes the list and notices`() = runBlocking {
        signIn()
        var postSeen = false
        responder = { method, path, _ ->
            when {
                method == "POST" && path == "/v1/support/tickets" -> {
                    postSeen = true
                    FakeResponse(201, detailJson("t-9"))
                }
                method == "GET" && path == "/v1/support/tickets?limit=25&offset=0" ->
                    FakeResponse(200, if (postSeen) listJson() else """{"tickets":[],"limit":25,"offset":0}""")
                else -> throw AssertionError("unexpected $method $path")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce }
        vm.setSubject("Driver never arrived")
        vm.setBody("I waited 20 minutes.")
        vm.create()
        val s = awaitState(vm) { it.notice == "created" && it.tickets.size == 1 }
        assertTrue("POST not seen", postSeen)
        assertNull(s.error)
        assertEquals("", s.subject)
        assertEquals("", s.body)
        assertTrue(s.tickets[0].firstResponseBreached)
        Unit
    }

    @Test
    fun `create surfaces a verbatim server error (invalid_category)`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            if (method == "POST" && path == "/v1/support/tickets") {
                FakeResponse(400, """{"code":"invalid_category","message":"Ticket refused: invalid_category","traceId":null}""")
            } else FakeResponse(200, """{"tickets":[],"limit":25,"offset":0}""")
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce }
        vm.setSubject("Driver never arrived")
        vm.setBody("I waited 20 minutes.")
        vm.create()
        val s = awaitState(vm) { it.error != null }
        assertTrue("state.error=${s.error}", s.error!!.startsWith("invalid_category"))
        Unit
    }

    @Test
    fun `openThread parses the thread with role badges (rider + admin)`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/support/tickets/t-1" ->
                    FakeResponse(200, detailJson("t-1", status = "ANSWERED", msg2Role = "ADMIN_SUPPORT"))
                else -> listResponder()(method, path, "")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce }
        vm.openThread("t-1")
        val s = awaitState(vm) { it.detail != null }
        assertEquals("ANSWERED", s.detail!!.ticket.status)
        assertEquals(2, s.detail!!.messages.size)
        assertEquals("RIDER", s.detail!!.messages[0].senderRole)
        assertEquals("ADMIN_SUPPORT", s.detail!!.messages[1].senderRole)
        Unit
    }

    @Test
    fun `reply on ANSWERED re-opens the ticket and notices reopened`() = runBlocking {
        signIn()
        var replied = false
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/support/tickets/t-1" ->
                    FakeResponse(200, detailJson("t-1", status = "ANSWERED", msg2Role = "ADMIN_SUPPORT"))
                method == "POST" && path == "/v1/support/tickets/t-1/messages" -> {
                    replied = true
                    // The server answers the re-open with the refreshed OPEN detail.
                    FakeResponse(200, detailJson("t-1", status = "OPEN"))
                }
                else -> listResponder()(method, path, "")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce }
        vm.openThread("t-1")
        awaitState(vm) { it.detail != null }
        vm.setReply("Still waiting.")
        vm.sendReply()
        val s = awaitState(vm) { it.notice == "reopened" }
        assertTrue("reply POST not seen", replied)
        assertEquals("", s.reply)
        assertEquals("OPEN", s.detail!!.ticket.status)
        Unit
    }

    @Test
    fun `reply on RESOLVED surfaces 409 ticket_resolved VERBATIM`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/support/tickets/t-1" ->
                    FakeResponse(200, detailJson("t-1", status = "RESOLVED"))
                method == "POST" && path == "/v1/support/tickets/t-1/messages" ->
                    FakeResponse(409, """{"code":"ticket_resolved","message":"Message refused: ticket_resolved","traceId":null}""")
                else -> listResponder()(method, path, "")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce }
        vm.openThread("t-1")
        awaitState(vm) { it.detail != null }
        assertEquals("RESOLVED", vm.state.value.detail!!.ticket.status)
        // The UI hides the reply box on RESOLVED; the VM still surfaces the verbatim
        // 409 if a reply is forced (server wins, B-04 honesty).
        vm.setReply("hello?")
        vm.sendReply()
        val s = awaitState(vm) { it.error != null }
        assertTrue("state.error=${s.error}", s.error!!.startsWith("ticket_resolved"))
        Unit
    }

    @Test
    fun `reply with empty text is client-gated before any network`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/support/tickets/t-1" ->
                    FakeResponse(200, detailJson("t-1"))
                else -> listResponder()(method, path, "")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce }
        vm.openThread("t-1")
        awaitState(vm) { it.detail != null }
        vm.setReply("   ")
        vm.sendReply()
        assertEquals("invalid_message", vm.state.value.error)
        Unit
    }

    @Test
    fun `session appearing auto-reloads the ticket list`() = runBlocking {
        val vm = viewModel()
        awaitState(vm) { it.error != null } // signed out: auth_required error is the honest state
        assertTrue(vm.state.value.tickets.isEmpty())
        responder = listResponder()
        signIn()
        val s = awaitState(vm) { it.tickets.size == 1 }
        assertEquals("t-1", s.tickets[0].id)
        Unit
    }
}
