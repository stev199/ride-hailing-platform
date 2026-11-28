package com.ridehailing.backend.rides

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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P8-2 rating/report ROUTE flows: the API-level happy paths, the verbatim error
 * codes, the tip ledger conservation on CASH and WALLET rides, the admin report
 * queue RBAC (support-center semantics) and the rating aggregate endpoint.
 * Service-level edges live in RatingsServiceTest; store parity in
 * RatingsReportsStoreContractTest.
 */
class RatingRoutesTest {

    private fun withApp(graph: AuthGraph = AuthGraph(), block: suspend (HttpClient, AuthGraph) -> Unit) =
        testApplication {
            application { module(testProfile = false, auth = graph) }
            block(client, graph)
        }

    private fun createUserIn(graph: AuthGraph, phone: String, role: Role): User {
        val user = User(
            id = Ids.newId(),
            phone = phone, email = null,
            passwordHash = graph.passwords.hash("password-1"),
            displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        graph.users.insert(user)
        return user
    }

    /** The graph's ledger is the port type; tests use the InMemory close-system audit helper. */
    private fun AuthGraph.inMemoryLedger(): com.ridehailing.backend.ledger.InMemoryLedgerStore =
        ledger as com.ridehailing.backend.ledger.InMemoryLedgerStore

    private val bookingBody = """
        {"pickupLat":43.7384,"pickupLon":7.4246,"dropoffLat":43.7543,"dropoffLon":7.4312,
         "city":"monaco","rideType":"standard","paymentMethod":"CASH"}
    """.trimIndent()

    /** Book (rider) -> duty on + accept/arrive/start/complete (driver) -> the COMPLETED ride id. P8-5c: start presents the pickup PIN (the rider detail is its surface). */
    private suspend fun completedRide(client: HttpClient, riderToken: String, driverToken: String, body: String = bookingBody): String {
        val id = client.postJson("/v1/rides", body, riderToken).json()["id"]!!.jsonPrimitive.content
        client.postJson("/v1/driver/duty", """{"online":true,"lat":43.7384,"lon":7.4246}""", driverToken)
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$id/accept", "{}", driverToken).status)
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$id/arrive", "{}", driverToken).status)
        val pin = client.authed("/v1/rides/$id", riderToken).json()["riderPickupPin"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$id/start", """{"pin":"$pin"}""", driverToken).status)
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$id/complete", "{}", driverToken).status)
        return id
    }

    @Test
    fun `happy rate + tip through the API - ledger conserved, myRating round-trips on the ride GET`() = withApp { client, graph ->
        val rider = createUserIn(graph, "33640000001", Role.RIDER)
        val riderToken = client.getToken("33640000001", "password-1")
        val driver = createUserIn(graph, "33640000002", Role.DRIVER)
        val driverToken = client.getToken("33640000002", "password-1")
        val rideId = completedRide(client, riderToken, driverToken)

        val rated = client.postJson(
            "/v1/rides/$rideId/rating",
            """{"stars":5,"comment":"great route","tipMinor":500}""",
            riderToken,
        )
        assertEquals(HttpStatusCode.Created, rated.status, rated.bodyAsText())
        val rating = rated.json()
        assertEquals(driver.id, rating["rateeId"]!!.jsonPrimitive.content)
        assertEquals("RIDER", rating["raterRole"]!!.jsonPrimitive.content)
        assertEquals(500L, rating["tipMinor"]!!.jsonPrimitive.content.toLong())

        // Ledger: rider DEBIT 500 <-> driver CREDIT 500 (commission-free), conserved.
        val riderWallet = graph.ledger.walletFor(rider.id, "EUR")!!
        val driverWallet = graph.ledger.walletFor(driver.id, "EUR")!!
        assertEquals(-500L, riderWallet.balanceMinor)
        assertEquals(500L, driverWallet.balanceMinor)
        assertEquals(0L, graph.inMemoryLedger().snapshotBalances().values.sum())

        // The ride detail round-trips the CALLER's own rating (additive nullable myRating).
        val detail = client.authed("/v1/rides/$rideId", riderToken).json()
        val mine = detail["myRating"]!!.jsonObject
        assertEquals(5, mine["stars"]!!.jsonPrimitive.content.toInt())
        assertEquals("great route", mine["comment"]!!.jsonPrimitive.content)
        assertEquals(500L, mine["tipMinor"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun `second rating is 409 already_rated, stars 0-6 and astral 201-cp comment are the documented 400s`() = withApp { client, graph ->
        createUserIn(graph, "33640000003", Role.RIDER)
        val riderToken = client.getToken("33640000003", "password-1")
        createUserIn(graph, "33640000004", Role.DRIVER)
        val driverToken = client.getToken("33640000004", "password-1")
        val rideId = completedRide(client, riderToken, driverToken)

        assertEquals(HttpStatusCode.Created, client.postJson("/v1/rides/$rideId/rating", """{"stars":5}""", riderToken).status)
        val again = client.postJson("/v1/rides/$rideId/rating", """{"stars":4}""", riderToken)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("already_rated", again.errCode())

        // Fresh ride per refusal (the first ride is already rated by this rider).
        val r2 = completedRide(client, riderToken, driverToken)
        assertEquals("invalid_stars", client.postJson("/v1/rides/$r2/rating", """{"stars":0}""", riderToken).errCode())
        val r3 = completedRide(client, riderToken, driverToken)
        assertEquals("invalid_stars", client.postJson("/v1/rides/$r3/rating", """{"stars":6}""", riderToken).errCode())
        // Round-37: 201 CODE POINTS of astral characters (402 UTF-16 units) -> comment_too_long.
        val r4 = completedRide(client, riderToken, driverToken)
        val astral201 = "\uD83D\uDE00".repeat(201)
        val tooLong = client.postJson("/v1/rides/$r4/rating", """{"stars":5,"comment":"$astral201"}""", riderToken)
        assertEquals(HttpStatusCode.BadRequest, tooLong.status)
        assertEquals("comment_too_long", tooLong.errCode())
        // The integral-float leniency boundary: 1.5 tipMinor is shape-invalid (400 invalid_body).
        val r5 = completedRide(client, riderToken, driverToken)
        assertEquals("invalid_body", client.postJson("/v1/rides/$r5/rating", """{"stars":5,"tipMinor":1.5}""", riderToken).errCode())
    }

    @Test
    fun `not-completed is 409 rating_not_allowed, non-participant is 403 not_your_ride`() = withApp { client, graph ->
        createUserIn(graph, "33640000005", Role.RIDER)
        val riderToken = client.getToken("33640000005", "password-1")

        val requestedId = client.postJson("/v1/rides", bookingBody, riderToken).json()["id"]!!.jsonPrimitive.content
        val mid = client.postJson("/v1/rides/$requestedId/rating", """{"stars":5}""", riderToken)
        assertEquals(HttpStatusCode.Conflict, mid.status)
        assertEquals("rating_not_allowed", mid.errCode())

        // A rider who is not the owner (and a driver who is not assigned) -> 403 not_your_ride.
        createUserIn(graph, "33640000007", Role.RIDER)
        val strangerToken = client.getToken("33640000007", "password-1")
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/rides/$requestedId/rating", """{"stars":5}""", strangerToken).status)
        assertEquals("not_your_ride", client.postJson("/v1/rides/$requestedId/rating", """{"stars":5}""", strangerToken).errCode())
        assertEquals("not_your_ride", client.postJson("/v1/rides/$requestedId/report", """{"category":"ISSUE","description":"x"}""", strangerToken).errCode())
    }

    @Test
    fun `WALLET ride tip is a separate movement - hold captured at completion, tip posts on top`() = withApp { client, graph ->
        val rider = createUserIn(graph, "33640000008", Role.RIDER)
        val riderToken = client.getToken("33640000008", "password-1")
        val driver = createUserIn(graph, "33640000009", Role.DRIVER)
        val driverToken = client.getToken("33640000009", "password-1")
        graph.walletService.adminCredit(rider.id, 10_000, "seed")
        val walletBody = bookingBody.replace("\"CASH\"", "\"WALLET\"")
        val rideId = completedRide(client, riderToken, driverToken, walletBody)

        // Completion captured the fare into POINTS; the tip is a SEPARATE EUR ledger move.
        val charge = client.authed("/v1/rides/$rideId", riderToken).json()["chargeAmountMinor"]!!.jsonPrimitive.content.toLong()
        assertEquals(charge, graph.walletService.balances(driver.id)[com.ridehailing.backend.wallet.WalletService.POINTS], "fare captured at completion")
        val rate = client.postJson("/v1/rides/$rideId/rating", """{"stars":4,"tipMinor":250}""", riderToken)
        assertEquals(HttpStatusCode.Created, rate.status, rate.bodyAsText())
        assertEquals(-250L, graph.ledger.walletFor(rider.id, "EUR")!!.balanceMinor, "tip debited from the EUR cash line")
        assertEquals(250L, graph.ledger.walletFor(driver.id, "EUR")!!.balanceMinor, "tip credited to the driver's EUR wallet")
        assertEquals(0L, graph.inMemoryLedger().snapshotBalances().values.sum(), "double-entry conservation incl. capture")
    }

    @Test
    fun `report + admin resolve lifecycle with the support-center RBAC (403 for non-support)`() = withApp { client, graph ->
        createUserIn(graph, "33640000010", Role.RIDER)
        val riderToken = client.getToken("33640000010", "password-1")
        createUserIn(graph, "33640000011", Role.DRIVER)
        val driverToken = client.getToken("33640000011", "password-1")
        val rideId = completedRide(client, riderToken, driverToken)

        val reported = client.postJson(
            "/v1/rides/$rideId/report",
            """{"category":"LOST_ITEM","description":"phone left on the back seat"}""",
            riderToken,
        )
        assertEquals(HttpStatusCode.Created, reported.status, reported.bodyAsText())
        val reportId = reported.json()["id"]!!.jsonPrimitive.content
        assertEquals("OPEN", reported.json()["status"]!!.jsonPrimitive.content)
        assertEquals("invalid_category", client.postJson("/v1/rides/$rideId/report", """{"category":"SPAM","description":"x"}""", riderToken).errCode())
        assertEquals("description_required", client.postJson("/v1/rides/$rideId/report", """{"category":"ISSUE","description":"  "}""", riderToken).errCode())

        val support = createUserIn(graph, "33640000016", Role.ADMIN_SUPPORT)
        val supportToken = client.getToken("33640000016", "password-1")
        createUserIn(graph, "33640000013", Role.ADMIN_FINANCE)
        val financeToken = client.getToken("33640000013", "password-1")

        // Finance lacks REPORTS_READ/WRITE (support-center semantics) -> 403.
        assertEquals(HttpStatusCode.Forbidden, client.authed("/v1/admin/reports", financeToken).status)
        assertEquals("forbidden", client.postJson("/v1/admin/reports/$reportId/resolve", """{"resolution":"n/a"}""", financeToken).errCode())
        // A RIDER token is 403 by construction (driver blindness).
        assertEquals(HttpStatusCode.Forbidden, client.authed("/v1/admin/reports", riderToken).status)

        // Support reads the queue, resolves once (200 RESOLVED), second resolve 409.
        val queueBody = client.authed("/v1/admin/reports", supportToken).bodyAsText()
        assertTrue(queueBody.contains(reportId), "the queue lists the report: $queueBody")
        // resolution bounds are value-level (400) on an OPEN report - before any resolve.
        assertEquals("resolution_required", client.postJson("/v1/admin/reports/$reportId/resolve", """{"resolution":"  "}""", supportToken).errCode())
        assertEquals("resolution_too_long", client.postJson("/v1/admin/reports/$reportId/resolve", """{"resolution":"${"x".repeat(501)}"}""", supportToken).errCode())
        val resolved = client.postJson("/v1/admin/reports/$reportId/resolve", """{"resolution":"returned via dispatch"}""", supportToken)
        assertEquals(HttpStatusCode.OK, resolved.status, resolved.bodyAsText())
        assertEquals("RESOLVED", resolved.json()["status"]!!.jsonPrimitive.content)
        assertEquals("returned via dispatch", resolved.json()["resolution"]!!.jsonPrimitive.content)
        assertEquals(support.id, resolved.json()["resolvedBy"]!!.jsonPrimitive.content, "resolved_by records the admin")
        assertEquals(HttpStatusCode.Conflict, client.postJson("/v1/admin/reports/$reportId/resolve", """{"resolution":"again"}""", supportToken).status)
        assertEquals("already_resolved", client.postJson("/v1/admin/reports/$reportId/resolve", """{"resolution":"again"}""", supportToken).errCode())
        // Unknown report -> 404 (the service answers 404 report_not_found; the wire body is the
        // StatusPages generic not_found - the app-wide 404 hook convention, see Application.module).
        assertEquals(HttpStatusCode.NotFound, client.authed("/v1/admin/reports/${Ids.newId()}", supportToken).status)
    }

    @Test
    fun `GET user rating aggregates - avg 2-decimal, count, null when empty`() = withApp { client, graph ->
        val rider = createUserIn(graph, "33640000014", Role.RIDER)
        val riderToken = client.getToken("33640000014", "password-1")
        val driver = createUserIn(graph, "33640000015", Role.DRIVER)
        val driverToken = client.getToken("33640000015", "password-1")

        // Empty aggregate: avg null, count 0 (documented).
        val empty = client.authed("/v1/users/${driver.id}/rating", riderToken).json()
        assertTrue(empty.toString().contains("\"avg\":null"), "empty aggregate documents avg null: ${empty}")
        assertEquals(0, empty["count"]!!.jsonPrimitive.content.toInt())

        // Two rides, 5 + 4 stars -> avg 4.5, count 2.
        val ride1 = completedRide(client, riderToken, driverToken)
        assertEquals(HttpStatusCode.Created, client.postJson("/v1/rides/$ride1/rating", """{"stars":5}""", riderToken).status)
        val ride2 = completedRide(client, riderToken, driverToken)
        client.postJson("/v1/rides/$ride2/rating", """{"stars":4}""", riderToken)
        val summary = client.authed("/v1/users/${driver.id}/rating", riderToken).json()
        assertEquals("4.5", summary["avg"]!!.jsonPrimitive.content)
        assertEquals(2, summary["count"]!!.jsonPrimitive.content.toInt())
        assertTrue(rider.role == Role.RIDER)
    }

    // ---------- helpers (file-local mirrors of the RideRoutesTest ones) ----------

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpResponse.errCode(): String = json()["code"]!!.jsonPrimitive.content

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }

    private suspend fun HttpClient.authed(path: String, token: String): HttpResponse =
        get(path) { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun HttpClient.getToken(identifier: String, password: String): String {
        val res = postJson("/v1/auth/login/password", """{"identifier":"$identifier","password":"$password"}""")
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        return res.json()["tokens"]!!.jsonObject["accessToken"]!!.jsonPrimitive.content
    }
}
