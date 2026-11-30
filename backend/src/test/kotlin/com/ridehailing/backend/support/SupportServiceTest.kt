package com.ridehailing.backend.support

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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * P8-7 support: the SERVICE rules (create validation, OPEN->ANSWERED first-response
 * anchor, ANSWERED->OPEN re-open, RESOLVED terminal, computed SLA), the ROUTE flows
 * (auth, verbatim codes, RBAC 401/403/404) - SafetyServiceTest pattern.
 */
class SupportServiceTest {

    // ------------------------- service-level rules -------------------------

    private fun user(role: Role, id: String = Ids.newId()) = User(
        id = id, phone = null, email = null, passwordHash = null,
        displayName = "U-$id", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private fun service(
        graph: AuthGraph = AuthGraph(),
        events: MutableList<Pair<String, Map<String, String?>>>? = null,
        clock: () -> java.time.Instant = java.time.Instant::now,
    ): SupportService = SupportService(
        tickets = graph.supportStore,
        rides = graph.rideStore,
        clock = clock,
        eventRecorder = events?.let { list ->
            SupportService.EventRecorder { type, payload -> list.add(type to payload) }
        },
    )

    private fun createdTicket(
        service: SupportService,
        creator: User,
        category: String = SupportTicket.CATEGORY_ISSUE,
        subject: String = "Driver never arrived",
    ): SupportTicket = when (val r = service.create(creator, category, subject, "I waited 20 minutes.", null)) {
        is SupportService.CreateResult.Created -> r.ticket
        else -> throw IllegalStateException("expected created: $r")
    }

    @Test
    fun `create - validation, ride link, first message, event`() {
        val graph = AuthGraph()
        val events = mutableListOf<Pair<String, Map<String, String?>>>()
        val support = service(graph, events)
        val rider = user(Role.RIDER)

        // Value rules surface verbatim (surrogate pairs count once - round-37 rule).
        assertEquals("invalid_category", (support.create(rider, "NOPE", "s", "b", null) as SupportService.CreateResult.Error).code)
        assertEquals("invalid_subject", (support.create(rider, "ISSUE", "  ", "b", null) as SupportService.CreateResult.Error).code)
        assertEquals("subject_too_long", (support.create(rider, "ISSUE", "s".repeat(201), "b", null) as SupportService.CreateResult.Error).code)
        assertEquals("message_required", (support.create(rider, "ISSUE", "s", "  ", null) as SupportService.CreateResult.Error).code)
        assertEquals("message_too_long", (support.create(rider, "ISSUE", "s", "b".repeat(501), null) as SupportService.CreateResult.Error).code)
        // Unknown ride link -> 404 ride_not_found.
        assertEquals(404, (support.create(rider, "ISSUE", "s", "b", "ride-missing") as SupportService.CreateResult.Error).status)
        // Surrogate pairs count ONCE: 150 emoji = 300 UTF-16 chars but 150 code points
        // -> ACCEPTED; 201 emoji = 201 cp -> refused.
        val cpOk = support.create(rider, SupportTicket.CATEGORY_ISSUE, "\uD83D\uDE00".repeat(150), "b", null)
        assertTrue(cpOk is SupportService.CreateResult.Created, "$cpOk")
        val cpOver = support.create(rider, SupportTicket.CATEGORY_ISSUE, "\uD83D\uDE00".repeat(201), "b", null)
        assertEquals("subject_too_long", (cpOver as SupportService.CreateResult.Error).code)

        val ok = support.create(rider, SupportTicket.CATEGORY_BILLING, "Charged twice", "Please check my payment.", null)
        assertTrue(ok is SupportService.CreateResult.Created)
        assertEquals(SupportTicket.STATUS_OPEN, ok.ticket.status)
        assertNull(ok.ticket.firstResponseAtEpochSec)
        assertEquals("Charged twice", ok.ticket.subject)
        assertEquals("Please check my payment.", ok.message.body)
        assertEquals("RIDER", ok.ticket.creatorRole)
        assertTrue(events.any { it.first == "support.ticket_created" && it.second["category"] == "BILLING" })
    }

    @Test
    fun `create - ride link accepted when the ride exists`() {
        val graph = AuthGraph()
        val support = service(graph)
        val rider = user(Role.RIDER)
        graph.rideStore.insert(
            com.ridehailing.backend.rides.Ride(
                id = "ride-sup-1", riderId = rider.id, driverId = null, city = "monaco", rideType = "standard",
                status = com.ridehailing.backend.rides.RideStatus.COMPLETED, paymentMethod = "CASH", note = null,
                pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
                pickupName = null, dropoffName = null,
                quoteJson = "{}", quoteSignature = "sig", quoteAmountMinor = 1000, quoteCurrency = "EUR",
                quoteMode = "upfront_locked", quoteMeteredCapMinor = 1500, quoteIssuedAtEpochSec = 0,
                quoteValidUntilEpochSec = 90, cancelFeeMinor = 0, createdAtEpochSec = 0, updatedAtEpochSec = 0,
            ),
        )
        val r = support.create(rider, SupportTicket.CATEGORY_LOST_ITEM, "Left my umbrella", "Black umbrella.", "ride-sup-1")
        assertTrue(r is SupportService.CreateResult.Created, "$r")
        assertEquals("ride-sup-1", (r as SupportService.CreateResult.Created).ticket.rideId)
    }

    @Test
    fun `thread - admin reply anchors the SLA, participant reply re-opens`() {
        val graph = AuthGraph()
        val support = service(graph)
        val rider = user(Role.RIDER)
        val admin = user(Role.ADMIN_SUPPORT)
        val ticket = createdTicket(support, rider)

        // Participant detail ok; outsider refused.
        assertTrue(support.detail(rider, ticket.id) is SupportService.AccessResult.Found)
        assertEquals("not_your_ticket", (support.detail(user(Role.RIDER), ticket.id) as SupportService.AccessResult.Error).code)
        // Empty message refused.
        assertEquals("message_required", (support.postMessage(rider, ticket.id, "  ") as SupportService.PostResult.Error).code)

        // Admin reply flips OPEN -> ANSWERED with the first-response anchor.
        val adminReply = support.postMessage(admin, ticket.id, "Looking into this now.")
        assertTrue(adminReply is SupportService.PostResult.Posted, "$adminReply")
        assertEquals(SupportTicket.STATUS_ANSWERED, (adminReply as SupportService.PostResult.Posted).ticket.status)
        assertTrue(adminReply.ticket.firstResponseAtEpochSec != null)
        assertTrue(support.messages(ticket.id).size == 2)
        // Participant reply re-opens ANSWERED -> OPEN (inbox semantics).
        val reopen = support.postMessage(rider, ticket.id, "Still waiting.")
        assertTrue(reopen is SupportService.PostResult.Posted)
        assertEquals(SupportTicket.STATUS_OPEN, (reopen as SupportService.PostResult.Posted).ticket.status)

        // Unknown ticket 404 verbatim.
        assertEquals("ticket_not_found", (support.postMessage(admin, "nope", "x") as SupportService.PostResult.Error).code)
    }

    @Test
    fun `resolve - required resolution, terminal state, single-winner events`() {
        val graph = AuthGraph()
        val events = mutableListOf<Pair<String, Map<String, String?>>>()
        val support = service(graph, events)
        val admin = user(Role.ADMIN_SUPPORT)
        val creator = user(Role.RIDER)
        val ticket = createdTicket(support, creator)

        assertEquals("resolution_required", (support.resolve(admin, ticket.id, "  ") as SupportService.ResolveResult.Error).code)
        assertEquals("resolution_too_long", (support.resolve(admin, ticket.id, "r".repeat(501)) as SupportService.ResolveResult.Error).code)
        assertEquals("ticket_not_found", (support.resolve(admin, "nope", "ok") as SupportService.ResolveResult.Error).code)

        // A real admin reply first (anchors the SLA + emits support.ticket_message).
        val posted = support.postMessage(admin, ticket.id, "Investigating now.")
        assertTrue(posted is SupportService.PostResult.Posted, "$posted")

        val done = support.resolve(admin, ticket.id, "Driver contacted, ride refunded.")
        assertTrue(done is SupportService.ResolveResult.Resolved, "$done")
        assertEquals(SupportTicket.STATUS_RESOLVED, (done as SupportService.ResolveResult.Resolved).ticket.status)
        assertTrue(done.ticket.resolvedAtEpochSec != null)
        // Terminal: further messages + re-resolve refused verbatim.
        assertEquals("ticket_resolved", (support.postMessage(creator, ticket.id, "again") as SupportService.PostResult.Error).code)
        assertEquals("ticket_resolved", (support.resolve(admin, ticket.id, "again") as SupportService.ResolveResult.Error).code)
        assertTrue(events.any { it.first == "support.ticket_resolved" && it.second["by"] == admin.id })
        assertTrue(events.any { it.first == "support.ticket_message" })
    }

    @Test
    fun `sla - computed, never stored, breached only while OPEN past due`() {
        val graph = AuthGraph()
        val now = java.time.Instant.parse("2026-01-01T12:00:00Z")
        var clockNow = now
        val support = service(graph, clock = { clockNow })
        val rider = user(Role.RIDER)
        val admin = user(Role.ADMIN_SUPPORT)
        val ticket = createdTicket(support, rider)

        // Fresh ticket: not breached.
        assertFalse(support.slaBreached(ticket))
        assertEquals(ticket.createdAtEpochSec + 86400, support.firstResponseDueAtEpochSec(ticket))

        // 25h old + unanswered -> breached (computed from created_at, no stored flag).
        val stale = graph.supportStore.ticketById(ticket.id)!!.let {
            it.copy(createdAtEpochSec = it.createdAtEpochSec - 25 * 3600)
        }.also { graph.supportStore.insertTicket(it) }
        assertTrue(support.slaBreached(stale))

        // Answered -> the clock stopped; not breached even past due.
        clockNow = now.plusSeconds(25 * 3600)
        val answered = support.postMessage(admin, stale.id, "Here is the answer.")
        assertTrue(answered is SupportService.PostResult.Posted)
        assertFalse(support.slaBreached((answered as SupportService.PostResult.Posted).ticket))

        // Resolved-without-answer past due -> closed work, not breached (V17 rule).
        val graph2 = AuthGraph()
        val support2 = service(graph2, clock = { clockNow })
        val t2 = createdTicket(support2, user(Role.RIDER))
        graph2.supportStore.ticketById(t2.id)!!.let {
            graph2.supportStore.insertTicket(it.copy(createdAtEpochSec = it.createdAtEpochSec - 30 * 3600))
        }
        val closed = support2.resolve(user(Role.ADMIN_OPS), t2.id, "Duplicate of ticket #12.")
        assertTrue(closed is SupportService.ResolveResult.Resolved)
        assertFalse(support2.slaBreached((closed as SupportService.ResolveResult.Resolved).ticket))
    }

    @Test
    fun `list + mine - newest first, status filter, pagination`() {
        val graph = AuthGraph()
        // Staggered clock: distinct createdAt per ticket -> deterministic newest-first order
        // (same-second tickets tie-break by random UUID, which is NOT insertion order).
        var tick = java.time.Instant.parse("2026-01-01T12:00:00Z")
        val support = service(graph, clock = { tick = tick.plusSeconds(10); tick })
        val rider = user(Role.RIDER)
        val rider2 = user(Role.RIDER)
        createdTicket(support, rider, subject = "one")
        createdTicket(support, rider2, category = SupportTicket.CATEGORY_BILLING, subject = "two")
        createdTicket(support, rider, subject = "three")

        assertEquals(3, support.list(null, 50, 0).size)
        assertEquals(listOf("three", "two", "one"), support.list(null, 50, 0).map { it.subject })
        assertEquals(listOf("three", "one"), support.ticketsOfUserForTest(rider.id).map { it.subject })
        assertEquals(listOf("three", "two", "one"), support.list(SupportTicket.STATUS_OPEN, 50, 0).map { it.subject })
        assertEquals(1, support.list(null, 1, 0).size)
        assertEquals(listOf("one"), support.list(null, 50, 2).map { it.subject })
        assertEquals(0, support.list(null, 50, 3).size)
    }

    private fun SupportService.ticketsOfUserForTest(creatorId: String): List<SupportTicket> {
        // mine() takes a User; this helper keeps the list test readable.
        return mine(User(
            id = creatorId, phone = null, email = null, passwordHash = null,
            displayName = "x", role = Role.RIDER, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        ), 50, 0)
    }

    // ------------------------- route flows + RBAC -------------------------

    private fun withApp(graph: AuthGraph = AuthGraph(), block: suspend (HttpClient, AuthGraph) -> Unit) =
        testApplication {
            application { module(testProfile = false, auth = graph) }
            block(client, graph)
        }

    private fun createUserIn(graph: AuthGraph, phone: String, role: Role): User {
        val u = User(
            id = Ids.newId(), phone = phone, email = null,
            passwordHash = graph.passwords.hash("password-1"),
            displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        graph.users.insert(u)
        return u
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    private suspend fun HttpClient.getToken(identifier: String, password: String): String {
        val res = postJson("/v1/auth/login/password", """{"identifier":"$identifier","password":"$password"}""")
        assertEquals(HttpStatusCode.OK, res.status)
        return Json.parseToJsonElement(res.bodyAsText()).jsonObject["tokens"]!!
            .jsonObject["accessToken"]!!.jsonPrimitive.content
    }

    @Test
    fun `participant routes - create, own list, detail guard, verbatim refusals`() = withApp { client, graph ->
        createUserIn(graph, "33650000401", Role.RIDER)
        val riderToken = client.getToken("33650000401", "password-1")
        createUserIn(graph, "33650000402", Role.RIDER)
        val outsiderToken = client.getToken("33650000402", "password-1")

        // Unauthorized never reaches the surface.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/support/tickets").status)

        val created = client.postJson(
            "/v1/support/tickets",
            """{"category":"ISSUE","subject":"Driver never arrived","body":"I waited 20 minutes."}""",
            riderToken,
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val ticketId = created.json()["ticket"]!!.jsonObject["id"]!!.jsonPrimitive.content
        assertEquals("OPEN", created.json()["ticket"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(1, created.json()["messages"]!!.jsonArray.size)
        assertTrue(created.bodyAsText().contains("I waited 20 minutes."))

        // Value rules verbatim.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/support/tickets", """{"category":"NOPE","subject":"s","body":"b"}""", riderToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/support/tickets", """{"category":"ISSUE","subject":"","body":"b"}""", riderToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/support/tickets", """{"category":"ISSUE","subject":"s"}""", riderToken).status)
        assertEquals(HttpStatusCode.NotFound, client.postJson("/v1/support/tickets", """{"category":"ISSUE","subject":"s","body":"b","rideId":"nope"}""", riderToken).status)

        // Own list contains the ticket; detail guard: outsider 403, unknown 404.
        val mine = client.get("/v1/support/tickets") { header(HttpHeaders.Authorization, "Bearer $riderToken") }
        assertEquals(HttpStatusCode.OK, mine.status, mine.bodyAsText())
        assertTrue(mine.bodyAsText().contains("Driver never arrived"))
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/support/tickets/$ticketId") { header(HttpHeaders.Authorization, "Bearer $outsiderToken") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/support/tickets/nope") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)

        // Participant reply -> 200 with the full thread.
        val reply = client.postJson("/v1/support/tickets/$ticketId/messages", """{"body":"Any update?"}""", riderToken)
        assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
        assertTrue(reply.bodyAsText().contains("Any update?"))
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/support/tickets/$ticketId/messages", """{"body":"   "}""", riderToken).status)
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/support/tickets/$ticketId/messages", """{"body":"hi"}""", outsiderToken).status)

        // Pagination shape errors.
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/support/tickets?limit=0") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/support/tickets?offset=-1") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)
    }

    @Test
    fun `admin inbox - RBAC, answer anchors SLA, reopen, resolve terminal`() = withApp { client, graph ->
        createUserIn(graph, "33650000411", Role.RIDER)
        val riderToken = client.getToken("33650000411", "password-1")
        createUserIn(graph, "33650000412", Role.ADMIN_SUPPORT)
        val supportToken = client.getToken("33650000412", "password-1")
        createUserIn(graph, "33650000413", Role.ADMIN_READONLY)
        val readonlyToken = client.getToken("33650000413", "password-1")
        createUserIn(graph, "33650000414", Role.ADMIN_SUPPORT)
        val support2Token = client.getToken("33650000414", "password-1")

        val created = client.postJson(
            "/v1/support/tickets",
            """{"category":"BILLING","subject":"Charged twice","body":"Please check my payment."}""",
            riderToken,
        )
        val ticketId = created.json()["ticket"]!!.jsonObject["id"]!!.jsonPrimitive.content

        // RBAC: SUPPORT sees the inbox, READONLY does not, rider never.
        val queue = client.get("/v1/admin/support-tickets") { header(HttpHeaders.Authorization, "Bearer $supportToken") }
        assertEquals(HttpStatusCode.OK, queue.status, queue.bodyAsText())
        assertTrue(queue.bodyAsText().contains("Charged twice"))
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/support-tickets") { header(HttpHeaders.Authorization, "Bearer $readonlyToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/support-tickets") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/admin/support-tickets").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/admin/support-tickets?status=WAT") { header(HttpHeaders.Authorization, "Bearer $supportToken") }.status)

        // Admin reply: OPEN -> ANSWERED (first-response anchor visible in the DTO).
        val answer = client.postJson("/v1/admin/support-tickets/$ticketId/messages", """{"body":"Refund issued, sorry for the delay."}""", supportToken)
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        assertEquals("ANSWERED", answer.json()["ticket"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertTrue(answer.json()["ticket"]!!.jsonObject["firstResponseAtEpochSec"].toString() != "null")
        assertEquals("false", answer.json()["ticket"]!!.jsonObject["firstResponseBreached"]!!.jsonPrimitive.content)

        // Participant reply re-opens: ticket back to OPEN in the response.
        val reopen = client.postJson("/v1/support/tickets/$ticketId/messages", """{"body":"Thanks, but it is still wrong."}""", riderToken)
        assertEquals("OPEN", reopen.json()["ticket"]!!.jsonObject["status"]!!.jsonPrimitive.content)

        // Status filter + detail.
        assertEquals(HttpStatusCode.OK, client.get("/v1/admin/support-tickets?status=OPEN") { header(HttpHeaders.Authorization, "Bearer $supportToken") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/admin/support-tickets/$ticketId") { header(HttpHeaders.Authorization, "Bearer $support2Token") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/admin/support-tickets/nope") { header(HttpHeaders.Authorization, "Bearer $supportToken") }.status)

        // Resolve: value rules verbatim, terminal 409 on re-resolve AND on further messages.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/admin/support-tickets/$ticketId/resolve", "", supportToken).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/v1/admin/support-tickets/$ticketId/resolve", """{"resolution":"  "}""", supportToken).status)
        val resolved = client.postJson("/v1/admin/support-tickets/$ticketId/resolve", """{"resolution":"Second refund processed."}""", supportToken)
        assertEquals(HttpStatusCode.OK, resolved.status, resolved.bodyAsText())
        assertEquals("RESOLVED", resolved.json()["ticket"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Conflict, client.postJson("/v1/admin/support-tickets/$ticketId/resolve", """{"resolution":"again"}""", supportToken).status)
        // Terminal on BOTH surfaces: the participant path 409s for the creator...
        assertEquals(HttpStatusCode.Conflict, client.postJson("/v1/support/tickets/$ticketId/messages", """{"body":"hello?"}""", riderToken).status)
        // ...and the admin path 403s the rider (SUPPORT_WRITE gate) before anything else.
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/admin/support-tickets/$ticketId/messages", """{"body":"hello?"}""", riderToken).status)
        assertEquals(HttpStatusCode.NotFound, client.postJson("/v1/admin/support-tickets/nope/resolve", """{"resolution":"x"}""", supportToken).status)
    }
}
