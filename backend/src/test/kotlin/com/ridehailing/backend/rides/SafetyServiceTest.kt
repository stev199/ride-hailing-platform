package com.ridehailing.backend.rides

import com.ridehailing.backend.AuthGraph
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.module
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.flywaydb.core.Flyway

/**
 * P8-6 safety: the SERVICE rules (contacts cap + snapshot, SOS/check-in gates,
 * admin ack/resolve single-winner + events), the ROUTE flows (auth, verbatim codes,
 * RBAC 401/403/404), and the STORE contract (in-memory + Postgres when reachable,
 * RatingsReportsStoreContractTest pattern - Flyway applies V15/V16).
 */
class SafetyServiceTest {

    // ------------------------- service-level rules -------------------------

    private fun user(role: Role, id: String = Ids.newId()) = User(
        id = id, phone = null, email = null, passwordHash = null,
        displayName = "U-$id", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private fun ride(riderId: String, id: String, status: com.ridehailing.backend.rides.RideStatus) =
        com.ridehailing.backend.rides.Ride(
            id = id, riderId = riderId, driverId = null, city = "monaco", rideType = "standard",
            status = status, paymentMethod = "CASH", note = null,
            pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
            pickupName = null, dropoffName = null,
            quoteJson = "{}", quoteSignature = "sig", quoteAmountMinor = 1000, quoteCurrency = "EUR",
            quoteMode = "upfront_locked", quoteMeteredCapMinor = 1500, quoteIssuedAtEpochSec = 0,
            quoteValidUntilEpochSec = 90, cancelFeeMinor = 0, createdAtEpochSec = 0, updatedAtEpochSec = 0,
        )

    companion object {
        // VALID-UUID fixture id (PG casts ride_id with ?::uuid - a literal string like
        // "ride-sos-1" fails the cast: the r46/r47 CI dispatch runs proved it). Hex
        // letters only - 's' is not a hex digit (the same trap as SupportStore's SENDER).
        const val RIDE_SOS = "e0000000-0000-0000-0000-0000000000e1"
        // acked_by/resolved_by are uuid columns too - "admin-1" fails the cast (r47b).
        const val ADMIN_1 = "a0000000-0000-0000-0000-0000000000ad"
        // unknown-id probes need a VALID uuid (PG casts the probe itself): never-found.
        const val UNKNOWN_INCIDENT = "00000000-0000-0000-0000-00000000dead"
    }

    private fun graphWithRide(riderId: String, rideId: String = RIDE_SOS, status: com.ridehailing.backend.rides.RideStatus = com.ridehailing.backend.rides.RideStatus.REQUESTED): AuthGraph {
        val graph = AuthGraph()
        graph.rideStore.insert(ride(riderId, rideId, status))
        return graph
    }

    @Test
    fun `contacts - cap 5, validation, owner-guarded delete`() {
        val graph = AuthGraph()
        val events = mutableListOf<Pair<String, Map<String, String?>>>()
        val safety = SafetyService(
            rides = graph.rideStore, contacts = graph.contactsStore, incidents = graph.safetyStore,
            eventRecorder = { t, p -> events.add(t to p) },
        )
        val rider = user(Role.RIDER)
        repeat(SafetyService.MAX_CONTACTS) { i ->
            val r = safety.addContact(rider, "Contact $i", "+3360000000$i")
            assertTrue(r is SafetyService.ContactResult.Added, "contact $i should add")
        }
        assertTrue(safety.addContact(rider, "Sixth", "+33600000099") is SafetyService.ContactResult.Error)
        assertEquals("contacts_limit_reached", (safety.addContact(rider, "Sixth", "+33600000099") as SafetyService.ContactResult.Error).code)
        // Value rules: name length, phone shape.
        assertEquals("invalid_name", (safety.addContact(rider, "", "+33600000001") as SafetyService.ContactResult.Error).code)
        assertEquals("invalid_name", (safety.addContact(rider, "x".repeat(65), "+33600000001") as SafetyService.ContactResult.Error).code)
        assertEquals("invalid_phone", (safety.addContact(rider, "Bob", "12") as SafetyService.ContactResult.Error).code)
        assertEquals("invalid_phone", (safety.addContact(rider, "Bob", "abc-def-gh") as SafetyService.ContactResult.Error).code)
        // Delete is owner-guarded; foreign/unknown ids are 404.
        val other = user(Role.RIDER)
        assertEquals("contact_not_found", (safety.removeContact(other, safety.contactsOf(rider).first().id) as SafetyService.ContactResult.Error).code)
        assertTrue(safety.removeContact(rider, safety.contactsOf(rider).first().id) is SafetyService.ContactResult.Deleted)
        assertEquals(SafetyService.MAX_CONTACTS - 1, safety.contactsOf(rider).size)
    }

    @Test
    fun `sos - snapshot + event + gates`() {
        val rider = user(Role.RIDER)
        val graph = graphWithRide(rider.id)
        val events = mutableListOf<Pair<String, Map<String, String?>>>()
        val safety = SafetyService(
            rides = graph.rideStore, contacts = graph.contactsStore, incidents = graph.safetyStore,
            eventRecorder = { t, p -> events.add(t to p) },
        )
        safety.addContact(rider, "Mom", "+33611111111")
        safety.addContact(rider, "Bro", "+33622222222")

        // Non-participant + unknown ride gates.
        assertEquals("not_your_ride", (safety.sos(user(Role.RIDER), RIDE_SOS) as SafetyService.IncidentResult.Error).code)
        assertEquals("ride_not_found", (safety.sos(rider, "nope") as SafetyService.IncidentResult.Error).code)

        val created = safety.sos(rider, RIDE_SOS)
        assertTrue(created is SafetyService.IncidentResult.Created)
        val incident = (created as SafetyService.IncidentResult.Created).incident
        assertEquals(SafetyIncident.TYPE_SOS, incident.type)
        assertEquals(SafetyIncident.STATUS_OPEN, incident.status)
        // Snapshot: names + phones ride the incident (PII in the ADMIN record by design).
        val snapshot = incident.contactsJson.orEmpty()
        assertTrue(snapshot.contains("Mom") && snapshot.contains("+33611111111"))
        // The event carries the COUNT, not the contact PII.
        val sos = events.last { it.first == "ride.sos" }.second
        assertEquals("2", sos["notifiedContacts"])
        assertTrue(!sos.values.contains("+33611111111"))

        // Terminal rides refuse SOS + check-in (409 gates, verbatim).
        val done = graphWithRide(rider.id, "ride-done", com.ridehailing.backend.rides.RideStatus.COMPLETED)
        val safety2 = SafetyService(done.rideStore, done.contactsStore, done.safetyStore)
        assertEquals("sos_not_allowed", (safety2.sos(rider, "ride-done") as SafetyService.IncidentResult.Error).code)
        assertEquals("checkin_not_allowed", (safety2.checkin(rider, "ride-done", ok = true) as SafetyService.IncidentResult.Error).code)
    }

    @Test
    fun `checkin - ok is a bare event, alert opens an incident`() {
        val rider = user(Role.RIDER)
        val graph = graphWithRide(rider.id)
        val events = mutableListOf<Pair<String, Map<String, String?>>>()
        val safety = SafetyService(
            rides = graph.rideStore, contacts = graph.contactsStore, incidents = graph.safetyStore,
            eventRecorder = { t, p -> events.add(t to p) },
        )
        val ok = safety.checkin(rider, RIDE_SOS, ok = true)
        assertTrue(ok is SafetyService.IncidentResult.CheckinOk)
        assertTrue(events.any { it.first == "ride.checkin_ok" })

        val alert = safety.checkin(rider, RIDE_SOS, ok = false, note = "driver went off route")
        assertTrue(alert is SafetyService.IncidentResult.Created)
        val incident = (alert as SafetyService.IncidentResult.Created).incident
        assertEquals(SafetyIncident.TYPE_CHECKIN_ALERT, incident.type)
        assertEquals("driver went off route", incident.note)
        assertTrue(events.any { it.first == "ride.checkin_alert" })

        // Note bound: > 500 code points refused.
        assertEquals(
            "checkin_note_too_long",
            (safety.checkin(rider, RIDE_SOS, ok = false, note = "x".repeat(501)) as SafetyService.IncidentResult.Error).code,
        )
    }

    @Test
    fun `admin workflow - ack then resolve, single-winner guards, events`() {
        val rider = user(Role.RIDER)
        val graph = graphWithRide(rider.id)
        val events = mutableListOf<Pair<String, Map<String, String?>>>()
        val safety = SafetyService(
            rides = graph.rideStore, contacts = graph.contactsStore, incidents = graph.safetyStore,
            eventRecorder = { t, p -> events.add(t to p) },
        )
        val incident = (safety.sos(rider, RIDE_SOS) as SafetyService.IncidentResult.Created).incident
        val admin = user(Role.ADMIN_SUPER)

        // Resolve requires a resolution.
        assertEquals("resolution_required", (safety.resolve(admin, incident.id, "  ") as SafetyService.AdminResult.Error).code)
        assertEquals("resolution_too_long", (safety.resolve(admin, incident.id, "x".repeat(501)) as SafetyService.AdminResult.Error).code)

        // Ack OPEN -> ACK; a second ack is 409.
        assertTrue(safety.ack(admin, incident.id) is SafetyService.AdminResult.Updated)
        assertEquals("already_acknowledged", (safety.ack(admin, incident.id) as SafetyService.AdminResult.Error).code)

        // Resolve from ACK; a re-resolve is 409 already_resolved.
        val resolved = safety.resolve(admin, incident.id, "Rider confirmed safe by phone")
        assertTrue(resolved is SafetyService.AdminResult.Updated)
        assertEquals(SafetyIncident.STATUS_RESOLVED, (resolved as SafetyService.AdminResult.Updated).incident.status)
        assertEquals("already_resolved", (safety.resolve(admin, incident.id, "again") as SafetyService.AdminResult.Error).code)
        assertTrue(events.any { it.first == "safety.ack" })
        assertTrue(events.any { it.first == "safety.resolve" })

        // Unknown ids 404 in both actions.
        assertEquals("incident_not_found", (safety.ack(admin, "nope") as SafetyService.AdminResult.Error).code)
        assertEquals("incident_not_found", (safety.resolve(admin, "nope", "x") as SafetyService.AdminResult.Error).code)
    }

    @Test
    fun `store contract - in-memory and PG agree (list filter, byRide, guarded ack-resolve)`() {
        storeVariants().forEach { (tag, stores) ->
            val rider = user(Role.RIDER, Ids.newId())
            val (contacts, incidents) = stores
            val c1 = contacts.insert(EmergencyContact(Ids.newId(), rider.id, "Mom", "+33611111111", 100))
            contacts.insert(EmergencyContact(Ids.newId(), rider.id, "Bro", "+33622222222", 101))
            contacts.insert(EmergencyContact(Ids.newId(), Ids.newId(), "Other", "+33633333333", 102))
            assertEquals(2, contacts.list(rider.id).size, "[$tag] only the owner's contacts")
            assertEquals(c1.id, contacts.list(rider.id).first().id, "[$tag] oldest first")
            assertTrue(contacts.delete(rider.id, c1.id), "[$tag] owner delete")
            assertTrue(!contacts.delete(rider.id, c1.id), "[$tag] double delete false")

            if (tag == "postgres") seedIncidentRide(rider.id)
            val a = incidents.insert(
                SafetyIncident(
                    id = Ids.newId(), rideId = RIDE_SOS, reporterId = rider.id, reporterRole = "RIDER",
                    type = SafetyIncident.TYPE_SOS, status = SafetyIncident.STATUS_OPEN,
                    contactsJson = """[{"name":"Mom","phone":"+33611111111"}]""", note = null,
                    ackedBy = null, ackedAtEpochSec = null, resolution = null, resolvedBy = null,
                    resolvedAtEpochSec = null, createdAtEpochSec = 200,
                ),
            )
            val b = incidents.insert(
                a.copy(id = Ids.newId(), type = SafetyIncident.TYPE_CHECKIN_ALERT, contactsJson = null, note = "late", createdAtEpochSec = 300),
            )
            assertEquals(2, incidents.list(null, 10, 0).size, "[$tag] no filter")
            // Both are OPEN at this point; newest first = b (created 300) then a (200).
            assertEquals(listOf(b.id, a.id), incidents.list(SafetyIncident.STATUS_OPEN, 10, 0).map { it.id }, "[$tag] status filter, newest first")
            assertEquals(2, incidents.byRide(RIDE_SOS).size, "[$tag] byRide oldest first")
            assertEquals(a.id, incidents.byRide(RIDE_SOS).first().id, "[$tag] byRide oldest first")

            // Guarded ack: second ack loses.
            val acked = incidents.ack(a.id, ADMIN_1, 400)
            assertTrue(acked != null && acked.status == SafetyIncident.STATUS_ACK, "[$tag] ack OPEN")
            assertNull(incidents.ack(a.id, ADMIN_1, 401), "[$tag] re-ack refused")

            // Resolve from ACK; re-resolve loses; unknown 404-shaped null.
            val resolved = incidents.resolve(a.id, ADMIN_1, "closed", 500)
            assertTrue(resolved != null && resolved.status == SafetyIncident.STATUS_RESOLVED, "[$tag] resolve from ACK")
            assertNull(incidents.resolve(a.id, ADMIN_1, "again", 501), "[$tag] re-resolve refused")
            assertNull(incidents.resolve(UNKNOWN_INCIDENT, ADMIN_1, "x", 502), "[$tag] unknown id")
            // Direct OPEN -> RESOLVED is allowed (ack is a courtesy, not a gate).
            assertTrue(incidents.resolve(b.id, ADMIN_1, "straight", 600) != null, "[$tag] OPEN -> RESOLVED")
        }
    }

    private fun storeVariants(): List<Pair<String, Pair<EmergencyContactStore, SafetyStore>>> {
        val list = mutableListOf(
            "in-memory" to Pair(
                InMemoryEmergencyContactStore() as EmergencyContactStore,
                InMemorySafetyStore() as SafetyStore,
            ),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            // Per-test cleanup (r47b lesson): the PG tables persist across tests/runs and
            // the contract asserts ABSOLUTE list sizes (list(null,10,0).size == 2) -
            // leftovers from a sibling test (or a previous run) would break it.
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                c.createStatement().use { st ->
                    st.executeUpdate("DELETE FROM safety_incidents")
                    st.executeUpdate("DELETE FROM emergency_contacts")
                }
            }
            list.add(
                "postgres" to Pair(
                    com.ridehailing.backend.db.PgEmergencyContactStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) },
                    com.ridehailing.backend.db.PgSafetyStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) },
                ),
            )
        }
        return list
    }

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    /** PG needs a real rides row for the incident ride_id FK (V5 minimal set, raw SQL). */
    private fun seedIncidentRide(riderId: String) {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
            c.prepareStatement(
                "INSERT INTO app_user (id, display_name, role, status, locale) " +
                    "VALUES (?::uuid, 'safety-contract-seed', 'RIDER', 'ACTIVE', 'en') ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setString(1, riderId)
                ps.executeUpdate()
            }
            c.prepareStatement(
                "INSERT INTO rides (id, rider_id, status, city, ride_type, payment_method, pickup_lat, pickup_lon, " +
                    "dropoff_lat, dropoff_lon, quote_json, quote_signature, quote_amount_minor, quote_currency, " +
                    "quote_valid_until, quote_issued_at, quote_mode) " +
                    "VALUES (?::uuid, ?::uuid, 'REQUESTED', 'monaco', 'standard', 'CASH', 0, 0, 0, 0, '{}', '', 1000, 'EUR', " +
                    "to_timestamp(0), to_timestamp(0), 'upfront_locked') ON CONFLICT (id) DO NOTHING",
            ).use { ps ->
                ps.setString(1, RIDE_SOS)
                ps.setString(2, riderId)
                ps.executeUpdate()
            }
        }
    }

    // ------------------------- route flows + RBAC -------------------------

    private fun withApp(graph: AuthGraph = AuthGraph(), block: suspend (HttpClient, AuthGraph) -> Unit) =
        testApplication {
            application { module(testProfile = false, auth = graph) }
            block(client, graph)
        }

    private fun createUserIn(graph: AuthGraph, phone: String, role: Role): User {
        val user = User(
            id = Ids.newId(), phone = phone, email = null,
            passwordHash = graph.passwords.hash("password-1"),
            displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        graph.users.insert(user)
        return user
    }

    private val bookingBody = """
        {"pickupLat":43.7384,"pickupLon":7.4246,"dropoffLat":43.7543,"dropoffLon":7.4312,
         "city":"monaco","rideType":"standard","paymentMethod":"CASH"}
    """.trimIndent()

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    private suspend fun HttpClient.deleteJson(path: String, token: String): HttpResponse =
        delete(path) { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun HttpClient.getToken(identifier: String, password: String): String {
        val res = postJson("/v1/auth/login/password", """{"identifier":"$identifier","password":"$password"}""")
        assertEquals(HttpStatusCode.OK, res.status)
        return Json.parseToJsonElement(res.bodyAsText()).jsonObject["tokens"]!!
            .jsonObject["accessToken"]!!.jsonPrimitive.content
    }

    @Test
    fun `contacts routes - self-service CRUD + verbatim refusals`() = withApp { client, graph ->
        createUserIn(graph, "33650000301", Role.RIDER)
        val token = client.getToken("33650000301", "password-1")
        // Unauthorized never leaks the queue.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me/contacts").status)
        val added = client.postJson("/v1/me/contacts", """{"name":"Mom","phone":"+33611111111"}""", token)
        assertEquals(HttpStatusCode.Created, added.status, added.bodyAsText())
        val id = added.json()["id"]!!.jsonPrimitive.content
        val listed = client.get("/v1/me/contacts") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
        assertTrue(listed.bodyAsText().contains("Mom"))
        // Value rules surface verbatim.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/me/contacts", """{"name":"","phone":"+33611111111"}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/me/contacts", """{"name":"x","phone":"12"}""", token).status)
        // Owner-guarded delete + 404 on the repeat.
        assertEquals(HttpStatusCode.NoContent, client.deleteJson("/v1/me/contacts/$id", token).status)
        assertEquals(HttpStatusCode.NotFound, client.deleteJson("/v1/me/contacts/$id", token).status)
    }

    @Test
    fun `sos + checkin routes - participant gates, RBAC on the admin queue`() = withApp { client, graph ->
        createUserIn(graph, "33650000311", Role.RIDER)
        val riderToken = client.getToken("33650000311", "password-1")
        createUserIn(graph, "33650000312", Role.RIDER)
        val outsiderToken = client.getToken("33650000312", "password-1")
        createUserIn(graph, "33650000313", Role.ADMIN_SUPPORT)
        val supportToken = client.getToken("33650000313", "password-1")
        createUserIn(graph, "33650000314", Role.ADMIN_READONLY)
        val readonlyToken = client.getToken("33650000314", "password-1")
        val rideId = client.postJson("/v1/rides", bookingBody, riderToken).json()["id"]!!.jsonPrimitive.content

        // SOS: participant 201 with the snapshot; outsider 403; bad path 404.
        assertEquals(HttpStatusCode.Created, client.postJson("/v1/rides/$rideId/sos", "", riderToken).status)
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/rides/$rideId/sos", "", outsiderToken).status)
        assertEquals(HttpStatusCode.NotFound, client.postJson("/v1/rides/nope/sos", "", riderToken).status)

        // Check-in: ok=true 200 with a null incident; ok=false 201 with an incident.
        val okBody = """{"ok":true}"""
        val ok = client.postJson("/v1/rides/$rideId/checkin", okBody, riderToken)
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        assertTrue(ok.json()["incident"]!!.toString() == "null")
        val alert = client.postJson("/v1/rides/$rideId/checkin", """{"ok":false,"note":"wrong way"}""", riderToken)
        assertEquals(HttpStatusCode.Created, alert.status, alert.bodyAsText())
        assertEquals("CHECKIN_ALERT", alert.json()["incident"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        // Shape rule: missing ok = 400 invalid_body.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/rides/$rideId/checkin", """{"note":"x"}""", riderToken).status)

        // Admin queue: SUPPORT sees it (SAFETY_READ), READONLY does not, rider never.
        val queue = client.get("/v1/admin/safety-incidents") { header(HttpHeaders.Authorization, "Bearer $supportToken") }
        assertEquals(HttpStatusCode.OK, queue.status, queue.bodyAsText())
        assertTrue(queue.bodyAsText().contains("CHECKIN_ALERT"))
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/safety-incidents") { header(HttpHeaders.Authorization, "Bearer $readonlyToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/safety-incidents") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)

        // Workflow: ack (SUPPORT holds SAFETY_WRITE), re-ack 409, resolve, re-resolve 409.
        val incidentId = alert.json()["incident"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/admin/safety-incidents/$incidentId/ack", "", supportToken).status)
        assertEquals(HttpStatusCode.Conflict, client.postJson("/v1/admin/safety-incidents/$incidentId/ack", "", supportToken).status)
        val resolved = client.postJson("/v1/admin/safety-incidents/$incidentId/resolve", """{"resolution":"rider confirmed safe"}""", supportToken)
        assertEquals(HttpStatusCode.OK, resolved.status, resolved.bodyAsText())
        assertEquals(HttpStatusCode.Conflict, client.postJson("/v1/admin/safety-incidents/$incidentId/resolve", """{"resolution":"again"}""", supportToken).status)
        // Unknown id 404; missing resolution 400 invalid_body at the shape, 400 resolution_required at the value.
        assertEquals(HttpStatusCode.NotFound, client.postJson("/v1/admin/safety-incidents/nope/ack", "", supportToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/admin/safety-incidents/$incidentId/resolve", "", supportToken).status)
    }
}
