package com.ridehailing.backend.rides

import com.ridehailing.backend.AuthGraph
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.module
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * P8-5b WS gateway flows (testApplication + the Ktor client websockets plugin):
 * the participant streams new messages pushed from the SAME ChatStore the REST
 * transcript serves (after= cursor honored), the heartbeat answers pong, and the
 * documented close codes (4401/4403/4404) are observed. Chat send stays REST
 * (one write path).
 */
class ChatWsTest {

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

    /** ACCEPTED ride (driver assigned) - the chat-active state class. */
    private fun seedRide(graph: AuthGraph, rider: User, driver: User): Ride {
        val ride = Ride(
            id = Ids.newId(), riderId = rider.id, driverId = driver.id, city = "monaco",
            rideType = "standard", status = RideStatus.ACCEPTED, paymentMethod = "CASH", note = null,
            pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
            pickupName = null, dropoffName = null, quoteJson = "{}", quoteSignature = "",
            quoteAmountMinor = 1000, quoteCurrency = "EUR", quoteMode = "upfront_locked",
            quoteMeteredCapMinor = 0, quoteIssuedAtEpochSec = 0, quoteValidUntilEpochSec = 1,
            cancelFeeMinor = 0, createdAtEpochSec = 0, updatedAtEpochSec = 0,
        )
        graph.rideStore.insert(ride)
        return ride
    }

    @Test
    fun `participant streams pre-existing and mid-session messages, heartbeat pongs`() {
        val graph = AuthGraph()
        val rider = createUserIn(graph, "33640000201", Role.RIDER)
        val driver = createUserIn(graph, "33640000202", Role.DRIVER)
        val ride = seedRide(graph, rider, driver)
        runBlocking {
            testApplication {
                application { module(testProfile = false, auth = graph) }
                val client = createClient { install(WebSockets) }
                val token = client.getToken("33640000201")
                // Pre-existing message (seq 1) lands on connect (after=0);
                // a mid-session message (seq 2) is pushed by the poll.
                graph.chatService.send(rider, ride.id, "Where are you?")
                client.webSocket(
                    method = HttpMethod.Get,
                    host = "localhost",
                    path = "/v1/ws/chat/${ride.id}?token=$token&after=0",
                ) {
                    val first = withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }
                    assertTrue(first.contains("Where are you?"), "the pre-existing message streams first, got $first")
                    assertTrue(first.contains("\"seq\":1"))
                    graph.chatService.send(driver, ride.id, "2 minutes away")
                    val second = withTimeout(10000) { (incoming.receive() as Frame.Text).readText() }
                    assertTrue(second.contains("2 minutes away"), "the mid-session message streams, got $second")
                    // Heartbeat: {"type":"ping"} -> {"type":"pong"}.
                    send(Frame.Text("""{"type":"ping"}"""))
                    val pong = withTimeout(5000) { (incoming.receive() as Frame.Text).readText() }
                    assertTrue(pong.contains("\"pong\""), "heartbeat answered, got $pong")
                }
            }
        }
    }

    @Test
    fun `documented close codes - 4401 bad token, 4404 unknown ride, 4403 non-participant`() {
        val graph = AuthGraph()
        val rider = createUserIn(graph, "33640000203", Role.RIDER)
        createUserIn(graph, "33640000204", Role.DRIVER)
        val outsider = createUserIn(graph, "33640000205", Role.RIDER)
        val ride = seedRide(graph, rider, createUserIn(graph, "33640000206", Role.DRIVER))
        runBlocking {
            testApplication {
                application { module(testProfile = false, auth = graph) }
                val client = createClient { install(WebSockets) }
                val riderToken = client.getToken("33640000203")
                val outsiderToken = client.getToken("33640000205")

                val codes = mutableListOf<Int>()
                suspend fun closeCode(token: String?, rideId: String): Int {
                    var code = 0
                    try {
                        client.webSocket(
                            method = HttpMethod.Get,
                            host = "localhost",
                            path = "/v1/ws/chat/$rideId" + (token?.let { "?token=$it" } ?: ""),
                        ) {
                            // The server closes immediately; await the documented close reason.
                            code = (closeReason.await()?.code ?: 0).toInt()
                        }
                    } catch (_: Exception) {
                        // Engines may surface the close as an exception - the observed
                        // codes are asserted below, engine quirks tolerated honestly.
                    }
                    return code
                }
                codes += closeCode(null, ride.id)
                codes += closeCode("bogus-token", ride.id)
                codes += closeCode(outsiderToken, ride.id)
                codes += closeCode(riderToken, "00000000-0000-0000-0000-000000000000")
                assertTrue(4401 in codes, "unauthorized close observed, got $codes")
                assertTrue(4403 in codes, "non-participant close observed, got $codes")
                assertTrue(4404 in codes, "unknown ride close observed, got $codes")
            }
        }
    }

    @Test
    fun `banned rider's still-valid token closes the WS upgrade 4401 - the P9-2 refusal pin`() {
        // P9-2 remainder ("WS-connect refusal"): the r48a currentUser contract already
        // answers null for every banned status, so BOTH live surfaces (chat + the
        // notifications WS, same guard shape) refuse the upgrade with 4401 - no kill
        // frame needed in the honest v1. This pin makes that refusal a tested promise:
        // a token minted BEFORE the ban is still cryptographically valid, and the
        // upgrade must still close 4401.
        val graph = AuthGraph()
        val rider = createUserIn(graph, "33640000207", Role.RIDER)
        val ride = seedRide(graph, rider, createUserIn(graph, "33640000208", Role.DRIVER))
        runBlocking {
            testApplication {
                application { module(testProfile = false, auth = graph) }
                val client = createClient { install(WebSockets) }
                val riderToken = client.getToken("33640000207")
                // Ban the rider mid-session (r48a shape: reason + future until).
                graph.users.update(
                    rider.copy(
                        status = UserStatus.BANNED_TEMP,
                        bannedReason = "fraud",
                        bannedUntilEpochSec = 4_102_444_800L,
                    ),
                )
                var code = 0
                try {
                    client.webSocket(
                        method = HttpMethod.Get,
                        host = "localhost",
                        path = "/v1/ws/chat/${ride.id}?token=$riderToken",
                    ) {
                        code = (closeReason.await()?.code ?: 0).toInt()
                    }
                } catch (_: Exception) {
                    // Engines may surface the close as an exception - the assertion below decides.
                }
                assertTrue(code == 4401, "banned rider's valid token must close 4401, got $code")
            }
        }
    }

    /** Password login for the seeded user (same graph-backed server). */
    private suspend fun HttpClient.getToken(identifier: String): String {
        val res: HttpResponse = post("/v1/auth/login/password") {
            contentType(ContentType.Application.Json)
            setBody("""{"identifier":"$identifier","password":"password-1"}""")
        }
        val json: JsonObject = Json.parseToJsonElement(res.bodyAsText()).jsonObject
        return json["tokens"]!!.jsonObject["accessToken"]!!.jsonPrimitive.content
    }
}
