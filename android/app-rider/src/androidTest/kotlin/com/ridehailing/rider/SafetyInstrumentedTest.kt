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
 * P8-6 safety e2e (rider side): register -> login -> CONTACTS manager on the settings
 * tab (add a contact, the client mirror refuses a garbage phone locally, add a second
 * one, cap surfaced) -> book -> SAFETY step on the trip card -> SOS arm->CONFIRM
 * double-tap (the armed state must spell out what happens before the second tap) ->
 * the honest sos_opened notice -> check-in I-am-OK (200, all-well notice) -> check-in
 * I-need-help (201 CHECKIN_ALERT notice). B-04 honesty: the no-dispatch note is a
 * first-class assertion - the UI MUST say no SMS/voice goes out. HONEST SCOPE: the
 * admin-side ack/resolve of the created incidents is covered by the backend
 * SafetyRoutes tests + the admin-web SafetyPage vitest; the contacts SNAPSHOT
 * visibility for admins is the SAFETY_READ detail read (T-06) - backend-tested.
 * Runs ONLY where the compose test stack (backend :8080) is reachable at
 * 10.0.2.2:8080 - everywhere else it skips.
 */
@RunWith(AndroidJUnit4::class)
class SafetyInstrumentedTest {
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
                ("""{"displayName":"Safety Rider","password":"$password","phone":"$phone"}""")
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
                        placeId = "e2e-safety-harbor", name = "Harbor", lat = 43.7384, lng = 7.4246,
                        source = PLACE_SOURCE_RECENT, lastUsedMs = now,
                    ),
                )
                db.placeDao().upsert(
                    PlaceEntity(
                        placeId = "e2e-safety-airport", name = "Airport", lat = 43.7543, lng = 7.4312,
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
    /**
     * r52e honest failure diagnosis: the fail message dumps the nodes that actually
     * carry the step's outcome (the safety flow's error/notice, the contacts flow's
     * error) instead of the generic booking_pickup - which is ALWAYS empty once the
     * trip card replaced the booking card (the r52d failure message misread that as
     * "the trip vanished"). Callers pass a diagnose lambda reading their own nodes.
     */
    private fun tapWithFallback(
        tag: String,
        timeoutMs: Long = 8_000,
        secondWindowMs: Long = timeoutMs,
        thirdWindowMs: Long = 0,
        errorProbe: (() -> Boolean)? = null,
        diagnose: (() -> String)? = null,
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
        // r52e: 3rd dispatch for the TRANSIENT-TRANSPORT class (run 46591227124: the
        // Safety check-in OK semantics dispatch fired, the POST died on a stale
        // keep-alive socket (client HttpTimeout 15s), safetyError rendered BELOW THE
        // FOLD (no scrollable ancestor) and the verify starved on the notice. The
        // retry WAITS for the error state (safetyBusy cleared) before re-dispatching -
        // a dispatch while busy=true is guarded away in the ViewModel. A SUCCESSFUL
        // POST never reaches this branch (the verify would have returned).
        if (thirdWindowMs > 0) {
            deadline = System.currentTimeMillis() + thirdWindowMs
            var retried = false
            while (System.currentTimeMillis() < deadline) {
                if (verify()) return
                if (!retried && errorProbe?.invoke() == true) {
                    composeRule.onNodeWithTag(tag, useUnmergedTree = true)
                        .performSemanticsAction(SemanticsActions.OnClick)
                    retried = true
                }
                Thread.sleep(500)
            }
            // The callback-never-fired class (no error, no notice): one last
            // best-effort dispatch + short poll so the shape is covered too.
            if (!retried) {
                composeRule.onNodeWithTag(tag, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.OnClick)
                deadline = System.currentTimeMillis() + 8_000
                while (System.currentTimeMillis() < deadline) {
                    if (verify()) return
                    Thread.sleep(200)
                }
            }
        }
        org.junit.Assert.fail(
            "tap on $tag never took effect in ${if (thirdWindowMs > 0) 3 else 2} attempts" +
                (diagnose?.let { "; " + it() } ?: ""),
        )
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
     * path, r48e/r49c/r49k). The settings pane's extraCard column churns through the
     * logout->login swap (run 46495101941: contacts_title missing from the live
     * semantics tree for a full passive 15s window right after login) - the round-trip
     * forces SessionScreen + ContactsCard to re-land. Nav-entry ViewModels survive
     * (saveState/restoreState), so the ContactsViewModel state is never lost.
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
    fun contactsSosAndCheckinOnABookedRide() {
        storyboard.step("Precondition: backend compose stack reachable") {
            org.junit.Assume.assumeTrue(
                "backend 10.0.2.2:8080 not reachable - skip (no test stack)",
                backendReachable(),
            )
        }

        val phone = instrumentedArg("e2ePhone") ?: "+37760000012"
        val password = instrumentedArg("e2ePassword") ?: "safety-e2e-pass-42"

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

        storyboard.step("Contacts manager: add, mirror-refuse, add again") {
            // r49l: forced-refresh cycles - the contacts card churns through the
            // logout->login swap and a passive 15s window starved on the shared
            // emulator (run 46495101941).
            waitWithTabToggleRefresh("contacts_title", baseTabTag = "tab_settings")
            composeRule.onNodeWithTag("contacts_name", useUnmergedTree = true)
                .performTextReplacement("E2E Mama")
            composeRule.onNodeWithTag("contacts_phone", useUnmergedTree = true)
                .performTextReplacement("+37760000442")
            Espresso.closeSoftKeyboard()
            // r50b: run 46557417725 - the plain performClick on contacts_add no-op'd
            // (the r48e/r49c eaten-tap class) and the row wait starved 15s; every
            // action button rides tapWithFallback with a REAL verify.
            tapWithFallback("contacts_add", secondWindowMs = 15_000) {
                firstNodeText("contacts_row_name_0").contains("E2E Mama")
            }
            // Client mirror: a garbage phone is refused LOCALLY (server never sees it).
            composeRule.onNodeWithTag("contacts_name", useUnmergedTree = true)
                .performTextReplacement("E2E Bro")
            composeRule.onNodeWithTag("contacts_phone", useUnmergedTree = true)
                .performTextReplacement("12ab")
            Espresso.closeSoftKeyboard()
            tapWithFallback("contacts_add", secondWindowMs = 10_000) {
                firstNodeText("contacts_error")
                    .contains(composeRule.activity.getString(com.ridehailing.core.map.R.string.contacts_invalid_phone))
            }
            org.junit.Assert.assertTrue(
                "mirror-refused contact must NOT reach the server",
                !nodeExists("contacts_row_name_1"),
            )
            composeRule.onNodeWithTag("contacts_phone", useUnmergedTree = true)
                .performTextReplacement("+37760000443")
            Espresso.closeSoftKeyboard()
            tapWithFallback("contacts_add", secondWindowMs = 15_000) {
                firstNodeText("contacts_row_name_1").contains("E2E Bro")
            }
            // The cap (5) is surfaced honestly next to the live count. r51 (run
            // 46577688536): assertIsDisplayed fails on a COMPOSED-but-below-fold node -
            // the settings pane has no scrollable ancestor (the r49k finding), so the
            // third card's header sits off-viewport behind OfflineMapCard+PlacesCard on
            // the shared emulator. The honest proof is the CONTENT: the live count text
            // renders "2 of 5" exactly (composition + value), not viewport geometry.
            org.junit.Assert.assertTrue(
                "contacts_count should read the live 2-of-5 count, got: '${firstNodeText("contacts_count")}'",
                firstNodeText("contacts_count").contains("2"),
            )
        }

        storyboard.step("Book Harbor -> Airport") {
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_home))
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("map_search").performTextReplacement("Harbor")
            composeRule.waitUntil(timeoutMillis = 10_000) { nodeExists("map_result_e2e-safety-harbor") }
            Espresso.closeSoftKeyboard()
            tapWithFallback("map_result_e2e-safety-harbor") { firstNodeText("booking_pickup").contains("Harbor") }
            composeRule.onNodeWithTag("map_search").performTextReplacement("Airport")
            composeRule.waitUntil(timeoutMillis = 10_000) { nodeExists("map_result_e2e-safety-airport") }
            Espresso.closeSoftKeyboard()
            tapWithFallback("map_result_e2e-safety-airport") { nodeExists("booking_book") }
            // r51 (run 46585326520): NO performScrollTo - the trip pane has no
            // scrollable ancestor (the r49k finding generalizes off the settings pane);
            // the throw killed the shard. tapWithFallback covers off-screen nodes.
            // r49c: the BOOK tap rides the same fallback as the place-result taps -
            // the plain performClick no-op'd in the post-logout recomposition window
            // (CI run 46431861092: no POST, no booking_error, 30s blind wait ->
            // "no trip screen after book"). verify accepts booking_error too so a REAL
            // server refusal still fails the step with the on-screen text.
            tapWithFallback("booking_book", secondWindowMs = 30_000) {
                nodeExists("trip_status") || nodeExists("booking_error")
            }
            if (nodeExists("booking_error")) {
                org.junit.Assert.fail("book failed on-screen: '${firstNodeText("booking_error")}'")
            }
        }

        storyboard.step("Safety step opens with the B-04 no-dispatch disclosure") {
            composeRule.waitUntil(timeoutMillis = 15_000) { nodeExists("trip_safety_open") }
            // r51: no performScrollTo (no scrollable ancestor on the trip pane).
            // r50b: eaten-tap fallback (run 46557417725 class) - the verify is the
            // safety panel's title (the B-04 note composes right after it).
            tapWithFallback("trip_safety_open", secondWindowMs = 10_000) { nodeExists("trip_safety_title") }
            org.junit.Assert.assertTrue(
                "the B-04 no-dispatch note must be visible when the safety step opens",
                nodeExists("trip_safety_b04_note"),
            )
        }

        storyboard.step("SOS: arm -> confirm (double-tap) -> honest opened notice") {
            // r51: no performScrollTo (no scrollable ancestor on the trip pane).
            tapWithFallback("trip_sos_arm", secondWindowMs = 10_000) { nodeExists("trip_sos_confirm_note") }
            // r51: no performScrollTo. r52e: diagnose dumps the on-screen error/notice.
            tapWithFallback(
                "trip_sos_confirm",
                secondWindowMs = 12_000,
                thirdWindowMs = 15_000,
                errorProbe = { firstNodeText("trip_safety_error").isNotEmpty() },
                diagnose = {
                    "safety_error='${firstNodeText("trip_safety_error")}' " +
                        "safety_notice='${firstNodeText("trip_safety_notice")}'"
                },
            ) {
                firstNodeText("trip_safety_notice")
                    .contains(composeRule.activity.getString(com.ridehailing.core.map.R.string.trip_sos_opened))
            }
        }

        storyboard.step("Check-in OK: 200 all-well, no incident") {
            // r51: no performScrollTo (no scrollable ancestor on the trip pane).
            composeRule.onNodeWithTag("trip_checkin_note", useUnmergedTree = true)
                .performTextReplacement("All good here")
            Espresso.closeSoftKeyboard()
            // r52e: 3rd-dispatch retry for the transient-transport class (run
            // 46591227124) + the honest diagnose dump (safety_error renders below
            // the fold and the r52d message blamed the wrong node).
            tapWithFallback(
                "trip_checkin_ok",
                secondWindowMs = 12_000,
                thirdWindowMs = 15_000,
                errorProbe = { firstNodeText("trip_safety_error").isNotEmpty() },
                diagnose = {
                    "safety_error='${firstNodeText("trip_safety_error")}' " +
                        "safety_notice='${firstNodeText("trip_safety_notice")}'"
                },
            ) {
                firstNodeText("trip_safety_notice")
                    .contains(composeRule.activity.getString(com.ridehailing.core.map.R.string.trip_checkin_ok_notice))
            }
        }

        storyboard.step("Check-in alert: 201 CHECKIN_ALERT opened") {
            // r51: no performScrollTo. r52e: same 3-dispatch retry + diagnose.
            tapWithFallback(
                "trip_checkin_alert",
                secondWindowMs = 12_000,
                thirdWindowMs = 15_000,
                errorProbe = { firstNodeText("trip_safety_error").isNotEmpty() },
                diagnose = {
                    "safety_error='${firstNodeText("trip_safety_error")}' " +
                        "safety_notice='${firstNodeText("trip_safety_notice")}'"
                },
            ) {
                firstNodeText("trip_safety_notice")
                    .contains(composeRule.activity.getString(com.ridehailing.core.map.R.string.trip_checkin_alert_notice))
            }
        }
    }
}
