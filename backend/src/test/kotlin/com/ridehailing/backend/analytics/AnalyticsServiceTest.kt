package com.ridehailing.backend.analytics

import com.ridehailing.backend.AuthGraph
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.module
import com.ridehailing.backend.rides.RideStatus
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
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * P9-3 analytics: the PURE grouping layer (daily/weekly/status/revenue/
 * per-driver/active counts, deterministic on facts), the service window
 * validation, and the route flows (RBAC 401/403/404 + 400 invalid_window).
 * The PG port reads the same-shaped V20 views on CI (MigrationTest applies
 * them; the api-contract job walks the wire).
 */
class AnalyticsServiceTest {

    // ------------------------- pure grouping -------------------------

    private fun fact(
        epochSec: Long,
        status: String = "COMPLETED",
        riderId: String = "r-1",
        driverId: String? = null,
    ) = RideFact(epochSec, status, riderId, driverId)

    private val baseSec = 1_796_090_400L // 2026-12-01T02:00:00Z (a Tuesday, mid-UTC-day)

    @Test
    fun `day keys bucket by UTC date and weekly by ISO week`() {
        assertEquals("2026-12-01", dayKeyOf(baseSec))
        // Same ISO week: Mon 2026-11-30 .. Sun 2026-12-06.
        val monday = baseSec - 1 * 86_400L // 2026-11-30 (a Monday)
        assertEquals("2026-11-30", dayKeyOf(monday))
        assertEquals(weekKeyOf(baseSec), weekKeyOf(monday))
    }

    @Test
    fun `daily rows count completed and the cancelled family`() {
        val rows = groupRidesDaily(
            listOf(
                fact(baseSec, "COMPLETED"),
                fact(baseSec + 60, "COMPLETED"),
                fact(baseSec + 120, "CANCELLED_BY_RIDER"),
                fact(baseSec + 180, "CANCELLED_TIMEOUT"),
                fact(baseSec + 240, "EXPIRED"),
                fact(baseSec + 300, "REQUESTED"),
            ),
        )
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("2026-12-01", row.day)
        assertEquals(6, row.rides)
        assertEquals(2, row.completed)
        assertEquals(3, row.cancelled)
    }

    @Test
    fun `weekly rows collapse the same ISO week`() {
        val rows = groupRidesWeekly(
            listOf(fact(baseSec), fact(baseSec + 86_400L), fact(baseSec + 7 * 86_400L)),
        )
        // Two weeks: the first two share one bucket, the third lands a week later.
        assertEquals(2, rows.size)
        assertEquals(2, rows[0].rides)
        assertEquals(1, rows[1].rides)
    }

    @Test
    fun `status rates sum to 1 and empty windows are empty`() {
        val rates = groupStatusRates(
            listOf(fact(baseSec, "COMPLETED"), fact(baseSec + 1, "COMPLETED"), fact(baseSec + 2, "CANCELLED_BY_RIDER")),
        )
        assertEquals(0.667, rates.first { it.status == "COMPLETED" }.rate)
        assertEquals(0.333, rates.first { it.status == "CANCELLED_BY_RIDER" }.rate)
        assertEquals(1.0, rates.sumOf { it.rate }, 0.001)
        assertTrue(groupStatusRates(emptyList()).isEmpty())
    }

    @Test
    fun `revenue groups by ref type with summed credits and leg counts`() {
        val rows = groupRevenue(
            listOf(
                RevenueFact(baseSec, "ride.completed", 1500),
                RevenueFact(baseSec + 60, "ride.completed", 2500),
                RevenueFact(baseSec + 120, "ride.cancelled", 500, transactions = 1),
                RevenueFact(baseSec + 180, "ride.tip", 300),
            ),
        )
        assertEquals(
            listOf(
                Triple("ride.completed", 4000L, 2),
                Triple("ride.cancelled", 500L, 1),
                Triple("ride.tip", 300L, 1),
            ),
            rows.map { Triple(it.refType, it.creditedMinor, it.transactions) },
        )
    }

    @Test
    fun `per-driver rows and active counts never emit rider ids`() {
        val facts = listOf(
            fact(baseSec, riderId = "r-1", driverId = "d-1"),
            fact(baseSec + 1, riderId = "r-2", driverId = "d-1"),
            fact(baseSec + 2, riderId = "r-2", driverId = "d-2"),
            fact(baseSec + 3, riderId = "r-3", driverId = null), // REQUESTED: no driver yet
        )
        val perDriver = groupRidesPerDriver(facts)
        assertEquals(2, perDriver.size)
        assertEquals("d-1", perDriver[0].driverId)
        assertEquals(2, perDriver[0].rides)
        val (riders, drivers) = activeCounts(facts)
        assertEquals(3, riders)
        assertEquals(2, drivers)
    }

    // ------------------------- service window -------------------------

    @Test
    fun `service clamps the window and cuts facts by the rolling cutoff`() {
        val rides = com.ridehailing.backend.rides.InMemoryRideStore()
        val ledger = com.ridehailing.backend.ledger.InMemoryLedgerStore()
        val store = InMemoryAnalyticsStore(rides, ledger)
        val service = AnalyticsService(store)
        val now = 1_800_000_000L
        seedRide(rides, riderId = "r-in", epochSec = now - 3_600)
        seedRide(rides, riderId = "r-out", epochSec = now - 3 * 86_400L - 60)
        val summary = service.summary(days = 1, nowEpochSec = now)
        assertEquals(1, summary.days)
        assertEquals(1, summary.ridesDaily.size)
        assertEquals(1, summary.activeRiders)
        assertEquals(now, summary.generatedAtEpochSec)
    }

    private fun seedRide(rides: com.ridehailing.backend.rides.InMemoryRideStore, riderId: String, epochSec: Long) {
        rides.insert(
            com.ridehailing.backend.rides.Ride(
                id = Ids.newId(), riderId = riderId, driverId = null, city = "monaco", rideType = "standard",
                status = RideStatus.COMPLETED, paymentMethod = "CASH", note = null,
                pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
                pickupName = null, dropoffName = null,
                quoteJson = "{}", quoteSignature = "sig", quoteAmountMinor = 1000, quoteCurrency = "EUR",
                quoteMode = "upfront_locked", quoteMeteredCapMinor = 1500, quoteIssuedAtEpochSec = epochSec,
                quoteValidUntilEpochSec = epochSec + 90, cancelFeeMinor = 0,
                createdAtEpochSec = epochSec, updatedAtEpochSec = epochSec,
            ),
        )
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

    private suspend fun HttpClient.getToken(identifier: String, password: String): String {
        val res = postJson("/v1/auth/login/password", """{"identifier":"$identifier","password":"$password"}""")
        assertEquals(HttpStatusCode.OK, res.status)
        return Json.parseToJsonElement(res.bodyAsText()).jsonObject["tokens"]!!
            .jsonObject["accessToken"]!!.jsonPrimitive.content
    }

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    @Test
    fun `summary route - RBAC and window validation`() = withApp { client, graph ->
        createUserIn(graph, "33750000321", Role.ADMIN_OPS)
        val opsToken = client.getToken("33750000321", "password-1")
        createUserIn(graph, "33750000322", Role.ADMIN_FINANCE)
        val financeToken = client.getToken("33750000322", "password-1")
        createUserIn(graph, "33750000323", Role.ADMIN_READONLY)
        val readonlyToken = client.getToken("33750000323", "password-1")
        createUserIn(graph, "33750000324", Role.ADMIN_SUPPORT)
        val supportToken = client.getToken("33750000324", "password-1")
        createUserIn(graph, "33750000325", Role.ADMIN_VERIFIER)
        val verifierToken = client.getToken("33750000325", "password-1")
        createUserIn(graph, "33750000326", Role.RIDER)
        val riderToken = client.getToken("33750000326", "password-1")

        // Unauthorized never leaks the aggregates.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/admin/analytics/summary").status)

        // ANALYTICS_READ: super+ops+finance+readonly see it...
        for (token in listOf(opsToken, financeToken, readonlyToken)) {
            val res = client.get("/v1/admin/analytics/summary") { header(HttpHeaders.Authorization, "Bearer $token") }
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = res.json()
            assertEquals(7, body["days"]!!.jsonPrimitive.content.toInt())
            assertTrue(body["ridesDaily"] != null && body["statusRates"] != null)
            assertTrue(body["revenueByRefType"] != null && body["ridesPerDriver"] != null)
        }
        // ...support/verifier/riders never (B-04: 403 and 401 never merge).
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/analytics/summary") { header(HttpHeaders.Authorization, "Bearer $supportToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/analytics/summary") { header(HttpHeaders.Authorization, "Bearer $verifierToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/analytics/summary") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)

        // Window: 0/91/non-integer = 400 invalid_window; 1..90 = 200.
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/admin/analytics/summary?days=0") { header(HttpHeaders.Authorization, "Bearer $opsToken") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/admin/analytics/summary?days=91") { header(HttpHeaders.Authorization, "Bearer $opsToken") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/admin/analytics/summary?days=false") { header(HttpHeaders.Authorization, "Bearer $opsToken") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/admin/analytics/summary?days=90") { header(HttpHeaders.Authorization, "Bearer $opsToken") }.status)
    }
}
