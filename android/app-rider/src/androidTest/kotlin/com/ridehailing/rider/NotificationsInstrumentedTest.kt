package com.ridehailing.rider

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * P9-1 notifications e2e cell (the BACKLOG row's last remaining item): the ride event
 * chain must reach the RIDER as a real user-facing notification. Single emulator, two
 * actors - the rider drives the UI (login -> book Harbor->Airport), the driver is an
 * API actor (register -> admin-promote -> duty on -> accept the UI-booked ride), then
 * the rider's notifications card must show "Your driver accepted the ride"
 * (NotificationEventTap ride.accepted mapping, r47a) after a reload.
 *
 * Honest split on the LIVE banner: the WS-pushed overlay (r47e) is POLLed for 15s and
 * its presence is RECORDED in the storyboard artifact, but it does NOT fail the cell -
 * the banner mechanics are pinned by SocketTest 6 (unit) and a shared-emulator WS
 * reconnect window is exactly the flake class this suite has learned to keep out of
 * the shard. The DATA flow (event -> durable inbox row) is the hard assert here.
 *
 * Runs ONLY where the compose stack is reachable (10.0.2.2:8080); skips elsewhere -
 * same skip semantics as BookingInstrumentedTest.
 */
@RunWith(AndroidJUnit4::class)
class NotificationsInstrumentedTest {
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

    // ---- REST helpers (the DriverBoardInstrumentedTest actor pattern, rider-side) ----

    private fun http(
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

    private fun register(phone: String, password: String, name: String): Int =
        http(
            "POST", "/v1/auth/register",
            """{"displayName":"$name","password":"$password","phone":"$phone"}""",
        ).first

    private fun loginToken(identifier: String, password: String): String {
        val (code, body) = http(
            "POST", "/v1/auth/login/password",
            """{"identifier":"$identifier","password":"$password"}""",
        )
        assertTrue("login $identifier failed (code=$code, body=$body)", code == 200)
        return org.json.JSONObject(body).getJSONObject("tokens").getString("accessToken")
    }

    private fun userId(token: String): String {
        val (code, body) = http("GET", "/v1/me", token = token)
        assertTrue("GET /v1/me failed (code=$code)", code == 200)
        return org.json.JSONObject(body).getString("id")
    }

    private fun promoteToDriver(adminToken: String, targetUserId: String) {
        val (code, body) = http(
            "PATCH", "/v1/admin/users/$targetUserId",
            """{"role":"DRIVER"}""", token = adminToken,
        )
        assertTrue("admin role->DRIVER failed (code=$code, body=$body)", code == 200 || code == 204)
    }

    /** Duty on (coordinates unused by the accept path but required by the DTO). */
    private fun dutyOn(driverToken: String) {
        val (code, body) = http(
            "POST", "/v1/driver/duty",
            """{"online":true,"lat":43.7384,"lon":7.4246}""", token = driverToken,
        )
        assertTrue("duty on failed (code=$code, body=$body)", code == 200)
    }

    /** Accept the REQUESTED Harbor->Airport ride the rider booked via the UI. */
    private fun acceptHarborRide(driverToken: String): String {
        val (code, body) = http("GET", "/v1/driver/rides/available?limit=50", token = driverToken)
        assertTrue("available listing failed (code=$code, body=$body)", code == 200)
        val rides = org.json.JSONObject(body).getJSONArray("rides")
        assertTrue("no available rides at all", rides.length() > 0)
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
        assertTrue(
            "no REQUESTED Harbor->Airport ride found (the rider's UI booking never landed or expired)",
            target != null,
        )
        val (acode, abody) = http("POST", "/v1/rides/${target!!}/accept", "{}", token = driverToken)
        assertTrue("accept failed (code=$acode, body=$abody)", acode == 200 || acode == 201)
        return target
    }

    // ---- UI helpers (the battle-tested ChatShare/Booking patterns) ----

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
                        placeId = "e2e-notif-harbor", name = "Harbor", lat = 43.7384, lng = 7.4246,
                        source = PLACE_SOURCE_RECENT, lastUsedMs = now,
                    ),
                )
                db.placeDao().upsert(
                    PlaceEntity(
                        placeId = "e2e-notif-airport", name = "Airport", lat = 43.7543, lng = 7.4312,
                        source = PLACE_SOURCE_RECENT, lastUsedMs = now - 1,
                    ),
                )
            }
        } finally {
            db.close()
        }
    }

    private fun nodeExists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Prefix matcher - compose tags are EXACT by default, indexed tags need this. */
    private fun nodesWithTagPrefix(prefix: String) =
        composeRule.onAllNodes(
            androidx.compose.ui.test.SemanticsMatcher("tag-prefix-$prefix") {
                it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith(prefix) == true
            },
            useUnmergedTree = true,
        ).fetchSemanticsNodes()

    private fun firstNodeText(tag: String): String =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.config
            ?.getOrNull(SemanticsProperties.Text)
            ?.joinToString("")
            ?: ""

    /**
     * r48e/r49c pattern: coordinate tap first, then the OnClick SEMANTICS ACTION when
     * the screen does not react - the post-logout recomposition window no-ops taps.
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
            "tap on $tag never took effect in 2 attempts; booking_pickup='${firstNodeText("booking_pickup")}'",
        )
    }

    private fun ensureSignedOut() {
        if (!nodeExists("session_info")) return
        repeat(3) { _ ->
            composeRule.onNodeWithTag("session_logout", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.OnClick)
            val softDeadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < softDeadline) {
                if (nodeExists("login_identifier")) return
                Thread.sleep(300)
            }
        }
        org.junit.Assert.fail("logout did not reveal the login card in 3 attempts")
    }

    @Test
    fun driverAcceptNotifiesTheRiderInbox() {
        storyboard.step("Precondition: backend compose stack reachable") {
            org.junit.Assume.assumeTrue(
                "backend 10.0.2.2:8080 not reachable - skip (no test stack)",
                backendReachable(),
            )
        }

        val riderPhone = "+37760000011"
        val driverPhone = "+37760000013"
        val password = "notif-e2e-pass-42"

        lateinit var driverToken: String
        lateinit var acceptedRideId: String

        storyboard.step("Seed: register rider + driver, admin-promote the driver") {
            seedPlaces()
            val regRider = register(riderPhone, password, "Notif Rider")
            val regDriver = register(driverPhone, password, "Notif Driver")
            assertTrue(
                "register refused (rider=$regRider driver=$regDriver, 201/409 expected)",
                (regRider == 201 || regRider == 409) && (regDriver == 201 || regDriver == 409),
            )
            val adminToken = loginToken("15550088888", "contract-admin-pass-42")
            driverToken = loginToken(driverPhone, password)
            promoteToDriver(adminToken, userId(driverToken))
        }

        storyboard.step("Rider login via the settings card") {
            composeRule.waitForIdle()
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_account))
                .performClick()
            composeRule.waitForIdle()
            ensureSignedOut()
            composeRule.onNodeWithTag("login_identifier").performTextReplacement(riderPhone)
            composeRule.onNodeWithTag("login_password").performTextReplacement(password)
            Espresso.closeSoftKeyboard()
            composeRule.onNodeWithTag("login_submit", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.OnClick)
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                if (nodeExists("session_info")) break
                if (nodeExists("login_error")) {
                    org.junit.Assert.fail("login failed on-screen: '${firstNodeText("login_error")}'")
                }
                Thread.sleep(500)
            }
            if (!nodeExists("session_info")) {
                org.junit.Assert.fail("no session card 20s after login; login_error='${firstNodeText("login_error")}'")
            }
        }

        storyboard.step("Rider books Harbor -> Airport via the UI") {
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_ride))
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("map_search").performTextReplacement("Harbor")
            composeRule.waitUntil(timeoutMillis = 10_000) { nodeExists("map_result_e2e-notif-harbor") }
            Espresso.closeSoftKeyboard()
            tapWithFallback("map_result_e2e-notif-harbor") { firstNodeText("booking_pickup").contains("Harbor") }
            composeRule.onNodeWithTag("map_search").performTextReplacement("Airport")
            composeRule.waitUntil(timeoutMillis = 10_000) { nodeExists("map_result_e2e-notif-airport") }
            Espresso.closeSoftKeyboard()
            tapWithFallback("map_result_e2e-notif-airport") { nodeExists("booking_book") }
            composeRule.onNodeWithTag("booking_book").performScrollTo()
            tapWithFallback("booking_book", secondWindowMs = 30_000) {
                nodeExists("trip_status") || nodeExists("booking_error")
            }
            if (nodeExists("booking_error")) {
                org.junit.Assert.fail("book failed on-screen: '${firstNodeText("booking_error")}'")
            }
        }

        storyboard.step("Driver actor: duty on -> accept the ride (ride.accepted event)") {
            dutyOn(driverToken)
            acceptedRideId = acceptHarborRide(driverToken)
        }

        var bannerSeen = false

        storyboard.step("LIVE banner poll (WS push; recorded, folded into the final assert)") {
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                if (nodeExists("notif_banner")) {
                    bannerSeen = true
                    break
                }
                Thread.sleep(500)
            }
            // The banner mechanics are SocketTest 6 (unit); a shared-emulator WS reconnect
            // window must not flake the shard - presence rides in the final assert message.
        }

        storyboard.step("Inbox: the accepted notification renders after reload") {
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_account))
                .performClick()
            composeRule.waitForIdle()
            // The settings pane has NO scrollable ancestor (run 46491544699: performScrollTo
            // died "no parent layout with a Scroll SemanticsAction") - the plain Column
            // composes every card even off-screen, so dispatch the OnClick semantics
            // action directly: no hit-testing, no scroll needed.
            composeRule.onNodeWithTag("notif_reload", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.OnClick)
            // Pair title_i/body_i by the INDEX IN THE TAG within a SINGLE semantic
            // scan (T16, run 47249009175): the old code fetched titles and bodies in
            // TWO separate passes - between them the inbox list can recompose and the
            // positional pairing latched a title of one row onto the body of another
            // ("notification body must carry the ride id, got 'Ride <other-id>'").
            // The contract stays precise: the row whose title says accepted AND whose
            // body carries THIS ride's id must render after reload.
            val deadline = System.currentTimeMillis() + 15_000
            var matchedBody: String? = null
            var rowsDump = "no rows composed yet"
            while (System.currentTimeMillis() < deadline && matchedBody == null) {
                val entries = mutableMapOf<Int, Pair<String, String>>() // row idx -> (title, body)
                for (n in nodesWithTagPrefix("notif_row_")) {
                    val tag = n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag) ?: continue
                    val m = Regex("notif_row_(title|body)_(\\d+)").find(tag) ?: continue
                    val text = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
                    val idx = m.groupValues[2].toInt()
                    val prev = entries.getOrDefault(idx, "" to "")
                    entries[idx] = if (m.groupValues[1] == "title") text to prev.second else prev.first to text
                }
                if (entries.isNotEmpty()) {
                    rowsDump = entries.entries.sortedBy { it.key }
                        .joinToString(" | ") { (i, tb) -> "#$i title='${tb.first}' body='${tb.second}'" }
                }
                for ((_, tb) in entries) {
                    if (tb.first.contains("accepted") && tb.second.contains(acceptedRideId)) {
                        matchedBody = tb.second
                        break
                    }
                }
                if (matchedBody == null) Thread.sleep(500)
            }
            assertTrue(
                "no inbox row pairs title 'accepted' with body carrying ride $acceptedRideId after reload " +
                    "(bannerSeen=$bannerSeen, rows=[$rowsDump])",
                matchedBody != null,
            )
        }

        storyboard.step("Cleanup: sign out so sibling classes start from a clean state") {
            // r47b lesson (re-confirmed by run 46487786446: RiderLaunch saw my session):
            // every class leaves the app signed out - RiderLaunch's nav test assumes it.
            composeRule.waitForIdle()
            ensureSignedOut()
        }
    }
}
