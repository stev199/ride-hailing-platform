package com.ridehailing.core.map

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.ridehailing.core.data.network.ApiClientFactory
import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.MarkAllReadDto
import com.ridehailing.core.data.network.NotificationDto
import com.ridehailing.core.data.network.NotificationListDto
import com.ridehailing.core.data.network.NotificationPrefsDto
import com.ridehailing.core.data.network.NotificationReadDto
import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.SessionStore
import com.ridehailing.core.data.notifications.NotificationRepository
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P9-1 NotificationsViewModel on plain JVM (SupportViewModelTest harness VERBATIM,
 * incl. the pinned lesson: runTest cannot await the MockEngine round-trip ->
 * runBlocking + Unconfined Main + bounded UiState polling). Pins: signed-out
 * auth_required BEFORE any wire, inbox+prefs load, per-row read receipt (row swap +
 * remaining unread), mark-all, the two client-mirror prefs gates firing BEFORE the
 * network (empty categories / out-of-range hours), the D75 full-replace PUT with the
 * sorted category set, verbatim 409 already_read, and the session-appears auto-reload.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsViewModelTest {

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

    private fun viewModel(): NotificationsViewModel {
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
        return NotificationsViewModel(NotificationRepository(http, auth), auth)
    }

    private fun awaitState(
        vm: NotificationsViewModel,
        // Round-80: 5s flaked ONCE on a congested CI runner (run 46751480013,
        // 'double read surfaces the verbatim 409 already_read'; 5/5 local stress
        // runs green) - a slow runner is not a product signal. 15s stays BOUNDED
        // (the pinned polling pattern) while absorbing runner contention.
        timeoutMs: Long = 15_000,
        predicate: (NotificationsViewModel.UiState) -> Boolean,
    ): NotificationsViewModel.UiState {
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

    private fun rowJson(id: String, read: Boolean, createdAt: Long = 2_000): String =
        ApiJson.encodeToString(
            NotificationDto.serializer(),
            NotificationDto(
                id = id, category = "RIDES", title = "Ride accepted",
                body = "Your driver is on the way.", rideId = null, ticketId = null,
                readAtEpochSec = if (read) 5_000L else null, createdAtEpochSec = createdAt,
            ),
        )

    private fun listJson(rows: List<String>, unread: Int): String =
        """{"notifications":[${rows.joinToString(",")}],"unread":$unread,"limit":25,"offset":0}"""

    private fun prefsJson(categories: List<String> = listOf("RIDES", "SUPPORT")): String =
        ApiJson.encodeToString(
            NotificationPrefsDto.serializer(),
            NotificationPrefsDto(
                categories = categories, quietStartHour = 0, quietEndHour = 0,
                updatedAtEpochSec = 1_234,
            ),
        )

    private fun inboxResponder(unread: Int = 2): suspend (String, String, String) -> FakeResponse = { method, path, _ ->
        when {
            method == "GET" && path == "/v1/notifications?limit=25&offset=0" ->
                FakeResponse(200, listJson(listOf(rowJson("n-1", read = false), rowJson("n-2", read = true, createdAt = 1_000)), unread))
            method == "GET" && path == "/v1/notifications/preferences" ->
                FakeResponse(200, prefsJson())
            else -> throw AssertionError("unexpected $method $path")
        }
    }

    @Test
    fun `signed-out load surfaces auth_required verbatim without touching the wire`() {
        runBlocking {
            val vm = viewModel()
            val s = awaitState(vm) { it.loadedOnce }
            assertTrue("state.error=${s.error}", s.error!!.startsWith("auth_required"))
            assertTrue(s.rows.isEmpty())
        }
    }

    @Test
    fun `refresh loads the inbox and seeds the preference editor`() = runBlocking {
        signIn()
        responder = inboxResponder()
        val vm = viewModel()
        val s = awaitState(vm) { it.rows.isNotEmpty() && it.prefs != null }
        assertEquals(2, s.rows.size)
        assertEquals(2, s.unread)
        assertTrue(s.rows.first().id == "n-1" && s.rows.first().readAtEpochSec == null)
        assertEquals(setOf("RIDES", "SUPPORT"), s.categories)
    }

    @Test
    fun `markRead swaps the row, carries the remaining unread and notices`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/notifications?limit=25&offset=0" ->
                    FakeResponse(200, listJson(listOf(rowJson("n-1", read = false)), 1))
                method == "GET" && path == "/v1/notifications/preferences" ->
                    FakeResponse(200, prefsJson())
                method == "POST" && path == "/v1/notifications/n-1/read" -> FakeResponse(
                    200,
                    ApiJson.encodeToString(
                        NotificationReadDto.serializer(),
                        NotificationReadDto(
                            notification = NotificationDto(
                                id = "n-1", category = "RIDES", title = "Ride accepted",
                                body = "Your driver is on the way.", rideId = null, ticketId = null,
                                readAtEpochSec = 6_000L, createdAtEpochSec = 2_000,
                            ),
                            unread = 0,
                        ),
                    ),
                )
                else -> throw AssertionError("unexpected $method $path")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.rows.isNotEmpty() && it.prefs != null }
        vm.markRead("n-1")
        val s = awaitState(vm) { it.notice == "read" }
        assertEquals(0, s.unread)
        assertTrue(s.rows.first().readAtEpochSec == 6_000L)
    }

    @Test
    fun `double read surfaces the verbatim 409 already_read`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/notifications?limit=25&offset=0" ->
                    FakeResponse(200, listJson(listOf(rowJson("n-1", read = false)), 1))
                method == "GET" && path == "/v1/notifications/preferences" ->
                    FakeResponse(200, prefsJson())
                method == "POST" && path == "/v1/notifications/n-1/read" -> FakeResponse(
                    409,
                    """{"code":"already_read","message":"Notification already read"}""",
                )
                else -> throw AssertionError("unexpected $method $path")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.rows.isNotEmpty() && it.prefs != null }
        vm.markRead("n-1")
        val s = awaitState(vm) { it.error != null }
        assertTrue("error=${s.error}", s.error!!.contains("already_read"))
    }

    @Test
    fun `markAllRead notices and reloads a clean inbox`() = runBlocking {
        signIn()
        responder = { method, path, _ ->
            when {
                method == "GET" && path == "/v1/notifications?limit=25&offset=0" ->
                    FakeResponse(200, listJson(listOf(rowJson("n-1", read = true, createdAt = 1_000)), 0))
                method == "GET" && path == "/v1/notifications/preferences" ->
                    FakeResponse(200, prefsJson())
                method == "POST" && path == "/v1/notifications/read-all" -> FakeResponse(
                    200,
                    ApiJson.encodeToString(MarkAllReadDto.serializer(), MarkAllReadDto(marked = 1)),
                )
                else -> throw AssertionError("unexpected $method $path")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.rows.isNotEmpty() && it.prefs != null }
        vm.markAllRead()
        val s = awaitState(vm) { it.notice == "marked" }
        assertEquals(0, s.unread)
    }

    @Test
    fun `prefs gates fire client-side before any network`() = runBlocking {
        signIn()
        var putSeen = false
        responder = { method, path, _ ->
            when {
                method == "PUT" && path == "/v1/notifications/preferences" -> {
                    putSeen = true
                    FakeResponse(200, prefsJson())
                }
                method == "GET" && path == "/v1/notifications?limit=25&offset=0" ->
                    FakeResponse(200, listJson(emptyList(), 0))
                method == "GET" && path == "/v1/notifications/preferences" ->
                    FakeResponse(200, prefsJson())
                else -> throw AssertionError("unexpected $method $path")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce && it.prefs != null } // both refresh legs settled - a late prefs response must not overwrite the edits below
        vm.toggleCategory("RIDES")
        vm.toggleCategory("SUPPORT") // now empty selection
        vm.savePrefs()
        assertEquals("invalid_categories", vm.state.value.error)
        assertTrue("garbage must not hit the wire", !putSeen)
        vm.toggleCategory("RIDES") // restore RIDES+SUPPORT
        vm.toggleCategory("SUPPORT")
        vm.setQuietStart("24")
        vm.savePrefs()
        assertEquals("invalid_quiet_hours", vm.state.value.error)
        assertTrue("garbage must not hit the wire", !putSeen)
        Unit
    }

    @Test
    fun `savePrefs PUTs the sorted full-replace body and notices`() = runBlocking {
        signIn()
        var putBody = ""
        var savedPrefs = prefsJson()
        responder = { method, path, body ->
            when {
                method == "PUT" && path == "/v1/notifications/preferences" -> {
                    putBody = body
                    savedPrefs = ApiJson.encodeToString(
                        NotificationPrefsDto.serializer(),
                        NotificationPrefsDto(
                            categories = listOf("SAFETY", "SUPPORT"), quietStartHour = 22,
                            quietEndHour = 7, updatedAtEpochSec = 5_678,
                        ),
                    )
                    FakeResponse(200, savedPrefs)
                }
                method == "GET" && path == "/v1/notifications?limit=25&offset=0" ->
                    FakeResponse(200, listJson(emptyList(), 0))
                method == "GET" && path == "/v1/notifications/preferences" ->
                    FakeResponse(200, savedPrefs) // refresh() after the PUT reads the saved state
                else -> throw AssertionError("unexpected $method $path")
            }
        }
        val vm = viewModel()
        awaitState(vm) { it.loadedOnce && it.prefs != null } // both refresh legs settled - a late prefs response must not overwrite the edits below
        vm.toggleCategory("RIDES") // drop
        vm.toggleCategory("SAFETY") // add
        vm.setQuietStart("22")
        vm.setQuietEnd("7")
        vm.savePrefs()
        val s = awaitState(vm) { it.notice == "saved" }
        assertTrue(
            "body=$putBody",
            putBody.contains("\"categories\":[\"SAFETY\",\"SUPPORT\"]") &&
                putBody.contains("\"quietStartHour\":22") && putBody.contains("\"quietEndHour\":7"),
        )
        assertEquals(listOf("SAFETY", "SUPPORT"), s.prefs?.categories)
    }

    @Test
    fun `session-appears auto-reload populates the inbox`() = runBlocking {
        val vm = viewModel() // signed OUT at construction: auth_required, no rows
        awaitState(vm) { it.loadedOnce && it.prefs != null } // both refresh legs settled - a late prefs response must not overwrite the edits below
        responder = inboxResponder()
        signIn() // session appears -> the VM must reload on its own
        val s = awaitState(vm) { it.rows.isNotEmpty() }
        assertEquals(2, s.rows.size)
    }
}
