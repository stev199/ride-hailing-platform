package com.ridehailing.core.data.safety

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
import com.ridehailing.core.data.network.CheckinResultDto
import com.ridehailing.core.data.network.EmergencyContactDto
import com.ridehailing.core.data.network.IncidentContactDto
import com.ridehailing.core.data.network.SafetyIncidentDto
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
 * P8-6 safety repository on plain JVM (Robolectric for Room, MockEngine for the wire -
 * ChatRepositoryTest pattern). Pins: the contacts CRUD wire shapes (list cap echo,
 * trimmed create body, owner-guarded 204/404 delete), SOS server-id resolution +
 * snapshot parse, the check-in 200-null vs 201-alert fork, the client-mirror
 * validators (name 1..64 cp / phone 6..24 digits-plus), typed auth_required BEFORE
 * any network, and VERBATIM server errors (B-04).
 *
 * Lesson (pinned from the r45b review): the repository returns Result - tests unwrap
 * DIRECTLY (isSuccess/getOrThrow/exceptionOrNull); an extra runCatching would see a
 * nested success and the assertions would lie.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafetyRepositoryTest {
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

    private fun repo(http: HttpClient): SafetyRepository =
        SafetyRepository(http, AuthRepository(http, sessions), db)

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

    private fun contactJson(id: String, name: String = "Mama", phone: String = "+213555000111"): String =
        ApiJson.encodeToString(
            EmergencyContactDto.serializer(),
            EmergencyContactDto(id = id, name = name, phone = phone, createdAtEpochSec = 1_732_540_800),
        )

    private fun incidentJson(
        id: String = "inc-1",
        type: String = "SOS",
        rideId: String = "srv-1",
        withContacts: Boolean = true,
    ): String = ApiJson.encodeToString(
        SafetyIncidentDto.serializer(),
        SafetyIncidentDto(
            id = id, rideId = rideId, reporterId = "u1", reporterRole = "RIDER",
            type = type, status = "OPEN",
            contacts = if (withContacts) {
                listOf(IncidentContactDto(name = "Mama", phone = "+213555000111"))
            } else {
                emptyList()
            },
            note = if (type == "CHECKIN_ALERT") "not feeling safe" else null,
            ackedAtEpochSec = null, resolution = null, resolvedAtEpochSec = null,
            createdAtEpochSec = 1_764_200_000,
        ),
    )

    @Test
    fun contacts_parsesTheList_andEchoesTheServerCap() = runBlocking {
        signIn()
        var sentPath: String? = null
        responder = { method, path, _ ->
            sentPath = path
            assertEquals("GET", method)
            FakeResponse(200, """{"contacts":[${contactJson("c-1")},${contactJson("c-2", "Brother")}],"limit":5}""")
        }
        val r = repo(client()).contacts()
        assertTrue("got $r", r.isSuccess)
        val list = r.getOrThrow()
        assertEquals(2, list.contacts.size)
        assertEquals("Brother", list.contacts[1].name)
        assertEquals(5, list.limit)
        assertEquals("/v1/me/contacts", sentPath)
    }

    @Test
    fun addContact_validatesClientSide_postsTheTrimmedBody_andParsesThe201() = runBlocking {
        // Client mirror FIRST (same rules as SafetyService): a 65-cp name and a 5-char
        // phone are refused locally; the valid pair passes.
        assertFalse(SafetyRepository.isValidName(" ".repeat(65)))
        assertFalse(SafetyRepository.isValidPhone("12345"))
        assertTrue(SafetyRepository.isValidPhone("+213555000111"))
        assertTrue(SafetyRepository.isValidName("Mama"))
        signIn()
        var sentPath: String? = null
        var sentBody: String? = null
        responder = { method, path, body ->
            sentPath = path
            sentBody = body
            assertEquals("POST", method)
            FakeResponse(201, contactJson("c-9"))
        }
        val r = repo(client()).addContact("  Mama  ", " +213555000111 ")
        assertTrue("got $r", r.isSuccess)
        assertEquals("c-9", r.getOrThrow().id)
        assertEquals("/v1/me/contacts", sentPath)
        assertEquals("""{"name":"Mama","phone":"+213555000111"}""", sentBody)
    }

    @Test
    fun addContact_surfacesVerbatimServerErrors_400and409() = runBlocking {
        signIn()
        val http = client()
        responder = { _, _, _ ->
            FakeResponse(400, """{"code":"invalid_phone","message":"Contact refused: invalid_phone"}""")
        }
        val refused = repo(http).addContact("Mama", "12ab")
        assertTrue(refused.isFailure)
        assertEquals("invalid_phone", (refused.exceptionOrNull() as ApiRequestException).error.code)
        responder = { _, _, _ ->
            FakeResponse(409, """{"code":"contacts_limit_reached","message":"Contact refused: contacts_limit_reached"}""")
        }
        val capped = repo(http).addContact("Mama", "+213555000111")
        assertTrue(capped.isFailure)
        assertEquals("contacts_limit_reached", (capped.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun removeContact_delete204_returnsUnit_onTheOwnerGuardedPath() = runBlocking {
        signIn()
        var sentMethod: String? = null
        var sentPath: String? = null
        responder = { method, path, _ ->
            sentMethod = method
            sentPath = path
            FakeResponse(204, "")
        }
        val r = repo(client()).removeContact("c-1")
        assertTrue("got $r", r.isSuccess)
        assertEquals(Unit, r.getOrThrow())
        assertEquals("DELETE", sentMethod)
        assertEquals("/v1/me/contacts/c-1", sentPath)
    }

    @Test
    fun removeContact_404_surfacesContactNotFoundVerbatim() = runBlocking {
        signIn()
        responder = { _, _, _ ->
            FakeResponse(404, """{"code":"contact_not_found","message":"Contact refused: contact_not_found"}""")
        }
        val r = repo(client()).removeContact("nope")
        assertTrue(r.isFailure)
        val e = r.exceptionOrNull() as ApiRequestException
        assertEquals("contact_not_found", e.error.code)
    }

    @Test
    fun sos_localRow_resolvesTheServerId_andParsesTheSnapshot() = runBlocking {
        signIn()
        seedLocalRide(localId = "local-1", serverId = "srv-1")
        var sentPath: String? = null
        var sentBody: String? = null
        responder = { method, path, body ->
            sentPath = path
            sentBody = body
            assertEquals("POST", method)
            FakeResponse(201, incidentJson("inc-1"))
        }
        val r = repo(client()).sos("local-1")
        assertTrue("got $r", r.isSuccess)
        val inc = r.getOrThrow()
        assertEquals("inc-1", inc.id)
        assertEquals("SOS", inc.type)
        assertEquals("OPEN", inc.status)
        // T-06: the SNAPSHOT rides the incident DTO (name+phone only).
        assertEquals(1, inc.contacts.size)
        assertEquals("Mama", inc.contacts[0].name)
        assertEquals("+213555000111", inc.contacts[0].phone)
        assertNull(inc.note)
        assertEquals("/v1/rides/srv-1/sos", sentPath)
        assertEquals("", sentBody) // SOS carries no body
    }

    @Test
    fun sos_surfacesVerbatimServerErrors() = runBlocking {
        signIn()
        responder = { _, _, _ ->
            FakeResponse(409, """{"code":"sos_not_allowed","message":"SOS refused: sos_not_allowed"}""")
        }
        val r = repo(client()).sos("srv-9")
        assertTrue(r.isFailure)
        assertEquals("sos_not_allowed", (r.exceptionOrNull() as ApiRequestException).error.code)
    }

    @Test
    fun checkin_ok_is200WithNullIncident_andAnEmptyNoteSendsNoNoteKey() = runBlocking {
        signIn()
        var sentBody: String? = null
        responder = { _, _, body ->
            sentBody = body
            FakeResponse(200, ApiJson.encodeToString(CheckinResultDto.serializer(), CheckinResultDto(incident = null)))
        }
        val r = repo(client()).checkin("srv-1", ok = true, note = "   ")
        assertTrue("got $r", r.isSuccess)
        assertNull("all-well check-in has NO incident", r.getOrThrow())
        assertEquals("""{"ok":true}""", sentBody)
    }

    @Test
    fun checkin_alert_is201WithTheIncident_andSendsTheNote() = runBlocking {
        signIn()
        var sentBody: String? = null
        responder = { _, _, body ->
            sentBody = body
            FakeResponse(201, ApiJson.encodeToString(CheckinResultDto.serializer(), CheckinResultDto(incident = ApiJson.decodeFromString(SafetyIncidentDto.serializer(), incidentJson("inc-2", type = "CHECKIN_ALERT", withContacts = false)))))
        }
        val r = repo(client()).checkin("srv-1", ok = false, note = "not feeling safe")
        assertTrue("got $r", r.isSuccess)
        val inc = r.getOrThrow()!!
        assertEquals("CHECKIN_ALERT", inc.type)
        assertEquals("not feeling safe", inc.note)
        assertTrue("no snapshot on a check-in alert", inc.contacts.isEmpty())
        assertEquals("""{"ok":false,"note":"not feeling safe"}""", sentBody)
    }

    @Test
    fun notSignedIn_failsTypedBeforeAnyNetwork() = runBlocking {
        val http = client() // responder stays the AssertionError default: ANY request fails the test
        val r = repo(http).sos("srv-1")
        assertTrue(r.isFailure)
        assertEquals("auth_required", (r.exceptionOrNull() as ApiRequestException).error.code)
        val contacts = repo(http).contacts()
        assertEquals("auth_required", (contacts.exceptionOrNull() as ApiRequestException).error.code)
    }
}
