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
 * P8-5c trip-share ROUTE flows: participant mint (idempotent), the PUBLIC
 * PII-free snapshot, and the leak guards (non-participant 403, unknown 404,
 * and the snapshot carrying NO ids/coords/money). The minted link is a bearer
 * secret - the snapshot must stay useless for stalking or price profiling.
 */
class ShareRoutesTest {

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

    @Test
    fun `participant mints idempotently, the public snapshot is PII-free, guards hold`() = withApp { client, graph ->
        val rider = createUserIn(graph, "33640000301", Role.RIDER)
        val riderToken = client.getToken("33640000301", "password-1")
        createUserIn(graph, "33640000302", Role.DRIVER)
        val driverToken = client.getToken("33640000302", "password-1")
        createUserIn(graph, "33640000303", Role.RIDER)
        val outsiderToken = client.getToken("33640000303", "password-1")
        val rideId = client.postJson("/v1/rides", bookingBody, riderToken).json()["id"]!!.jsonPrimitive.content

        // Non-participant cannot mint.
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/v1/rides/$rideId/share", "{}", outsiderToken).status)
        assertEquals(HttpStatusCode.NotFound, client.postJson("/v1/rides/no-such/share", "{}", riderToken).status)

        // Rider mints; a repeat call (same participant) gets the SAME token back
        // (idempotent mint: one link per ride). The driver is NOT yet a participant
        // (no accept) and would be 403 - only the rider and the ASSIGNED driver mint.
        val first = client.postJson("/v1/rides/$rideId/share", "{}", riderToken)
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        val token = first.json()["shareToken"]!!.jsonPrimitive.content
        assertEquals(32, token.length, "the token is 128-bit opaque hex, not the ride id")
        val again = client.postJson("/v1/rides/$rideId/share", "{}", riderToken)
        assertEquals(HttpStatusCode.Created, again.status)
        assertEquals(token, again.json()["shareToken"]!!.jsonPrimitive.content, "idempotent mint: one link per ride")

        // PUBLIC snapshot: no auth header at all.
        val shared = client.get("/v1/share/$token")
        assertEquals(HttpStatusCode.OK, shared.status)
        val body = shared.bodyAsText()
        assertTrue(body.contains("\"status\":\"REQUESTED\""), "status is shared")
        assertTrue(body.contains("\"city\":\"monaco\""), "city is shared")
        // PII/money absence - the token holder gets nothing else.
        assertTrue(!body.contains(rider.id), "no rider id in the snapshot")
        assertTrue(!body.contains(rideId), "no ride id in the snapshot")
        assertTrue(!body.contains("43.7384"), "no coordinates in the snapshot")
        assertTrue(!body.contains("quote"), "no money fields in the snapshot")

        // Unknown token: 404 (the GLOBAL wire rule: StatusPages rewrites every 404
        // body code to not_found - round-30 precedent, pinned honestly here too).
        val missing = client.get("/v1/share/${"0".repeat(32)}")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals("not_found", missing.json()["code"]!!.jsonPrimitive.content)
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
        return Json.parseToJsonElement(res.bodyAsText())
            .jsonObject["tokens"]!!.jsonObject["accessToken"]!!.jsonPrimitive.content
    }
}
