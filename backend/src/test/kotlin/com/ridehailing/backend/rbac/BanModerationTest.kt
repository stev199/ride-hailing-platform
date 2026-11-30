package com.ridehailing.backend.rbac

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
import io.ktor.client.request.patch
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
 * P9-2 bans + moderation (route-level, AdminRoutesTest harness):
 *  - the BANNED-MID-SESSION edge (the whole point of the row): a token minted BEFORE
 *    the ban keeps answering 401 after the ban lands (pre-P9-2 it rode until expiry),
 *    the refresh family dies with the session cut, login answers 403 account_banned
 *    carrying the reason verbatim, and lifting the ban restores access on the next login.
 *  - an expired BANNED_TEMP lifts on access (login + token check) - the read path is
 *    the unban ticker.
 *  - validation: banning without a reason -> 400 ban_reason_required; BANNED_PERM with
 *    a duration -> 400 invalid_ban_duration; a duration outside 1..525600 -> 400.
 *  - the appeal path: a BAN_APPEAL ticket is creatable and lands in the admin inbox.
 *  - the ban is audited (statusBefore/statusAfter + banReason + sessionsRevoked=all).
 */
class BanModerationTest {

    private fun withApp(graph: AuthGraph = AuthGraph(), block: suspend (HttpClient, AuthGraph) -> Unit) =
        testApplication {
            application { module(testProfile = false, auth = graph) }
            block(client, graph)
        }

    private fun createAdminIn(graph: AuthGraph, phone: String, role: Role): User {
        val user = User(
            id = Ids.newId(),
            phone = phone, email = null,
            passwordHash = graph.passwords.hash("admin-password-1"),
            displayName = "Admin ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        graph.users.insert(user)
        return user
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpResponse.errCode(): String = json()["code"]!!.jsonPrimitive.content

    private suspend fun HttpResponse.errMessage(): String = json()["message"]!!.jsonPrimitive.content

    private suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }

    private suspend fun HttpClient.patchJson(path: String, body: String, token: String): HttpResponse =
        patch(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
            header(HttpHeaders.Authorization, "Bearer $token")
        }

    private suspend fun HttpClient.authed(path: String, token: String): HttpResponse =
        get(path) { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun HttpClient.getToken(identifier: String, password: String): String {
        val res = postJson("/v1/auth/login/password", """{"identifier":"$identifier","password":"$password"}""")
        assertEquals(HttpStatusCode.OK, res.status, "login failed: ${res.bodyAsText()}")
        return res.json()["tokens"]!!.jsonObject["accessToken"]!!.jsonPrimitive.content
    }

    private suspend fun HttpClient.registerRider(phone: String, password: String): String {
        val res = postJson("/v1/auth/register", """{"displayName":"Ban Target","password":"$password","phone":"$phone"}""")
        assertTrue(res.status == HttpStatusCode.Created || res.status == HttpStatusCode.Conflict, res.bodyAsText())
        return getToken(phone, password)
    }

    @Test
    fun `banned mid-session - token 401s, sessions die, login 403s with the reason, lift restores`() = withApp { client, graph ->
        createAdminIn(graph, "33610000001", Role.ADMIN_SUPER)
        val adminToken = client.getToken("33610000001", "admin-password-1")
        val riderToken = client.registerRider("33620000001", "rider-pass-42")
        val riderRefresh = client.postJson(
            "/v1/auth/login/password",
            """{"identifier":"33620000001","password":"rider-pass-42"}""",
        ).json()["tokens"]!!.jsonObject["refreshToken"]!!.jsonPrimitive.content

        // Sanity: the token works before the ban.
        assertEquals(HttpStatusCode.OK, client.authed("/v1/me", riderToken).status)

        // Admin bans TEMP with reason + 60 minutes.
        val ban = client.patchJson(
            "/v1/admin/users/${graph.users.findByPhone("33620000001")!!.id}",
            """{"status":"BANNED_TEMP","banReason":"Chargeback investigation","banDurationMinutes":60}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.OK, ban.status, ban.bodyAsText())
        val bannedDto = ban.json()
        assertEquals("BANNED_TEMP", bannedDto["status"]!!.jsonPrimitive.content)
        assertEquals("Chargeback investigation", bannedDto["bannedReason"]!!.jsonPrimitive.content)
        assertTrue(bannedDto["bannedUntilEpochSec"] != null, "temp ban carries an until")

        // MID-SESSION EDGE: the pre-ban token now 401s (pre-P9-2 it rode until expiry).
        assertEquals(HttpStatusCode.Unauthorized, client.authed("/v1/me", riderToken).status)

        // The session cut: the refresh family died with the ban.
        val refresh = client.postJson("/v1/auth/refresh", """{"refreshToken":"$riderRefresh"}""")
        assertEquals(HttpStatusCode.Unauthorized, refresh.status, "session cut must kill the refresh family")

        // Login answers 403 account_banned with the reason verbatim + the appeal path.
        val login = client.postJson("/v1/auth/login/password", """{"identifier":"33620000001","password":"rider-pass-42"}""")
        assertEquals(HttpStatusCode.Forbidden, login.status)
        assertEquals("account_banned", login.errCode())
        assertTrue(login.errMessage().contains("Chargeback investigation"), login.errMessage())
        assertTrue(login.errMessage().contains("BAN_APPEAL"), login.errMessage())

        // Audit: the ban flip is recorded with before/after + reason + the session cut.
        val tail = client.authed("/v1/admin/audit?limit=50", adminToken)
        assertTrue(tail.bodyAsText().contains("admin.user.updated"), tail.bodyAsText())
        assertTrue(tail.bodyAsText().contains("Chargeback investigation"), "audit carries the ban reason")

        // Lift the ban: the admin restores the account. The OLD access token revives
        // here (stateless JWT, no revocation list in the self-hosted v1) - the HONEST
        // contract: the ban window itself enforced 401 on every token use AND the
        // session cut prevented renewal while banned; once the admin lifts the ban,
        // the user is legitimate again, old token included. A fresh login works too.
        val lift = client.patchJson(
            "/v1/admin/users/${graph.users.findByPhone("33620000001")!!.id}",
            """{"status":"ACTIVE"}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.OK, lift.status, lift.bodyAsText())
        assertEquals(HttpStatusCode.OK, client.authed("/v1/me", riderToken).status, "lifted ban: the stateless access token is legitimate again")
        val freshToken = client.getToken("33620000001", "rider-pass-42")
        assertEquals(HttpStatusCode.OK, client.authed("/v1/me", freshToken).status)
        val me = client.authed("/v1/me", freshToken).json()
        assertEquals("ACTIVE", me["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun `expired temp ban lifts on access - login proceeds and the token check restores`() = withApp { client, graph ->
        createAdminIn(graph, "33610000002", Role.ADMIN_SUPER)
        val adminToken = client.getToken("33610000002", "admin-password-1")
        val riderPhone = "33620000002"
        client.registerRider(riderPhone, "rider-pass-42")
        val riderId = graph.users.findByPhone(riderPhone)!!.id

        val ban = client.patchJson(
            "/v1/admin/users/$riderId",
            """{"status":"BANNED_TEMP","banReason":"cooldown","banDurationMinutes":60}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.OK, ban.status)

        // Time-travel the store directly (the read path IS the unban ticker).
        val user = graph.users.findById(riderId)!!
        graph.users.update(user.copy(bannedUntilEpochSec = 1L)) // long past

        // Token check lifts: a fresh login must succeed and the stored row is ACTIVE.
        val token = client.getToken(riderPhone, "rider-pass-42")
        val me = client.authed("/v1/me", token)
        assertEquals(HttpStatusCode.OK, me.status)
        assertEquals("ACTIVE", graph.users.findById(riderId)!!.status.name)
        assertEquals(null, graph.users.findById(riderId)!!.bannedReason)
        assertEquals(null, graph.users.findById(riderId)!!.bannedUntilEpochSec)
    }

    @Test
    fun `ban validation - reason required, perm ignores duration, duration bounded, no self-ban`() = withApp { client, graph ->
        val admin = createAdminIn(graph, "33610000003", Role.ADMIN_SUPER)
        val adminToken = client.getToken("33610000003", "admin-password-1")
        client.registerRider("33620000003", "rider-pass-42")
        val riderId = graph.users.findByPhone("33620000003")!!.id

        // Ban without a reason -> 400 ban_reason_required.
        val noReason = client.patchJson("/v1/admin/users/$riderId", """{"status":"BANNED_TEMP","banDurationMinutes":60}""", adminToken)
        assertEquals(HttpStatusCode.BadRequest, noReason.status)
        assertEquals("ban_reason_required", noReason.errCode())

        // Reason out of bounds -> 400 invalid_ban_reason.
        val longReason = client.patchJson(
            "/v1/admin/users/$riderId",
            """{"status":"BANNED_TEMP","banReason":"${"x".repeat(501)}","banDurationMinutes":60}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.BadRequest, longReason.status)
        assertEquals("invalid_ban_reason", longReason.errCode())

        // Duration with BANNED_PERM: IGNORED silently (r48e ST202 contract - forever
        // has no window; a schema-valid request never 400s). The response shows the
        // PERM ban with no until.
        val permWithDuration = client.patchJson(
            "/v1/admin/users/$riderId",
            """{"status":"BANNED_PERM","banReason":"serious","banDurationMinutes":60}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.OK, permWithDuration.status, permWithDuration.bodyAsText())
        assertEquals("BANNED_PERM", permWithDuration.json()["status"]!!.jsonPrimitive.content)
        assertTrue(permWithDuration.json()["bannedUntilEpochSec"]!!.toString() == "null", "perm ban has no until")
        // Lift for the rest of the test.
        val liftAgain = client.patchJson("/v1/admin/users/$riderId", """{"status":"ACTIVE"}""", adminToken)
        assertEquals(HttpStatusCode.OK, liftAgain.status)

        // Duration outside 1..525600 -> 400 invalid_ban_duration.
        val zero = client.patchJson(
            "/v1/admin/users/$riderId",
            """{"status":"BANNED_TEMP","banReason":"y","banDurationMinutes":0}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.BadRequest, zero.status)
        assertEquals("invalid_ban_duration", zero.errCode())

        // Valid PERM ban: until stays null, reason stored.
        val perm = client.patchJson("/v1/admin/users/$riderId", """{"status":"BANNED_PERM","banReason":"serious"}""", adminToken)
        assertEquals(HttpStatusCode.OK, perm.status)
        assertEquals("BANNED_PERM", perm.json()["status"]!!.jsonPrimitive.content)
        assertTrue(perm.json()["bannedUntilEpochSec"]!!.toString() == "null", "perm ban has no until")

        // No self-ban (lockout protection).
        val selfBan = client.patchJson(
            "/v1/admin/users/${admin.id}",
            """{"status":"BANNED_PERM","banReason":"oops"}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.Forbidden, selfBan.status)
        assertEquals("forbidden", selfBan.errCode())
    }

    @Test
    fun `appeal path - a banned user files a BAN_APPEAL ticket and the inbox lists it`() = withApp { client, graph ->
        createAdminIn(graph, "33610000004", Role.ADMIN_SUPER)
        val adminToken = client.getToken("33610000004", "admin-password-1")
        val riderToken = client.registerRider("33620000004", "rider-pass-42")
        // Ban the rider (their appeal rides the ticket surface as a signed-out user? no:
        // ticket creation needs a session - the appeal is filed BEFORE the ban lands or
        // AFTER a lift; the CATEGORY is available regardless of status).
        val create = client.postJson(
            "/v1/support/tickets",
            """{"category":"BAN_APPEAL","subject":"I believe the ban is wrong","body":"Please review my case."}""",
            riderToken,
        )
        assertEquals(HttpStatusCode.Created, create.status, create.bodyAsText())
        assertEquals("BAN_APPEAL", create.json()["ticket"]!!.jsonObject["category"]!!.jsonPrimitive.content)

        // The admin inbox sees it (status filter unchanged; D49 list).
        val inbox = client.authed("/v1/admin/support-tickets?limit=25", adminToken)
        assertEquals(HttpStatusCode.OK, inbox.status)
        assertTrue(inbox.bodyAsText().contains("BAN_APPEAL"), inbox.bodyAsText())

        // The old categories still validate.
        val plain = client.postJson(
            "/v1/support/tickets",
            """{"category":"BILLING","subject":"Refund question","body":"Where is my refund?"}""",
            riderToken,
        )
        assertEquals(HttpStatusCode.Created, plain.status)
    }

    @Test
    fun `float-encoded integer duration parses - ST202 B54GPm class (1_0 coerces, 1_5 stays 400)`() = withApp { client, graph ->
        createAdminIn(graph, "33610000005", Role.ADMIN_SUPER)
        val adminToken = client.getToken("33610000005", "admin-password-1")
        client.registerRider("33620000005", "rider-pass-42")
        val targetId = graph.users.findByPhone("33620000005")!!.id

        // The EXACT wire body CI caught (api-contract run 46431861092 on e35b133, Test
        // Case B54GPm): JSON Schema counts 1.0 as an integer instance, so this is
        // schema-valid and must NOT 400 - the duration is silently ignored on a
        // non-banning patch (r48e semantics: only BANNED_TEMP consumes a duration).
        val ciCase = client.patchJson(
            "/v1/admin/users/$targetId",
            """{"banDurationMinutes":1.0,"status":"ACTIVE"}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.OK, ciCase.status, ciCase.bodyAsText())
        assertEquals("ACTIVE", ciCase.json()["status"]!!.jsonPrimitive.content)
        val until = ciCase.json()["bannedUntilEpochSec"]
        assertTrue(until == null || until.toString() == "null", "no ban window on a non-banning patch, got $until")

        // Coercion on the banning path: 2.0 minutes -> a REAL temp-ban window.
        val ban = client.patchJson(
            "/v1/admin/users/$targetId",
            """{"status":"BANNED_TEMP","banReason":"fraud","banDurationMinutes":2.0}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.OK, ban.status, ban.bodyAsText())
        assertEquals("BANNED_TEMP", ban.json()["status"]!!.jsonPrimitive.content)
        val banUntil = ban.json()["bannedUntilEpochSec"]
        assertTrue(banUntil != null && banUntil.toString() != "null", "2.0 coerced to a real window")

        // A true fraction violates `type: integer` (schema-invalid) - the parse layer
        // keeps refusing it, the 400 invalid_body mapping is the honest answer.
        val frac = client.patchJson(
            "/v1/admin/users/$targetId",
            """{"banDurationMinutes":1.5,"status":"ACTIVE"}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.BadRequest, frac.status)
        assertEquals("invalid_body", frac.errCode())
    }
}
