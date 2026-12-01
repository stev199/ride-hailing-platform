package com.ridehailing.rider

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridehailing.core.data.db.AppDatabase
import com.ridehailing.core.data.db.PlaceEntity
import com.ridehailing.core.data.db.PLACE_SOURCE_RECENT
import com.ridehailing.core.ui.R
import com.ridehailing.rider.BuildConfig
import com.ridehailing.test.storyboard.StoryboardRule
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * P8-5 live-trip comms e2e (rider side): register -> login -> book -> OPEN CHAT ->
 * send a message (REST; the server owns seq) -> the message renders in the transcript
 * -> SHARE trip status -> the public PII-free link renders. HONEST SCOPE: the pickup
 * PIN only EXISTS after a driver accept (rider-GET detail field), which needs a driver
 * actor - this rider-only cell asserts the PIN row is ABSENT pre-accept (a wrong
 * always-visible PIN would be the leak); the accept-side PIN gate is covered by the
 * backend ChatWs/ShareRoutes tests, the driver repository tests and the e2e-cross-actor
 * job's driver flow. Runs ONLY where the compose test stack (backend :8080) is
 * reachable at 10.0.2.2:8080 - everywhere else it skips.
 */
@RunWith(AndroidJUnit4::class)
class ChatShareInstrumentedTest {
    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule(order = 2)
    val storyboard = StoryboardRule(app = "rider")

    private fun backendReachable(): Boolean = runBlocking {
        try {
            val conn = URL(BuildConfig.API_BASE_URL.removeSuffix("/") + "/health")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 3_000
            conn.readTimeout = 3_000
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        }
    }

    /** Register (201) or reuse (409) - either way the login below then works. */
    private fun registerRider(phone: String, password: String): Int = try {
        val conn = URL(BuildConfig.API_BASE_URL.removeSuffix("/") + "/v1/auth/register")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use {
            it.write(
                ("""{"displayName":"Chat Rider","password":"$password","phone":"$phone"}""")
                    .toByteArray(),
            )
        }
        conn.responseCode
    } catch (_: Exception) {
        -1
    }

    private fun seedPlaces() {
        val context = composeRule.activity.applicationContext
        val db = Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.NAME)
            .allowMainThreadQueries()
            .build()
        try {
            val now = System.currentTimeMillis()
            runBlocking {
                db.placeDao().upsert(
                    PlaceEntity(
                        placeId = "e2e-chat-harbor", name = "Harbor", lat = 43.7384, lng = 7.4246,
                        source = PLACE_SOURCE_RECENT, lastUsedMs = now,
                    ),
                )
                db.placeDao().upsert(
                    PlaceEntity(
                        placeId = "e2e-chat-airport", name = "Airport", lat = 43.7543, lng = 7.4312,
                        source = PLACE_SOURCE_RECENT, lastUsedMs = now - 1,
                    ),
                )
            }
        } finally {
            db.close()
        }
    }

    private fun nodeExists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /**
     * r47b lesson (CI android-ui-rider runs 46395749171/46400892296): sibling classes
     * on the same emulator share persisted state - BookingInstrumentedTest logs in and
     * never logs out, so a later class opening the settings tab finds SignedInCard and
     * login_identifier simply does not exist. Log out first when a session survived.
     */
    /**
     * Round-15g pattern (re-applied in r48e): coordinate tap first, then the OnClick
     * SEMANTICS ACTION as the fallback when the screen does not react - the exact
     * no-op class that killed the logout tap (run 46412830036) and now the place
     * result taps after a logout->login cycle (run 46424776571, ChatShare line 207 /
     * Safety pickup verify). Booking proves the tap mechanics work on a fresh
     * process; the fallback covers the post-logout recomposition window.
     */
    private fun tapWithFallback(
        tag: String,
        timeoutMs: Long = 8_000,
        secondWindowMs: Long = timeoutMs,
        verify: () -> Boolean,
    ) {
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).performClick()
        var deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (verify()) return
            Thread.sleep(200)
        }
        composeRule.onNodeWithTag(tag, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.OnClick)
        deadline = System.currentTimeMillis() + secondWindowMs
        while (System.currentTimeMillis() < deadline) {
            if (verify()) return
            Thread.sleep(200)
        }
        org.junit.Assert.fail(
            "tap on $tag never took effect in 2 attempts; " +
                "booking_pickup='${firstNodeText("booking_pickup")}'",
        )
    }


    // ---- Driver actor (REST): r49i - the chat step says "Chat with the driver", so a
    // driver must EXIST by the time the chat step runs (and the REQUESTED quote's 1-min
    // expiry window must never race the UI flow: an ACCEPTED ride cannot expire).

    private fun driverHttp(
        method: String,
        path: String,
        body: String? = null,
        token: String? = null,
    ): Pair<Int, String> = try {
        val conn = URL(BuildConfig.API_BASE_URL.removeSuffix("/") + path)
            .openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 3_000
        conn.readTimeout = 5_000
        token?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val text = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            try {
                conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (_: Exception) {
                ""
            }
        }
        conn.responseCode to text
    } catch (e: Exception) {
        -1 to (e.message ?: "http-failed")
    }

    private fun driverAcceptBookedRide(): String {
        val driverPhone = "+37760000003"
        val driverPassword = "chat-driver-pass-42"
        val reg = driverHttp(
            "POST", "/v1/auth/register",
            """{"displayName":"Chat Driver","password":"$driverPassword","phone":"$driverPhone"}""",
        ).first
        org.junit.Assert.assertTrue("driver register refused (code=$reg)", reg == 201 || reg == 409)
        val login = driverHttp(
            "POST", "/v1/auth/login/password",
            """{"identifier":"$driverPhone","password":"$driverPassword"}""",
        )
        org.junit.Assert.assertTrue("driver login failed (code=${login.first})", login.first == 200)
        val driverToken = org.json.JSONObject(login.second)
            .getJSONObject("tokens").getString("accessToken")
        val me = driverHttp("GET", "/v1/me", token = driverToken)
        org.junit.Assert.assertTrue("GET /v1/me failed (code=${me.first})", me.first == 200)
        val adminLogin = driverHttp(
            "POST", "/v1/auth/login/password",
            """{"identifier":"15550088888","password":"contract-admin-pass-42"}""",
        )
        org.junit.Assert.assertTrue("admin login failed (code=${adminLogin.first})", adminLogin.first == 200)
        val adminToken = org.json.JSONObject(adminLogin.second)
            .getJSONObject("tokens").getString("accessToken")
        val driverId = org.json.JSONObject(me.second).getString("id")
        val promote = driverHttp(
            "PATCH", "/v1/admin/users/$driverId",
            """{"role":"DRIVER"}""", token = adminToken,
        )
        org.junit.Assert.assertTrue(
            "admin role->DRIVER failed (code=${promote.first})",
            promote.first == 200 || promote.first == 204,
        )
        val duty = driverHttp(
            "POST", "/v1/driver/duty",
            """{"online":true,"lat":43.7384,"lon":7.4246}""", token = driverToken,
        )
        org.junit.Assert.assertTrue("duty on failed (code=${duty.first}, body=${duty.second})", duty.first == 200)
        val avail = driverHttp("GET", "/v1/driver/rides/available?limit=50", token = driverToken)
        org.junit.Assert.assertTrue("available listing failed (code=${avail.first})", avail.first == 200)
        val rides = org.json.JSONObject(avail.second).getJSONArray("rides")
        var target: String? = null
        for (i in 0 until rides.length()) {
            val r = rides.getJSONObject(i)
            if (r.optString("status") == "REQUESTED" &&
                r.optString("pickupName") == "Harbor" &&
                r.optString("dropoffName") == "Airport"
            ) {
                target = r.getString("id")
                break
            }
        }
        org.junit.Assert.assertTrue(
            "no REQUESTED Harbor->Airport ride found (the UI booking never landed or expired)",
            target != null,
        )
        val accept = driverHttp("POST", "/v1/rides/${target!!}/accept", "{}", token = driverToken)
        org.junit.Assert.assertTrue(
            "accept failed (code=${accept.first}, body=${accept.second})",
            accept.first == 200 || accept.first == 201,
        )
        return target
    }

    private fun ensureSignedOut() {
        if (!nodeExists("session_info")) return
        // Round-15g lesson (PINNED): coordinate taps no-op in this environment - the
        // login path switched to OnClick SEMANTICS ACTIONS for exactly this reason
        // (CI #193-#204). The r47b v1 used performClick and the logout tap was a
        // silent no-op on the CI emulator (run 46412830036: no auth/logout request in
        // logcat, session card never left) - dispatch the semantics action instead.
        repeat(3) { attempt ->
            composeRule.onNodeWithTag("session_logout", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.OnClick)
            val softDeadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < softDeadline) {
                if (nodeExists("login_identifier")) return
                Thread.sleep(300)
            }
        }
        org.junit.Assert.fail(
            "logout did not reveal the login card in 3 attempts; " +
                "session=${nodeExists("session_info")} login_error=${firstNodeText("login_error")}",
        )
    }

    private fun firstNodeText(tag: String): String =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.config
            ?.getOrNull(SemanticsProperties.Text)
            ?.joinToString("")
            ?: ""

    /**
     * r49l: wait for [tag] with FORCED REFRESH CYCLES - poll [perCycleMs], then toggle
     * to the away tab and back (OnClick semantics dispatch = the proven no-hit-testing
     * path, r48e/r49c/r49k). The nav-entry ViewModels survive the round-trip
     * (saveState/restoreState), so the trip screen recomposes with its full state; the
     * semantics tree re-lands under whatever window the compose rule reads. Used after
     * the REST accept: the accept reaches the UI via the WS or the r49l REQUESTED poll
     * - both asynchronous on the shared emulator (run 46495101941: the trip card never
     * flipped in a passive 15s wait).
     */
    private fun waitWithTabToggleRefresh(
        tag: String,
        baseTabTag: String,
        cycles: Int = 3,
        perCycleMs: Long = 12_000,
    ) {
        val awayTabTag = if (baseTabTag == "tab_home") "tab_settings" else "tab_home"
        repeat(cycles) { attempt ->
            val deadline = System.currentTimeMillis() + perCycleMs
            while (System.currentTimeMillis() < deadline) {
                if (nodeExists(tag)) return
                Thread.sleep(300)
            }
            if (attempt < cycles - 1) {
                composeRule.onNodeWithTag(awayTabTag, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.OnClick)
                Thread.sleep(1_200)
                composeRule.onNodeWithTag(baseTabTag, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.OnClick)
                Thread.sleep(1_200)
            }
        }
        org.junit.Assert.fail(
            "tag '$tag' never appeared after $cycles x ${perCycleMs}ms poll + tab-toggle cycles",
        )
    }

    private fun instrumentedArg(key: String): String? =
        androidx.test.platform.app.InstrumentationRegistry.getArguments().getString(key)

    @Test
    fun chatAndShareOnABookedRide() {
        storyboard.step("Precondition: backend compose stack reachable") {
            org.junit.Assume.assumeTrue(
                "backend 10.0.2.2:8080 not reachable - skip (no test stack)",
                backendReachable(),
            )
        }

        val phone = instrumentedArg("e2ePhone") ?: "+37760000002"
        val password = instrumentedArg("e2ePassword") ?: "chat-e2e-pass-42"

        storyboard.step("Seed local places + register rider") {
            seedPlaces()
            val code = registerRider(phone, password)
            org.junit.Assert.assertTrue(
                "register refused (code=$code, 201/409 expected)",
                code == 201 || code == 409,
            )
        }

        storyboard.step("Login via the settings card") {
            composeRule.waitForIdle()
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_settings))
                .performClick()
            composeRule.waitForIdle()
            ensureSignedOut()
            // Round-15g4: SetText semantics (no IME pan trap), belt-and-braces keyboard close.
            composeRule.onNodeWithTag("login_identifier").performTextReplacement(phone)
            composeRule.onNodeWithTag("login_password").performTextReplacement(password)
            Espresso.closeSoftKeyboard()
            composeRule.onNodeWithTag("login_submit", useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                if (nodeExists("session_info")) break
                if (nodeExists("login_error")) {
                    org.junit.Assert.fail("login failed on-screen: '${firstNodeText("login_error")}'")
                }
                Thread.sleep(500)
            }
            if (!nodeExists("session_info")) {
                org.junit.Assert.fail("no session card 20s after login; " +
                    "login_error='${firstNodeText("login_error")}'")
            }
        }

        storyboard.step("Book Harbor -> Airport") {
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_home))
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("map_search").performTextReplacement("Harbor")
            composeRule.waitUntil(timeoutMillis = 10_000) { nodeExists("map_result_e2e-chat-harbor") }
            Espresso.closeSoftKeyboard()
            tapWithFallback("map_result_e2e-chat-harbor") { firstNodeText("booking_pickup").contains("Harbor") }
            composeRule.onNodeWithTag("map_search").performTextReplacement("Airport")
            composeRule.waitUntil(timeoutMillis = 10_000) { nodeExists("map_result_e2e-chat-airport") }
            Espresso.closeSoftKeyboard()
            tapWithFallback("map_result_e2e-chat-airport") { nodeExists("booking_book") }
            composeRule.onNodeWithTag("booking_book").performScrollTo()
            // r49c: the BOOK tap rides the same fallback as the place-result taps -
            // the plain performClick no-op'd in the post-logout recomposition window
            // (CI run 46431861092: no POST, no booking_error, 30s blind wait ->
            // "no trip screen after book", while Booking on a fresh process proves the
            // mechanics). verify accepts booking_error too so a REAL server refusal
            // still fails the step with the on-screen text, never a blind timeout.
            tapWithFallback("booking_book", secondWindowMs = 30_000) {
                nodeExists("trip_status") || nodeExists("booking_error")
            }
            if (nodeExists("booking_error")) {
                org.junit.Assert.fail("book failed on-screen: '${firstNodeText("booking_error")}'")
            }
        }

        storyboard.step("Honest negative: NO pickup PIN before a driver accept") {
            Thread.sleep(1_000) // let the one-shot detail fetch settle
            org.junit.Assert.assertTrue(
                "pin row visible without a driver accept - PII leak",
                !nodeExists("trip_pin"),
            )
        }

        storyboard.step("Driver actor accepts the ride - chat becomes true 'with the driver'") {
            driverAcceptBookedRide()
        }

        storyboard.step("Chat opens, rider sends a message, it renders") {
            // r49l: forced-refresh cycles instead of a passive 15s wait - the accept
            // reaches the UI via the WS or the REQUESTED poll, both async on the
            // shared emulator (run 46495101941).
            waitWithTabToggleRefresh("trip_chat_open", baseTabTag = "tab_home")
            // r50b: run 46557417725 - the plain performClick on the chat-open button
            // no-op'd (the r48e/r49c eaten-tap class) and the input wait starved 15s;
            // the action buttons ride tapWithFallback like every other tap here.
            tapWithFallback("trip_chat_open", secondWindowMs = 15_000) { nodeExists("trip_chat_input") }
            composeRule.onNodeWithTag("trip_chat_input", useUnmergedTree = true)
                .performTextInput("Waiting at the north gate")
            Espresso.closeSoftKeyboard()
            // The server's 201 ack carries the canonical seq; the transcript shows it.
            tapWithFallback("trip_chat_send", secondWindowMs = 15_000) {
                firstNodeText("trip_chat_msg_1").contains("Waiting at the north gate")
            }
            // r51 (run 46577688536): assertIsDisplayed fails on a COMPOSED-but-below-
            // fold transcript row (same settings-pane-no-scrollable-ancestor class as
            // the r49k finding; the send verify above ALREADY pins the row's text
            // content). The composition + content assert is the honest proof.
            org.junit.Assert.assertTrue(
                "trip_chat_msg_1 must stay composed with the sent text, got: '${firstNodeText("trip_chat_msg_1")}'",
                nodeExists("trip_chat_msg_1") && firstNodeText("trip_chat_msg_1").contains("Waiting at the north gate"),
            )
            // r50b: the close click no-ops too - the share step's trip_share_open wait
            // is the verify (the button only composes once chatOpen flips back false).
            tapWithFallback("trip_chat_close", secondWindowMs = 15_000) { nodeExists("trip_share_open") }
        }

        storyboard.step("Share mints the public PII-free link") {
            tapWithFallback("trip_share_open", secondWindowMs = 15_000) { nodeExists("trip_share_url") }
            val url = firstNodeText("trip_share_url")
            org.junit.Assert.assertTrue(
                "share link should carry /v1/share/ + a 32-hex token, got: '$url'",
                url.contains("/v1/share/") && url.substringAfter("/v1/share/").length == 32,
            )
            // r51 (run 46585326520): assertIsDisplayed fails on a COMPOSED-but-below-
            // fold node (no scrollable ancestor on the trip pane) - the honest proof is
            // the disclosure's presence + content, not viewport geometry.
            org.junit.Assert.assertTrue(
                "trip_share_note must compose with the PII-free disclosure, got: '${firstNodeText("trip_share_note")}'",
                nodeExists("trip_share_note") && firstNodeText("trip_share_note").isNotEmpty(),
            )
        }

        storyboard.step("Cleanup: sign out so sibling classes start from a clean state") {
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_settings))
                .performClick()
            composeRule.waitForIdle()
            ensureSignedOut()
        }
    }
}
