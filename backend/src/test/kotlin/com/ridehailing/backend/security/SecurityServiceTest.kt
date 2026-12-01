package com.ridehailing.backend.security

import com.ridehailing.backend.AuthGraph
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.module
import io.ktor.client.HttpClient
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
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.flywaydb.core.Flyway

/**
 * P9-4 security center: the DETECTION rules (NEW_DEVICE/NEW_IP exactly once per
 * unseen key, FAILED_LOGIN_SPIKE threshold + dedup + success-clear + resolve-rearm),
 * the QUEUE workflow (privacy requests, doc re-checks, resolve single-winner, GDPR
 * delete fulfillment through AdminService.deleteUser), the ROUTE flows (verbatim
 * codes, RBAC 401/403 on the SECURITY_READ/WRITE surface), and the STORE contract
 * (in-memory + Postgres when reachable, SafetyServiceTest pattern - Flyway V21).
 */
class SecurityServiceTest {

    // ------------------------- detection rules -------------------------

    private fun center(): Pair<SecurityCenter, InMemorySecurityEventStore> {
        val events = InMemorySecurityEventStore()
        val sightings = InMemorySecuritySightingStore()
        var now = Instant.ofEpochSecond(1000)
        val c = SecurityCenter(
            events = events,
            sightings = sightings,
            idGen = { Ids.newId() },
            clock = { now },
        )
        return c to events
    }

    @Test
    fun `first login from a device label appends NEW_DEVICE exactly once per (user, device)`() {
        val (center, events) = center()
        center.onAuthSuccess("user-1", null, "pixel-8", null)
        center.onAuthSuccess("user-1", null, "pixel-8", null)
        center.onAuthSuccess("user-1", null, "pixel-9", null)
        center.onAuthSuccess("user-2", null, "pixel-8", null)
        val newDevices = events.list(null, SecurityEventType.NEW_DEVICE, null, 100, 0)
        assertEquals(3, newDevices.size, "u1-pixel8, u1-pixel9, u2-pixel8")
        assertTrue(newDevices.all { it.status == SecurityEventStatus.OPEN })
    }

    @Test
    fun `first login from an IP appends NEW_IP exactly once per user - labels and IPs compose`() {
        val (center, events) = center()
        center.onAuthSuccess("user-1", null, "pixel-8", "10.0.0.1")
        center.onAuthSuccess("user-1", null, "pixel-8", "10.0.0.1")
        center.onAuthSuccess("user-1", null, null, "10.0.0.2")
        assertEquals(1, events.list(null, SecurityEventType.NEW_DEVICE, null, 100, 0).size)
        assertEquals(2, events.list(null, SecurityEventType.NEW_IP, null, 100, 0).size)
    }

    @Test
    fun `blank device labels and IPs are ignored`() {
        val (center, events) = center()
        center.onAuthSuccess("user-1", null, "  ", "")
        center.onAuthSuccess("user-1", null, null, null)
        assertTrue(events.list(null, null, null, 100, 0).isEmpty())
    }

    @Test
    fun `failed login spike fires at the threshold, dedups while OPEN, carries the identifier key`() {
        val (center, events) = center()
        repeat(FailedLoginWindow.THRESHOLD - 1) { center.onLoginFailure("victim@example.com", "10.0.0.9") }
        assertTrue(events.list(null, SecurityEventType.FAILED_LOGIN_SPIKE, null, 100, 0).isEmpty(), "4 failures: no spike")
        center.onLoginFailure("victim@example.com", "10.0.0.9")
        val spikes = events.list(null, SecurityEventType.FAILED_LOGIN_SPIKE, null, 100, 0)
        assertEquals(1, spikes.size, "5th failure crosses the threshold")
        assertTrue(spikes.first().detail!!.startsWith("victim@example.com x${FailedLoginWindow.THRESHOLD}"))
        assertEquals(null, spikes.first().userId, "spike keys on the ATTEMPTED identifier - userId is null")
        repeat(FailedLoginWindow.THRESHOLD * 3) { center.onLoginFailure("victim@example.com", "10.0.0.9") }
        assertEquals(1, events.list(null, SecurityEventType.FAILED_LOGIN_SPIKE, null, 100, 0).size, "dedup while OPEN")
    }

    @Test
    fun `distinct identifiers spike independently and a successful login clears the window`() {
        val (center, events) = center()
        repeat(FailedLoginWindow.THRESHOLD) { center.onLoginFailure("a@example.com", null) }
        repeat(FailedLoginWindow.THRESHOLD - 1) { center.onLoginFailure("b@example.com", null) }
        assertEquals(1, events.list(null, SecurityEventType.FAILED_LOGIN_SPIKE, null, 100, 0).size)
        center.onAuthSuccess("user-1", "b@example.com", null, null)
        repeat(FailedLoginWindow.THRESHOLD - 1) { center.onLoginFailure("b@example.com", null) }
        assertEquals(1, events.list(null, SecurityEventType.FAILED_LOGIN_SPIKE, null, 100, 0).size, "the success reset the window")
    }

    @Test
    fun `a resolved spike can fire again`() {
        val (center, events) = center()
        repeat(FailedLoginWindow.THRESHOLD) { center.onLoginFailure("c@example.com", null) }
        val spike = events.list(null, SecurityEventType.FAILED_LOGIN_SPIKE, null, 100, 0).first()
        events.resolve(spike.id, "investigated", 2000)
        repeat(FailedLoginWindow.THRESHOLD) { center.onLoginFailure("c@example.com", null) }
        assertEquals(2, events.list(null, SecurityEventType.FAILED_LOGIN_SPIKE, null, 100, 0).size)
    }

    // ------------------------- queue workflow -------------------------

    private fun service(events: SecurityEventStore = InMemorySecurityEventStore()): Pair<SecurityService, AuthGraph> {
        val graph = AuthGraph()
        val admin = com.ridehailing.backend.rbac.AdminService(
            users = graph.users,
            passwords = graph.passwords,
            tokens = graph.tokens,
            eventRecorder = { _, _ -> },
        )
        val svc = SecurityService(
            events = events,
            users = graph.users,
            admin = admin,
            eventRecorder = { _, _ -> },
        )
        return svc to graph
    }

    private fun user(role: Role, id: String = Ids.newId()) = User(
        id = id, phone = null, email = null, passwordHash = null,
        displayName = "U-$id", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    @Test
    fun `privacy requests queue with note validation and an owner-only list`() {
        val (svc, graph) = service()
        val rider = user(Role.RIDER)
        graph.users.insert(rider)
        assertIs<SecurityService.RequestResult.Created>(svc.requestExport(rider, "Please send my data"))
        assertIs<SecurityService.RequestResult.Created>(svc.requestDelete(rider, null))
        assertIs<SecurityService.RequestResult.Error>(
            svc.requestExport(rider, "x".repeat(SecurityCenter.NOTE_MAX_CODE_POINTS + 1)),
        )
        val own = svc.ownRequests(rider.id, 50, 0)
        assertEquals(2, own.size)
        assertTrue(own.all { it.userId == rider.id })
        assertEquals(
            setOf(SecurityEventType.DATA_EXPORT_REQUEST.name, SecurityEventType.DATA_DELETE_REQUEST.name),
            own.map { it.type.name }.toSet(),
        )
        assertTrue(svc.ownRequests("someone-else", 50, 0).isEmpty())
    }

    @Test
    fun `resolve is a single-winner with the safety-pattern verbatim codes`() {
        val (svc, graph) = service()
        val rider = user(Role.RIDER)
        graph.users.insert(rider)
        val created = assertIs<SecurityService.RequestResult.Created>(svc.requestExport(rider, null)).event
        assertEquals("resolution_required", (svc.resolve(created.id, "  ") as SecurityService.AdminResult.Error).code)
        assertEquals("resolution_too_long", (svc.resolve(created.id, "r".repeat(513)) as SecurityService.AdminResult.Error).code)
        val updated = assertIs<SecurityService.AdminResult.Updated>(svc.resolve(created.id, "export bundle sent"))
        assertEquals(SecurityEventStatus.RESOLVED, updated.event.status)
        assertEquals("export bundle sent", updated.event.resolution)
        assertEquals("already_resolved", (svc.resolve(created.id, "second winner") as SecurityService.AdminResult.Error).code)
        assertEquals("security_event_not_found", (svc.resolve("no-such-id", "x") as SecurityService.AdminResult.Error).code)
    }

    @Test
    fun `doc re-check requires a known user`() {
        val (svc, graph) = service()
        val driver = user(Role.DRIVER)
        graph.users.insert(driver)
        assertEquals("user_not_found", (svc.createDocRecheck("ghost-user", null) as SecurityService.AdminResult.Error).code)
        val created = assertIs<SecurityService.AdminResult.Updated>(svc.createDocRecheck(driver.id, "license expiry follows up"))
        assertEquals(SecurityEventType.DOC_RECHECK, created.event.type)
        assertEquals(driver.id, created.event.userId)
        assertEquals("note_too_long", (svc.createDocRecheck(driver.id, "x".repeat(SecurityCenter.NOTE_MAX_CODE_POINTS + 1)) as SecurityService.AdminResult.Error).code)
    }

    @Test
    fun `GDPR delete fulfillment drives a REAL deletion - status, sessions, resolve, 409 on repeat`() {
        val (svc, graph) = service()
        val rider = user(Role.RIDER)
        graph.users.insert(rider)
        val superUser = user(Role.ADMIN_SUPER)
        graph.users.insert(superUser)
        val request = assertIs<SecurityService.RequestResult.Created>(svc.requestDelete(rider, "erase me")).event
        val exportReq = assertIs<SecurityService.RequestResult.Created>(svc.requestExport(rider, null)).event
        // Only DATA_DELETE_REQUEST events fulfill: export request -> 409 not_a_delete_request
        // (409, NOT 400 - ST202 run 46591227124: the event exists, so a wrong type is a
        // state CONFLICT; a schema-valid request must never draw a validation-class code).
        val wrongType = svc.fulfillDelete(superUser, exportReq.id) as SecurityService.FulfillResult.Error
        assertEquals(409, wrongType.status)
        assertEquals("not_a_delete_request", wrongType.code)
        assertEquals("security_event_not_found", (svc.fulfillDelete(superUser, "ghost-event") as SecurityService.FulfillResult.Error).code)
        val fulfilled = assertIs<SecurityService.FulfillResult.Deleted>(svc.fulfillDelete(superUser, request.id))
        assertEquals(UserStatus.DELETED, fulfilled.user.status)
        assertEquals("account_deleted", fulfilled.event.resolution)
        assertEquals(UserStatus.DELETED, graph.users.findById(rider.id)!!.status)
        assertTrue(graph.tokens.sessionsOf(rider.id).isEmpty(), "every session revoked")
        assertEquals("already_resolved", (svc.fulfillDelete(superUser, request.id) as SecurityService.FulfillResult.Error).code)
    }

    @Test
    fun `self-delete is forbidden and an already-DELETED target answers user_not_found`() {
        val (svc, graph) = service()
        val superUser = user(Role.ADMIN_SUPER)
        graph.users.insert(superUser)
        val request = assertIs<SecurityService.RequestResult.Created>(
            svc.requestDelete(superUser, "trying to erase myself"),
        ).event
        assertEquals("self_delete_forbidden", (svc.fulfillDelete(superUser, request.id) as SecurityService.FulfillResult.Error).code)
        val other = user(Role.RIDER)
        graph.users.insert(other)
        val req2 = assertIs<SecurityService.RequestResult.Created>(svc.requestDelete(other, null)).event
        graph.users.update(other.copy(status = UserStatus.DELETED))
        assertEquals("user_not_found", (svc.fulfillDelete(superUser, req2.id) as SecurityService.FulfillResult.Error).code)
    }

    // ------------------------- store contract -------------------------

    companion object {
        // VALID-UUID fixture ids (PG casts with ?::uuid - literals fail the cast; the
        // r46/r47 lesson). Hex letters only.
        const val RIDER_1 = "f0000000-0000-0000-0000-00000000f001"
        const val RIDER_2 = "f0000000-0000-0000-0000-00000000f002"
    }

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    @Test
    fun `store contract - in-memory and PG agree (filters, newest first, single-winner resolve, sightings)`() {
        val variants = mutableListOf<Pair<String, Pair<SecurityEventStore, SecuritySightingStore>>>(
            "in-memory" to Pair(InMemorySecurityEventStore() as SecurityEventStore, InMemorySecuritySightingStore() as SecuritySightingStore),
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            // Per-test cleanup (r47b lesson): the PG tables persist across runs and the
            // contract asserts ABSOLUTE list sizes. The fixture users must EXIST: the
            // V21 security_event.user_id carries an app_user FK (run 46588317973).
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                c.createStatement().use { st ->
                    st.executeUpdate("DELETE FROM security_event")
                    st.executeUpdate("DELETE FROM security_sighting")
                    st.executeUpdate("DELETE FROM app_user WHERE id IN ('$RIDER_1','$RIDER_2')")
                }
                listOf(RIDER_1, RIDER_2).forEach { uid ->
                    c.prepareStatement(
                        "INSERT INTO app_user (id, display_name, role, status, locale) " +
                            "VALUES (?::uuid, 'security-contract-seed', 'RIDER', 'ACTIVE', 'en') ON CONFLICT (id) DO NOTHING",
                    ).use { ps ->
                        ps.setString(1, uid)
                        ps.executeUpdate()
                    }
                }
            }
            variants.add(
                "postgres" to Pair(
                    com.ridehailing.backend.db.PgSecurityEventStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) },
                    com.ridehailing.backend.db.PgSecuritySightingStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) },
                ),
            )
        }
        variants.forEach { (tag, stores) ->
            val (events, sightings) = stores
            val e1 = events.append(
                SecurityEvent(Ids.newId(), SecurityEventType.DATA_EXPORT_REQUEST, RIDER_1, "please", SecurityEventStatus.OPEN, 200),
            )
            val e2 = events.append(
                e1.copy(id = Ids.newId(), type = SecurityEventType.NEW_DEVICE, userId = RIDER_2, detail = "pixel-8", createdAtEpochSec = 300),
            )
            val e3 = events.append(
                e1.copy(id = Ids.newId(), type = SecurityEventType.FAILED_LOGIN_SPIKE, userId = null, detail = "ghost@example.com x5", createdAtEpochSec = 100),
            )
            assertEquals(3, events.list(null, null, null, 50, 0).size, "[$tag] no filter")
            assertEquals(listOf(e2.id, e1.id, e3.id), events.list(null, null, null, 50, 0).map { it.id }, "[$tag] newest first")
            assertEquals(1, events.list(SecurityEventStatus.OPEN, SecurityEventType.DATA_EXPORT_REQUEST, null, 50, 0).size, "[$tag] status+type filter")
            assertEquals(1, events.list(null, null, RIDER_1, 50, 0).size, "[$tag] user filter (RIDER_2 + null-user spike excluded)")
            assertEquals(1, events.list(null, null, null, 1, 1).size, "[$tag] offset paging")
            assertTrue(events.hasOpen(SecurityEventType.NEW_DEVICE, "pixel-8"), "[$tag] hasOpen key match")
            assertTrue(!events.hasOpen(SecurityEventType.NEW_DEVICE, "other-key"), "[$tag] hasOpen key miss")

            // Single-winner resolve; re-resolve keeps the FIRST winner's resolution.
            val resolved = events.resolve(e1.id, "bundle sent", 400)
            assertTrue(resolved != null && resolved.status == SecurityEventStatus.RESOLVED, "[$tag] resolve OPEN")
            assertNull(events.resolve(e1.id, "again", 401), "[$tag] re-resolve refused")
            assertNull(events.resolve("00000000-0000-0000-0000-00000000dead", "x", 402), "[$tag] unknown id")

            // Sightings: firstSeen TRUE exactly once per (user, kind, key).
            assertTrue(sightings.firstSeen(RIDER_1, SecurityCenter.KIND_DEVICE, "pixel-8", 500), "[$tag] first sighting")
            assertTrue(!sightings.firstSeen(RIDER_1, SecurityCenter.KIND_DEVICE, "pixel-8", 501), "[$tag] repeat sighting")
            assertTrue(sightings.firstSeen(RIDER_1, SecurityCenter.KIND_IP, "10.0.0.1", 502), "[$tag] other kind")
            assertTrue(!sightings.firstSeen(RIDER_1, SecurityCenter.KIND_IP, "10.0.0.1", 503), "[$tag] repeat IP")
            assertTrue(sightings.firstSeen(RIDER_2, SecurityCenter.KIND_DEVICE, "pixel-8", 504), "[$tag] other user same key")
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

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    private suspend fun HttpClient.getJson(path: String, token: String): HttpResponse =
        get(path) { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun HttpClient.getToken(identifier: String, password: String): String {
        val res = postJson("/v1/auth/login/password", """{"identifier":"$identifier","password":"$password"}""")
        assertEquals(HttpStatusCode.OK, res.status)
        return Json.parseToJsonElement(res.bodyAsText()).jsonObject["tokens"]!!
            .jsonObject["accessToken"]!!.jsonPrimitive.content
    }

    @Test
    fun `privacy routes - rider requests queue + owner-scoped list + verbatim refusals`() = withApp { client, graph ->
        createUserIn(graph, "33650000401", Role.RIDER)
        val token = client.getToken("33650000401", "password-1")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/privacy/requests").status)
        assertEquals(HttpStatusCode.Unauthorized, client.postJson("/v1/privacy/export-request", "").status)

        val export = client.postJson("/v1/privacy/export-request", """{"note":"send me everything"}""", token)
        assertEquals(HttpStatusCode.Created, export.status, export.bodyAsText())
        assertEquals("DATA_EXPORT_REQUEST", export.json()["type"]!!.jsonPrimitive.content)
        assertEquals("OPEN", export.json()["status"]!!.jsonPrimitive.content)

        val delete = client.postJson("/v1/privacy/delete-request", "", token)
        assertEquals(HttpStatusCode.Created, delete.status, delete.bodyAsText())

        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/privacy/export-request", """{"note":"${"x".repeat(201)}"}""", token).status)

        // ST201 (run 46591227124): a PRESENT-but-non-string note is schema-invalid ->
        // 400 invalid_body, never silently coerced to null + 201.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/privacy/export-request", """{"note":{}}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/privacy/delete-request", """{"note":null}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/privacy/export-request", """{"note":42}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/privacy/export-request", """["note"]""", token).status, "non-object body")

        val list = client.getJson("/v1/privacy/requests", token)
        assertEquals(HttpStatusCode.OK, list.status, list.bodyAsText())
        assertEquals(2, list.json()["requests"]!!.toString().split("\"type\"").size - 1, "both own requests listed")

        // A second rider sees NOTHING of the first rider's requests.
        createUserIn(graph, "33650000402", Role.RIDER)
        val otherToken = client.getToken("33650000402", "password-1")
        val otherList = client.getJson("/v1/privacy/requests", otherToken)
        assertTrue(!otherList.bodyAsText().contains("send me everything"), "owner-scoped list")
    }

    @Test
    fun `admin security routes - RBAC matrix (super+ops see it, support-verifier-finance-readonly-rider do not) + workflow`() = withApp { client, graph ->
        createUserIn(graph, "33650000403", Role.RIDER)
        val riderToken = client.getToken("33650000403", "password-1")
        createUserIn(graph, "33650000404", Role.ADMIN_OPS)
        val opsToken = client.getToken("33650000404", "password-1")
        createUserIn(graph, "33650000405", Role.ADMIN_SUPPORT)
        val supportToken = client.getToken("33650000405", "password-1")
        createUserIn(graph, "33650000406", Role.ADMIN_VERIFIER)
        val verifierToken = client.getToken("33650000406", "password-1")
        createUserIn(graph, "33650000407", Role.ADMIN_READONLY)
        val readonlyToken = client.getToken("33650000407", "password-1")
        createUserIn(graph, "33650000408", Role.ADMIN_SUPER)
        val superToken = client.getToken("33650000408", "password-1")

        // Rider queues a delete request.
        val deleteReq = client.postJson("/v1/privacy/delete-request", """{"note":"leaving the platform"}""", riderToken)
        val eventId = deleteReq.json()["id"]!!.jsonPrimitive.content

        // RBAC: READ 200 for super+ops; 403 for everyone else (readonly does NOT observe queues).
        assertEquals(HttpStatusCode.OK, client.getJson("/v1/admin/security/events", superToken).status)
        assertEquals(HttpStatusCode.OK, client.getJson("/v1/admin/security/events", opsToken).status)
        assertEquals(HttpStatusCode.Forbidden, client.getJson("/v1/admin/security/events", supportToken).status)
        assertEquals(HttpStatusCode.Forbidden, client.getJson("/v1/admin/security/events", verifierToken).status)
        assertEquals(HttpStatusCode.Forbidden, client.getJson("/v1/admin/security/events", readonlyToken).status)
        assertEquals(HttpStatusCode.Forbidden, client.getJson("/v1/admin/security/events", riderToken).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/admin/security/events").status)

        // Filters + paging shapes.
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/v1/admin/security/events?status=WAT", superToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/v1/admin/security/events?type=WAT", superToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/v1/admin/security/events?limit=0", superToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/v1/admin/security/events?offset=-1", superToken).status)
        val filtered = client.getJson("/v1/admin/security/events?status=OPEN&type=DATA_DELETE_REQUEST", superToken)
        assertTrue(filtered.bodyAsText().contains("leaving the platform"))
        assertEquals(0, client.getJson("/v1/admin/security/events?offset=5000", superToken).json()["events"]!!.toString().split("\"type\"").size - 1)

        // Detail + 404.
        assertEquals(HttpStatusCode.OK, client.getJson("/v1/admin/security/events/$eventId", superToken).status)
        assertEquals(HttpStatusCode.NotFound, client.getJson("/v1/admin/security/events/00000000-0000-0000-0000-00000000dead", superToken).status)

        // Workflow guards: WRITE is ops+super only.
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/admin/security/events/$eventId/resolve", """{"resolution":"x"}""", supportToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/admin/security/events/$eventId/resolve", "", superToken).status, "missing resolution body")
        assertEquals("resolution_required", client.postJson("/v1/admin/security/events/$eventId/resolve", """{"resolution":"  "}""", superToken).json()["code"]!!.jsonPrimitive.content)
        val resolved = client.postJson("/v1/admin/security/events/$eventId/resolve", """{"resolution":"handled"}""", superToken)
        assertEquals(HttpStatusCode.OK, resolved.status, resolved.bodyAsText())
        assertEquals("already_resolved", client.postJson("/v1/admin/security/events/$eventId/resolve", """{"resolution":"again"}""", superToken).json()["code"]!!.jsonPrimitive.content)

        // Doc re-check: 201 for a real user, 400 user_not_found, RBAC WRITE-only.
        assertEquals(HttpStatusCode.Created, client.postJson("/v1/admin/security/doc-rechecks", """{"userId":"${graph.users.search(null, 50, 0).first { it.role == Role.RIDER && it.phone == "33650000403" }.id}","note":"docs pending"}""", opsToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/admin/security/doc-rechecks", """{"userId":"00000000-0000-0000-0000-00000000dead"}""", opsToken).status)
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/admin/security/doc-rechecks", """{"userId":"00000000-0000-0000-0000-00000000dead"}""", supportToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/admin/security/doc-rechecks", """{"userId":"00000000-0000-0000-0000-00000000dead","note":{}}""", opsToken).status, "ST201: non-string note = invalid_body, never coerced")
    }

    @Test
    fun `GDPR fulfillment route - the delete request REALLY deletes the account + revokes sessions`() = withApp { client, graph ->
        createUserIn(graph, "33650000409", Role.RIDER)
        val riderToken = client.getToken("33650000409", "password-1")
        createUserIn(graph, "33650000410", Role.ADMIN_SUPER)
        val superToken = client.getToken("33650000410", "password-1")

        val req = client.postJson("/v1/privacy/delete-request", "", riderToken)
        val eventId = req.json()["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/admin/security/events/$eventId/fulfill-delete", "", riderToken).status)

        // ST202 (run 46591227124): any OTHER event type is a state conflict on the
        // addressed event -> 409 not_a_delete_request (400 is reserved for invalid input).
        val exportReq = client.postJson("/v1/privacy/export-request", "", riderToken)
        assertEquals(
            HttpStatusCode.Conflict,
            client.postJson("/v1/admin/security/events/${exportReq.json()["id"]!!.jsonPrimitive.content}/fulfill-delete", "", superToken).status,
        )

        val fulfilled = client.postJson("/v1/admin/security/events/$eventId/fulfill-delete", "", superToken)
        assertEquals(HttpStatusCode.OK, fulfilled.status, fulfilled.bodyAsText())
        assertEquals("account_deleted", fulfilled.json()["resolution"]!!.jsonPrimitive.content)

        // The deleted account's token is dead (401) and login answers invalid_credentials.
        assertEquals(HttpStatusCode.Unauthorized, client.getJson("/v1/me", riderToken).status)
        assertEquals(HttpStatusCode.Unauthorized, client.postJson("/v1/auth/login/password", """{"identifier":"33650000409","password":"password-1"}""").status)
        assertEquals(HttpStatusCode.Conflict, client.postJson("/v1/admin/security/events/$eventId/fulfill-delete", "", superToken).status)
    }

    @Test
    fun `login anomaly detection rides the REAL routes - new device and new IP fire once, spike dedups`() = withApp { client, graph ->
        createUserIn(graph, "33650000411", Role.ADMIN_SUPER)
        val superToken = client.getToken("33650000411", "password-1")

        // Fresh rider, first login with a device label + IP.
        createUserIn(graph, "33650000412", Role.RIDER)
        suspend fun loginWith(deviceLabel: String?, ip: String?) {
            client.post("/v1/auth/login/password") {
                contentType(ContentType.Application.Json)
                setBody("""{"identifier":"33650000412","password":"password-1"}""")
                deviceLabel?.let { header("X-Device-Label", it) }
                ip?.let { header("X-Forwarded-For", it) }
            }
        }
        loginWith("pixel-8", "203.0.113.9")
        loginWith("pixel-8", "203.0.113.9")
        val queue = client.getJson("/v1/admin/security/events?limit=500", superToken).json()["events"]!!.toString()
        assertTrue(queue.contains("NEW_DEVICE") && queue.contains("NEW_IP"), "both anomaly types fire")
        val deviceCount = Regex("\"type\":\"NEW_DEVICE\"").findAll(queue).count()
        val ipCount = Regex("\"detail\":\"203\\.0\\.113\\.9\"").findAll(queue).count()
        assertEquals(1, deviceCount, "NEW_DEVICE exactly once per (user, device)")
        assertEquals(1, ipCount, "NEW_IP exactly once per (user, ip)")

        // Failed-login spike: 5 wrong passwords -> ONE spike event, no more on repeat.
        repeat(6) {
            client.postJson("/v1/auth/login/password", """{"identifier":"stuff-target@example.com","password":"wrong"}""")
        }
        val spikes = Regex("\"type\":\"FAILED_LOGIN_SPIKE\"").findAll(
            client.getJson("/v1/admin/security/events?limit=500", superToken).json()["events"]!!.toString(),
        ).count()
        assertEquals(1, spikes, "spike dedup while OPEN")
    }
}
