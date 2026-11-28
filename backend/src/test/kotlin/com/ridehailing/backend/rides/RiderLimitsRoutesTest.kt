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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P8-4 rider-limits config ROUTE flows (scheduling-config test pattern): RBAC,
 * D75 full-replace validation (valid patch echoes + bumps the version; every
 * rejection - out-of-bounds, missing key, fractional integer, unknown key -
 * answers 400 and burns ZERO versions), the D49 integral-float leniency and the
 * signed bundle carrying the riderLimits section. Store parity for the
 * enforcement count lives in RideStoreContractTest; service-level edges in
 * RideServiceTest.
 */
class RiderLimitsRoutesTest {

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

    @Test
    fun `rider-limits config endpoints - RBAC, full-replace validation, store untouched on 400 (P8-4)`() = withApp { client, graph ->
        createIn(graph, "33610000201", Role.ADMIN_OPS, "admin-password-1")
        val token = client.getToken("33610000201", "admin-password-1")

        // Anonymous 401; ops can read the bootstrap default (3 concurrent trips).
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/admin/config/rider-limits").status)
        val read = client.authed("/v1/admin/config/rider-limits", token)
        assertEquals(HttpStatusCode.OK, read.status)
        assertEquals("3", read.json()["maxConcurrentTrips"]!!.jsonPrimitive.content, "bootstrap default")

        // Publish the bootstrap bundle (lazy v1) so the version arithmetic is
        // deterministic: the accepted PATCH bumps to v2, every rejection burns 0.
        assertEquals(1L, client.get("/v1/config").json()["version"]!!.jsonPrimitive.content.toLong())

        // D49 integral-float leniency: 2.0 decodes as 2 and is accepted.
        val ok = client.patchJson("/v1/admin/config/rider-limits", """{"maxConcurrentTrips":2.0}""", token)
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        assertEquals(2L, ok.json()["config"]!!.jsonObject["maxConcurrentTrips"]!!.jsonPrimitive.content.toLong())
        assertEquals(2L, ok.json()["version"]!!.jsonPrimitive.content.toLong())

        // Out-of-bounds -> 400 invalid_rider_limits (documented = enforced).
        val bad = client.patchJson("/v1/admin/config/rider-limits", """{"maxConcurrentTrips":11}""", token)
        assertEquals(HttpStatusCode.BadRequest, bad.status, bad.bodyAsText())
        assertEquals("invalid_rider_limits", bad.json()["code"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.BadRequest, client.patchJson("/v1/admin/config/rider-limits", """{"maxConcurrentTrips":0}""", token).status)

        // Schema-invalid SHAPES -> 400 invalid_body (presence-strict decode):
        // missing key, fractional integer, unknown key.
        assertEquals(HttpStatusCode.BadRequest, client.patchJson("/v1/admin/config/rider-limits", """{}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.patchJson("/v1/admin/config/rider-limits", """{"maxConcurrentTrips":2.5}""", token).status)
        assertEquals(HttpStatusCode.BadRequest, client.patchJson("/v1/admin/config/rider-limits", """{"maxConcurrentTrips":2,"extra":1}""", token).status)

        // The store is untouched by every rejection: GET still serves the last
        // ACCEPTED config and no further version was burned (still v2).
        val after = client.authed("/v1/admin/config/rider-limits", token)
        assertEquals("2", after.json()["maxConcurrentTrips"]!!.jsonPrimitive.content)
        assertEquals(2L, client.get("/v1/config").json()["version"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun `signed config bundle carries the riderLimits section (P8-4)`() = withApp { client, _ ->
        val bundle = client.get("/v1/config").json()
        val canonical = bundle["config"]!!.jsonPrimitive.content
        val parsed = Json.parseToJsonElement(canonical).jsonObject
        assertTrue(parsed.containsKey("riderLimits"), "canonical bundle must carry the riderLimits section: $canonical")
        val section = parsed["riderLimits"]!!.jsonObject
        assertEquals(3, section["maxConcurrentTrips"]!!.jsonPrimitive.content.toInt(), "bootstrap default in the bundle")
    }

    // ---------- helpers (file-local mirrors) ----------

    private suspend fun HttpResponse.json(): kotlinx.serialization.json.JsonObject =
        Json.parseToJsonElement(bodyAsText()).jsonObject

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
