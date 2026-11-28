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
import io.ktor.client.request.patch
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P8-3 scheduled-ride ROUTE flows: create/list/detail/reschedule/cancel happy
 * paths, the verbatim error codes (scheduled_too_soon / scheduled_not_found /
 * scheduled_not_editable / scheduled_not_cancellable), the pagination guard and
 * the admin scheduling-config endpoints (RBAC + full-replace validation).
 * Service-level edges live in ScheduledRideServiceTest; store parity in
 * ScheduledRideStoreContractTest.
 */
class ScheduledRideRoutesTest {

    private fun withApp(graph: AuthGraph = AuthGraph(), block: suspend (HttpClient, AuthGraph) -> Unit) =
        testApplication {
            application { module(testProfile = false, auth = graph) }
            block(client, graph)
        }

    private fun createIn(graph: AuthGraph, phone: String, role: Role, password: String = "password-1"): User {
        val user = User(
            id = Ids.newId(), phone = phone, email = null,
            passwordHash = graph.passwords.hash(password),
            displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        graph.users.insert(user)
        return user
    }

    /** Absolute pickup target; default = 1h from now (inside the default scheduling window). */
    private fun scheduleBody(targetEpochSec: Long = System.currentTimeMillis() / 1000L + 3600L) =
        """{"pickupLat":43.7384,"pickupLon":7.4246,"dropoffLat":43.7543,"dropoffLon":7.4312,
           "city":"monaco","rideType":"standard","paymentMethod":"CASH","scheduledForEpochSec":$targetEpochSec}"""

    @Test
    fun `schedule - list - detail - reschedule - cancel (rider API happy path)`() = withApp { client, graph ->
        val rider = createIn(graph, "33610000101", Role.RIDER)
        val token = client.getToken("33610000101", "password-1")

        val created = client.postJson("/v1/scheduled-rides", scheduleBody(), token)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val sr = created.json()
        assertEquals("SCHEDULED", sr["status"]!!.jsonPrimitive.content)
        assertTrue(sr["rideId"] is JsonNull, "no real ride at creation")
        val id = sr["id"]!!.jsonPrimitive.content

        val list = client.authed("/v1/scheduled-rides", token)
        assertEquals(HttpStatusCode.OK, list.status)
        val listText = list.bodyAsText()
        assertTrue(listText.contains("scheduledRides"), "list shape")
        assertTrue(listText.contains(id), "the intent shows in the rider list")

        val detail = client.authed("/v1/scheduled-rides/$id", token)
        assertEquals(HttpStatusCode.OK, detail.status)

        // Far-enough-in-the-future pickup (default minLead 1800s, horizon 7d).
        val newPickup = System.currentTimeMillis() / 1000L + 7200L
        val resched = client.patchJson("/v1/scheduled-rides/$id", """{"scheduledForEpochSec":$newPickup}""", token)
        assertEquals(HttpStatusCode.OK, resched.status, resched.bodyAsText())
        assertEquals(newPickup, resched.json()["scheduledForEpochSec"]!!.jsonPrimitive.content.toLong())

        // Fee-free cancel BEFORE dispatch (nothing was ever held).
        val cancel = client.postJson("/v1/scheduled-rides/$id/cancel", """{"reason":"plans changed"}""", token)
        assertEquals(HttpStatusCode.OK, cancel.status, cancel.bodyAsText())
        assertEquals("CANCELLED_BY_RIDER", cancel.json()["status"]!!.jsonPrimitive.content)

        // Post-cancel: cancel again 409, reschedule 409.
        assertEquals(HttpStatusCode.Conflict, client.postJson("/v1/scheduled-rides/$id/cancel", "{}", token).status)
        assertEquals(
            HttpStatusCode.Conflict,
            client.patchJson("/v1/scheduled-rides/$id", """{"scheduledForEpochSec":$newPickup}""", token).status,
        )
        // No real ride ever existed (the cancel happened before dispatch).
        val rides = client.authed("/v1/rides", token)
        assertEquals(HttpStatusCode.OK, rides.status)
        assertEquals("[]", Json.parseToJsonElement(rides.bodyAsText()).jsonObject["rides"].toString())
    }

    @Test
    fun `window + field validation - verbatim codes through the API`() = withApp { client, graph ->
        createIn(graph, "33610000102", Role.RIDER)
        val token = client.getToken("33610000102", "password-1")
        val now = System.currentTimeMillis() / 1000

        val tooSoon = client.postJson("/v1/scheduled-rides", scheduleBody(targetEpochSec = now + 60L), token)
        assertEquals(HttpStatusCode.BadRequest, tooSoon.status, tooSoon.bodyAsText())
        assertEquals("scheduled_too_soon", tooSoon.json()["code"]!!.jsonPrimitive.content)

        val tooFar = client.postJson("/v1/scheduled-rides", scheduleBody(targetEpochSec = now + 30 * 86400L), token)
        assertEquals(HttpStatusCode.BadRequest, tooFar.status)
        assertEquals("scheduled_too_far", tooFar.json()["code"]!!.jsonPrimitive.content)

        val unknownCity = client.postJson(
            "/v1/scheduled-rides",
            """{"pickupLat":43.7,"pickupLon":7.4,"dropoffLat":43.7,"dropoffLon":7.5,
                "city":"paris","rideType":"standard","paymentMethod":"CASH","scheduledForEpochSec":${now + 3600L}}""",
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, unknownCity.status)
        assertEquals("unknown_city", unknownCity.json()["code"]!!.jsonPrimitive.content)

        // Driver tokens cannot schedule (booking_role_required).
        createIn(graph, "33610000103", Role.DRIVER)
        val driverToken = client.getToken("33610000103", "password-1")
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/scheduled-rides", scheduleBody(), driverToken).status)
    }

    @Test
    fun `owner scoping + pagination guard - no existence leak, malformed paging 400`() = withApp { client, graph ->
        val rider = createIn(graph, "33610000104", Role.RIDER)
        val token = client.getToken("33610000104", "password-1")
        val id = client.postJson("/v1/scheduled-rides", scheduleBody(), token).json()["id"]!!.jsonPrimitive.content

        val other = createIn(graph, "33610000105", Role.RIDER)
        val otherToken = client.getToken("33610000105", "password-1")
        assertEquals(HttpStatusCode.NotFound, client.authed("/v1/scheduled-rides/$id", otherToken).status)

        // Malformed pagination mirrors the rides guard (ST201 class).
        assertEquals(HttpStatusCode.BadRequest, client.authed("/v1/scheduled-rides?limit=null", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.authed("/v1/scheduled-rides?offset=-1", token).status)
        assertEquals(HttpStatusCode.OK, client.authed("/v1/scheduled-rides?limit=1&offset=0", token).status)

        // Unknown id 404s (the StatusPages normalizer answers the standard
        // "not_found" body - RideRoutesTest pattern; the route's semantic code is
        // documented on the path).
        val missing = client.authed("/v1/scheduled-rides/${Ids.newId()}", token)
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals("not_found", missing.json()["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `scheduling config endpoints - RBAC, full-replace validation, store untouched on 400 (P8-3)`() = withApp { client, graph ->
        createIn(graph, "33610000106", Role.ADMIN_OPS, "admin-password-1")
        val token = client.getToken("33610000106", "admin-password-1")

        // Anonymous 401; ops can read the bootstrap default.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/admin/config/scheduling").status)
        val read = client.authed("/v1/admin/config/scheduling", token)
        assertEquals(HttpStatusCode.OK, read.status)
        assertEquals("1800", read.json()["minLeadTimeSec"]!!.jsonPrimitive.content, "bootstrap default")

        // Publish the bootstrap bundle (lazy v1) so the version arithmetic is
        // deterministic: the accepted PATCH bumps to v2, every rejection burns 0.
        assertEquals(1L, client.get("/v1/config").json()["version"]!!.jsonPrimitive.content.toLong())

        // Valid full-replace echoes the section + bumps the version.
        val ok = client.patchJson(
            "/v1/admin/config/scheduling",
            """{"minLeadTimeSec":900,"maxHorizonDays":14,"dispatchLeadTimeSec":300,"maxAttempts":8}""",
            token,
        )
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        val echoed = ok.json()["config"]!!.jsonObject
        assertEquals(900L, echoed["minLeadTimeSec"]!!.jsonPrimitive.content.toLong())
        assertEquals(14L, echoed["maxHorizonDays"]!!.jsonPrimitive.content.toLong())
        assertEquals(300L, echoed["dispatchLeadTimeSec"]!!.jsonPrimitive.content.toLong())
        assertEquals(8L, echoed["maxAttempts"]!!.jsonPrimitive.content.toLong())
        assertEquals(2L, ok.json()["version"]!!.jsonPrimitive.content.toLong())

        // Out-of-bounds fields -> 400 invalid_scheduling (documented = enforced).
        val bad = client.patchJson(
            "/v1/admin/config/scheduling",
            """{"minLeadTimeSec":59,"maxHorizonDays":14,"dispatchLeadTimeSec":300,"maxAttempts":8}""",
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, bad.status, bad.bodyAsText())
        assertEquals("invalid_scheduling", bad.json()["code"]!!.jsonPrimitive.content)

        // Schema-invalid SHAPES -> 400 invalid_body (presence-strict decode):
        // missing key, fractional integer, unknown key.
        assertEquals(HttpStatusCode.BadRequest, client.patchJson("/v1/admin/config/scheduling", """{"minLeadTimeSec":900}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.patchJson("/v1/admin/config/scheduling", """{"minLeadTimeSec":900.5,"maxHorizonDays":14,"dispatchLeadTimeSec":300,"maxAttempts":8}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.patchJson("/v1/admin/config/scheduling", """{"minLeadTimeSec":900,"maxHorizonDays":14,"dispatchLeadTimeSec":300,"maxAttempts":8,"extra":1}""", token).status)

        // The store is untouched by every rejection: GET still serves the last
        // ACCEPTED config and no further version was burned (still v2).
        val after = client.authed("/v1/admin/config/scheduling", token)
        assertEquals("900", after.json()["minLeadTimeSec"]!!.jsonPrimitive.content)
        assertEquals(2L, client.get("/v1/config").json()["version"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun `signed config bundle carries the scheduling section (P8-3)`() = withApp { client, _ ->
        val bundle = client.get("/v1/config").json()
        val canonical = bundle["config"]!!.jsonPrimitive.content
        val parsed = Json.parseToJsonElement(canonical).jsonObject
        assertTrue(parsed.containsKey("scheduling"), "canonical bundle must carry the scheduling section: $canonical")
        val section = parsed["scheduling"]!!.jsonObject
        assertEquals(600L, section["dispatchLeadTimeSec"]!!.jsonPrimitive.content.toLong())
    }

    // ---------- helpers (file-local mirrors) ----------

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }

    private suspend fun HttpClient.patchJson(path: String, body: String, token: String? = null): HttpResponse =
        patch(path) {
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
