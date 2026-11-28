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
 * P8-5a chat ROUTE flows: the API-level happy path (rider<->driver exchange +
 * incremental pull), the verbatim error codes, the participant-only transcript
 * guard and the admin trip-detail transcript (P6-1 detail + P8-5a).
 */
class ChatRoutesTest {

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

    private val bookingBody = """
        {"pickupLat":43.7384,"pickupLon":7.4246,"dropoffLat":43.7543,"dropoffLon":7.4312,
         "city":"monaco","rideType":"standard","paymentMethod":"CASH"}
    """.trimIndent()

    /** Book (rider) -> duty on + accept (driver): an ACTIVE ride for chat. */
    private suspend fun acceptedRide(client: HttpClient, riderToken: String, driverToken: String): String {
        val id = client.postJson("/v1/rides", bookingBody, riderToken).json()["id"]!!.jsonPrimitive.content
        client.postJson("/v1/driver/duty", """{"online":true,"lat":43.7384,"lon":7.4246}""", driverToken)
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$id/accept", "{}", driverToken).status)
        return id
    }

    @Test
    fun `rider and driver exchange, transcript pulls incrementally, admin detail carries the transcript`() = withApp { client, graph ->
        val rider = createUserIn(graph, "33640000101", Role.RIDER)
        val riderToken = client.getToken("33640000101", "password-1")
        val driver = createUserIn(graph, "33640000102", Role.DRIVER)
        val driverToken = client.getToken("33640000102", "password-1")
        val rideId = acceptedRide(client, riderToken, driverToken)

        val m1 = client.postJson("/v1/rides/$rideId/chat", """{"body":"Where are you?"}""", riderToken)
        assertEquals(HttpStatusCode.Created, m1.status, m1.bodyAsText())
        assertEquals(1L, m1.json()["seq"]!!.jsonPrimitive.content.toLong())

        val m2 = client.postJson("/v1/rides/$rideId/chat", """{"body":"2 minutes away"}""", driverToken)
        assertEquals(HttpStatusCode.Created, m2.status)
        assertEquals(2L, m2.json()["seq"]!!.jsonPrimitive.content.toLong())
        assertEquals("DRIVER", m2.json()["senderRole"]!!.jsonPrimitive.content)

        // Full pull + incremental pull.
        val full = client.authed("/v1/rides/$rideId/chat", riderToken).json()
        assertEquals(2, Regex("\"seq\"").findAll(full["messages"].toString()).count())
        val after = client.authed("/v1/rides/$rideId/chat?after=1", driverToken).json()
        assertTrue(after.toString().contains("2 minutes away"))
        assertTrue(!after.toString().contains("Where are you?"))

        // Admin trip detail carries the transcript (TRIPS_READ).
        val admin = createUserIn(graph, "33640000103", Role.ADMIN_SUPER)
        val adminToken = client.getToken("33640000103", "password-1")
        val detail = client.authed("/v1/admin/rides/$rideId", adminToken).json()
        assertTrue(detail["chat"].toString().contains("Where are you?"))
        assertTrue(detail["chat"].toString().contains("2 minutes away"))
        assertEquals(rider.id, detail["ride"]!!.jsonObject["riderId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the verbatim refusals - 404 unknown, 403 non-participant, 409 terminal, 400 empty or too long`() = withApp { client, graph ->
        createUserIn(graph, "33640000104", Role.RIDER)
        val riderToken = client.getToken("33640000104", "password-1")
        createUserIn(graph, "33640000105", Role.DRIVER)
        val driverToken = client.getToken("33640000105", "password-1")
        createUserIn(graph, "33640000106", Role.RIDER)
        val outsiderToken = client.getToken("33640000106", "password-1")
        val rideId = acceptedRide(client, riderToken, driverToken)

        assertEquals(HttpStatusCode.NotFound, client.postJson("/v1/rides/no-such/chat", """{"body":"hi"}""", riderToken).status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.postJson("/v1/rides/$rideId/chat", """{"body":"hi"}""", outsiderToken).status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.authed("/v1/rides/$rideId/chat", outsiderToken).status,
            "the transcript is participant-only too (no leak)",
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.postJson("/v1/rides/$rideId/chat", """{"body":"   "}""", riderToken).status,
        )
        val cp501 = "\uD83D\uDE00".repeat(501)
        assertEquals(
            HttpStatusCode.BadRequest,
            client.postJson("/v1/rides/$rideId/chat", """{"body":"$cp501"}""", riderToken).status,
        )

        // Complete the ride -> send 409 chat_not_allowed, read stays 200.
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$rideId/arrive", "{}", driverToken).status)
        // P8-5c: start presents the pickup PIN (the rider detail is its surface).
        val pin = client.authed("/v1/rides/$rideId", riderToken).json()["riderPickupPin"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$rideId/start", """{"pin":"$pin"}""", driverToken).status)
        assertEquals(HttpStatusCode.OK, client.postJson("/v1/rides/$rideId/complete", "{}", driverToken).status)
        val refused = client.postJson("/v1/rides/$rideId/chat", """{"body":"hi"}""", riderToken)
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("chat_not_allowed", refused.json()["code"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, client.authed("/v1/rides/$rideId/chat", riderToken).status)

        // Pagination bounds: limit 0 and limit 501 are 400 invalid_pagination.
        assertEquals(
            HttpStatusCode.BadRequest,
            client.authed("/v1/rides/$rideId/chat?limit=0", riderToken).status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.authed("/v1/rides/$rideId/chat?limit=501", riderToken).status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.authed("/v1/rides/$rideId/chat?after=-1", riderToken).status,
        )
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body)
        }

    private suspend fun HttpClient.authed(path: String, token: String): HttpResponse =
        get(path) { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun HttpClient.getToken(identifier: String, password: String): String {
        val res = postJson("/v1/auth/login/password", """{"identifier":"$identifier","password":"$password"}""")
        assertEquals(HttpStatusCode.OK, res.status)
        return Json.parseToJsonElement(res.bodyAsText())
            .jsonObject["tokens"]!!.jsonObject["accessToken"]!!.jsonPrimitive.content
    }
}
