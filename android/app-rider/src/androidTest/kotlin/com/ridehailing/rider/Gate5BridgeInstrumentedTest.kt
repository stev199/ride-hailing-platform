package com.ridehailing.rider

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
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
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * S5-C GATE 5 emulator cell (the BACKLOG flip): the offline rider loop on a
 * REAL emulator over the REAL mesh stack -
 *
 *   rider app (OfflineRideCard UI, consent-first, REAL Hilt graph)
 *     -> MeshBridgeChannel (BridgeMeshTransport -> adb reverse -> host bridge)
 *     -> FORCED relay hop (the gateway is out of the rider's radio range)
 *     -> gateway node (GatewayRelayService, OPAQUE HTTPS leg)
 *     -> the compose test stack's MeshGatewayService (verify/decrypt -> the
 *        SAME RideService the online path uses)
 *     <- QUOTE (GATEWAY_RELAY wrapper) <- relay <- bridge -> the app parses
 *     -> the rider taps Accept -> QUOTE_ACCEPT over the same 2-hop mesh
 *     <- TRIP_UPDATE -> TripConfirmed in the UI
 *     -> a DIFFERENT assigned driver (registered + admin-promoted) claims,
 *        arrives, starts and completes the trip over the ONLINE path
 *     -> the ride reads COMPLETED; the ride DTO the DRIVER sees carries no
 *        origin/mesh/hop/gateway marker (driver blindness, on the real wire)
 *     -> the admin-only mesh tables recorded BOTH legs bound to the SAME
 *        completed trip, each arriving as its ORIGINAL type (the gateway
 *        forwards opaquely => originChannel mesh:direct, the contract the JVM
 *        proof Gate5BridgeE2ETest + MeshGatewayTest pin); the audit chain
 *        carries mesh_quote_accepted + mesh_key_registered.
 *
 * NOTE on hop bookkeeping: the bridge simulates the RADIO only (range, loss,
 * dedup, flood timing - BridgeMain/MeshBridgeChannel rebroadcast verbatim,
 * no Validator.relay), so hopCount stays at the origin's 0 on this path;
 * relay hop bookkeeping (hopCount/breadcrumbs/hopMac) is the REAL BLE relay
 * pipeline pinned by the GATE 3 scenarios, not by this cell.
 *
 * The JVM twin of every step here is Gate5BridgeE2ETest (backend) +
 * OfflineRideBridgeLoopTest (core-map); this cell proves it on the REAL app:
 * real UI, real DataStores, real codec wiring, adb-reverse transport.
 *
 * Runs ONLY in the e2e-mesh-gate5 CI job (backend :8080 + bridge :7300 both
 * reachable); everywhere else it skips - same semantics as BookingInstrumentedTest.
 */
@RunWith(AndroidJUnit4::class)
class Gate5BridgeInstrumentedTest {
    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule(order = 2)
    val storyboard = StoryboardRule(app = "rider")

    // ---- tiny HTTP helpers (no client deps on-device; JSON via org.json) ----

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
        conn.readTimeout = 10_000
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
        return JSONObject(body).getJSONObject("tokens").getString("accessToken")
    }

    private fun userId(token: String): String {
        val (code, body) = http("GET", "/v1/me", token = token)
        assertTrue("GET /v1/me failed (code=$code)", code == 200)
        return JSONObject(body).getString("id")
    }

    private fun promoteToDriver(adminToken: String, targetUserId: String) {
        val (code, body) = http(
            "PATCH", "/v1/admin/users/$targetUserId",
            """{"role":"DRIVER"}""", token = adminToken,
        )
        assertTrue(
            "admin role->DRIVER failed (code=$code, body=$body)",
            code == 200 || code == 204,
        )
    }

    /** Driver-facing DTOs must not carry origin/mesh markers (blindness, spec Stage 5). */
    private fun assertNoOriginLeakage(stage: String, body: String) {
        val leaky = Regex(
            "\"([a-zA-Z0-9_]*(?:mesh|origin|hop|gateway)[a-zA-Z0-9_]*)\"\\s*:",
            RegexOption.IGNORE_CASE,
        ).findAll(body).map { it.groupValues[1] }.toList()
        assertTrue(
            "$stage: driver-facing DTO carries origin/mesh markers: $leaky",
            leaky.isEmpty(),
        )
    }

    /** The assigned (DIFFERENT-from-gateway) driver takes the trip to COMPLETED. */
    private fun differentDriverCompletes(driverToken: String, riderToken: String, rideId: String): String {
        val duty = http(
            "POST", "/v1/driver/duty",
            """{"online":true,"lat":43.7384,"lon":7.4246}""", token = driverToken,
        )
        assertTrue("duty ON failed (code=${duty.first}, body=${duty.second})", duty.first in 200..299)
        val accept = http("POST", "/v1/rides/$rideId/accept", "{}", token = driverToken)
        assertTrue(
            "driver accept failed (code=${accept.first}, body=${accept.second})",
            accept.first in 200..299,
        )
        assertNoOriginLeakage("driver-accept", accept.second)
        val arrive = http("POST", "/v1/rides/$rideId/arrive", "{}", token = driverToken)
        assertTrue("arrive failed (code=${arrive.first}, body=${arrive.second})", arrive.first in 200..299)
        // P8-5c pickup-PIN gate: the RIDER-side DTO carries the display pin; the
        // driver must present it back at start (the driver DTO never carries it).
        val (rideCode, rideBody) = http("GET", "/v1/rides/$rideId", token = riderToken)
        assertTrue("rider ride read failed (code=$rideCode)", rideCode == 200)
        val pin = JSONObject(rideBody).optString("riderPickupPin", "")
        assertTrue("riderPickupPin missing from the rider DTO", pin.isNotEmpty())
        val start = http("POST", "/v1/rides/$rideId/start", """{"pin":"$pin"}""", token = driverToken)
        assertTrue("start failed (code=${start.first}, body=${start.second})", start.first in 200..299)
        val complete = http("POST", "/v1/rides/$rideId/complete", "{}", token = driverToken)
        assertTrue("complete failed (code=${complete.first}, body=${complete.second})", complete.first in 200..299)
        assertNoOriginLeakage("driver-complete", complete.second)
        return accept.second
    }

    // ---- UI helpers (battle-tested patterns from BookingInstrumentedTest) ----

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

    /** The host bridge must be up AND adb-reversed to the emulator's loopback. */
    private fun bridgeReachable(): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", BRIDGE_PORT), 3_000)
            true
        }
    } catch (_: Exception) {
        false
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
                        placeId = "gate5-harbor", name = "Harbor", lat = 43.7384, lng = 7.4246,
                        source = PLACE_SOURCE_RECENT, lastUsedMs = now,
                    ),
                )
                db.placeDao().upsert(
                    PlaceEntity(
                        placeId = "gate5-airport", name = "Airport", lat = 43.7543, lng = 7.4312,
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

    private fun firstNodeText(tag: String): String =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.config
            ?.getOrNull(SemanticsProperties.Text)
            ?.joinToString("")
            ?: ""

    /**
     * The r49c/r52e tap contract: click, probe for a REACTION (any of [reactTags]
     * appearing on screen), and on silence re-dispatch the OnClick semantics
     * action (what accessibility services do) - the fallback FIRING is itself the
     * proof the injected tap was intercepted. Bounded: 6s per phase.
     */
    private fun tapWithFallback(tag: String, reactTags: List<String>) {
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).performClick()
        val softDeadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < softDeadline) {
            if (reactTags.any { nodeExists(it) }) return
            Thread.sleep(300)
        }
        composeRule.onNodeWithTag(tag, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.OnClick)
        val hardDeadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < hardDeadline) {
            if (reactTags.any { nodeExists(it) }) return
            Thread.sleep(300)
        }
        org.junit.Assert.fail(
            "tap on $tag never reacted (neither the click nor the OnClick fallback); " +
                dumpTags("tap-no-reaction-$tag"),
        )
    }

    private fun dumpTags(prefix: String): String {
        val tags = composeRule.onAllNodes(
            androidx.compose.ui.test.SemanticsMatcher("any-node") { true },
            useUnmergedTree = true,
        )
            .fetchSemanticsNodes()
            .mapNotNull { n ->
                val t = n.config.getOrNull(SemanticsProperties.TestTag) ?: return@mapNotNull null
                "$t=${n.boundsInRoot}"
            }
            .joinToString()
        return "$prefix on-screen tags: ${tags.ifEmpty { "(NONE)" }}"
    }

    private fun searchAndTap(query: String, placeId: String) {
        composeRule.onNodeWithTag("map_search").performTextReplacement(query)
        composeRule.waitUntil(timeoutMillis = 10_000) { nodeExists("map_result_$placeId") }
        Espresso.closeSoftKeyboard()
        try {
            composeRule.onNodeWithTag("map_result_$placeId").performScrollTo()
        } catch (_: Throwable) {
            // No scrollable ancestor - already visible.
        }
        composeRule.onNodeWithTag("map_result_$placeId").assertIsDisplayed()
        composeRule.onNodeWithTag("map_result_$placeId").performClick()
    }

    private fun entryPoint(): com.ridehailing.mesh.android.MeshAccessEntryPoint =
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            composeRule.activity.application,
            com.ridehailing.mesh.android.MeshAccessEntryPoint::class.java,
        )

    @Test
    fun gate5OfflineRiderMeshLoop() {
        storyboard.step("Preconditions: backend stack + host bridge reachable") {
            org.junit.Assume.assumeTrue(
                "backend 10.0.2.2:8080 not reachable - skip (no test stack)",
                backendReachable(),
            )
            org.junit.Assume.assumeTrue(
                "bridge 127.0.0.1:$BRIDGE_PORT not reachable - skip (no host bridge / adb reverse)",
                bridgeReachable(),
            )
        }

        val phone = instrumentedArg("gate5Phone") ?: "+3776${System.currentTimeMillis() / 1000}"
        val password = instrumentedArg("gate5Password") ?: "gate5-e2e-pass-42"
        val driverPhone = instrumentedArg("gate5DriverPhone") ?: "+3777${System.currentTimeMillis() / 1000}"
        val adminPhone = instrumentedArg("e2eAdminPhone") ?: "15550088888"
        val adminPassword = instrumentedArg("e2eAdminPassword") ?: "contract-admin-pass-42"

        storyboard.step("Seed: register rider + driver-2, admin-promote driver-2") {
            seedPlaces()
            val regRider = register(phone, password, "Gate5 Rider")
            val regDriver = register(driverPhone, password, "Gate5 Driver")
            assertTrue(
                "register refused (rider=$regRider driver=$regDriver, 201/409 expected)",
                (regRider == 201 || regRider == 409) && (regDriver == 201 || regDriver == 409),
            )
            val adminToken = loginToken(adminPhone, adminPassword)
            promoteToDriver(adminToken, userId(loginToken(driverPhone, password)))
        }

        storyboard.step("Login via the settings card") {
            composeRule.waitForIdle()
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_account))
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("login_identifier").performTextReplacement(phone)
            composeRule.onNodeWithTag("login_password").performTextReplacement(password)
            Espresso.closeSoftKeyboard()
            try {
                composeRule.onNodeWithTag("login_submit").performScrollTo()
            } catch (_: Throwable) {}
            composeRule.onNodeWithTag("login_submit").assertIsDisplayed()
            composeRule.onNodeWithTag("login_submit").performClick()
            var reacted = false
            val softDeadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < softDeadline) {
                if (nodeExists("login_busy") || nodeExists("login_error") || nodeExists("session_info")) {
                    reacted = true
                    break
                }
                Thread.sleep(300)
            }
            if (!reacted) {
                composeRule.onNodeWithTag("login_submit", useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.OnClick)
            }
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                if (nodeExists("session_info")) break
                if (nodeExists("login_error")) {
                    org.junit.Assert.fail("login failed on-screen: '${firstNodeText("login_error")}'")
                }
                Thread.sleep(500)
            }
            assertTrue("no session card 20s after login; " + dumpTags("login-timeout"), nodeExists("session_info"))
        }

        storyboard.step("Mesh consent ON (the REAL settings toggle)") {
            // The settings pane is scrollable (M-4d fix); the mesh card sits below the fold.
            composeRule.onNodeWithTag("settings_pane_scroll")
                .performScrollToNode(hasTestTag("mesh_toggle_rider_use"))
            composeRule.onNodeWithTag("mesh_toggle_rider_use").performClick()
            composeRule.waitForIdle()
            // T19 (run 47250970577): the settings toggle persists via the app's own
            // coroutine scope - reading .first() immediately races the fire-and-forget
            // write (green in runs 1-3, red in run 4). The MeshRevocationRecovery
            // deadline poll is the established pattern; use it here too.
            var consent = runBlocking { entryPoint().consentStore().consent.first() }
            val dl = System.currentTimeMillis() + 5_000
            while (!consent.riderUseOfflineNetwork && System.currentTimeMillis() < dl) {
                Thread.sleep(100)
                consent = runBlocking { entryPoint().consentStore().consent.first() }
            }
            assertTrue(
                "consent toggle did not land in the REAL DataStore within 5s " +
                    "(riderUseOfflineNetwork=${consent.riderUseOfflineNetwork}, driverAcceptOfflineRiders=${consent.driverAcceptOfflineRiders})",
                consent.riderUseOfflineNetwork,
            )
        }

        storyboard.step("Activate the bridge channel (the simulated transport switch)") {
            // The REAL MeshBridgeChannel starts its flood node against the host
            // bridge - the same transport the gateway-driver app embeds on real
            // radios (BridgeMeshTransport), radio simulated per the X-06 boundary.
            // The nodeId MUST match the bridge's --nodes rider entry (the engine
            // delivers only to nodes it can place).
            val riderNode = instrumentedArg("gate5RiderNode") ?: "rider-gate5"
            entryPoint().meshBridgeChannel().activate("127.0.0.1", BRIDGE_PORT, nodeId = riderNode)
            assertTrue("bridge channel did not activate", entryPoint().meshBridgeChannel().active)
        }

        storyboard.step("Back to the map, assign pickup + dropoff -> estimate") {
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.core_nav_ride))
                .performClick()
            composeRule.waitForIdle()
            searchAndTap("Harbor", "gate5-harbor")
            composeRule.waitUntil(timeoutMillis = 10_000) {
                nodeExists("mesh_ride_request") || nodeExists("mesh_beacon_count")
            }
            searchAndTap("Airport", "gate5-airport")
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                // The offline card's request button is enabled exactly when the
                // on-device estimate is ready (enabled = EstimateReady).
                val btn = composeRule.onAllNodesWithTag("mesh_ride_request", useUnmergedTree = true)
                    .fetchSemanticsNodes().firstOrNull()
                if (btn != null && btn.config.getOrNull(SemanticsProperties.Disabled) == null) break
                Thread.sleep(500)
            }
            assertTrue(
                "offline estimate never became ready (no enabled request button); " + dumpTags("estimate-timeout"),
                composeRule.onAllNodesWithTag("mesh_ride_request", useUnmergedTree = true)
                    .fetchSemanticsNodes().firstOrNull()
                    ?.config?.getOrNull(SemanticsProperties.Disabled) == null,
            )
        }

        storyboard.step("Request over the 2-hop mesh -> the QUOTE renders") {
            // The r49c/r52e lesson: a plain performClick on a hot-recomposed node can
            // no-op silently (zero state change, zero wire) - tapWithFallback probes
            // for the REACTION (the timeline leaving EstimateReady) and re-dispatches
            // the OnClick semantics action when nothing reacts.
            tapWithFallback(
                tag = "mesh_ride_request",
                reactTags = listOf("mesh_ride_pending", "mesh_ride_failed", "mesh_quote_countdown", "mesh_ride_expired"),
            )
            // The quote floods back through relay -> bridge -> the app: the countdown
            // tag renders when QuoteReady parsed under the device sealing key; the
            // expired tag means the quote ARRIVED but the DEVICE clock already sees
            // the window over (emulator clock skew vs the backend - the job syncs
            // the clock before this run; a persistent expiry here names the skew).
            val deadline = System.currentTimeMillis() + 25_000
            while (System.currentTimeMillis() < deadline) {
                if (nodeExists("mesh_quote_countdown") || nodeExists("mesh_ride_expired")) break
                if (nodeExists("mesh_ride_failed")) {
                    org.junit.Assert.fail(
                        "mesh request failed on-screen: '${firstNodeText("mesh_ride_failed")}'; " +
                            dumpTags("quote-failed"),
                    )
                }
                Thread.sleep(500)
            }
            assertTrue(
                "no quote 25s after the mesh request; " + dumpTags("quote-timeout"),
                nodeExists("mesh_quote_countdown") || nodeExists("mesh_ride_expired"),
            )
            assertTrue(
                "the quote arrived but the DEVICE clock already expired its window - " +
                    "emulator/backend clock skew (the job syncs the clock; adb root failed or the drift is live): " +
                    "device now=${System.currentTimeMillis()} (${java.util.Date(System.currentTimeMillis())}); " +
                    dumpTags("quote-expired"),
                nodeExists("mesh_quote_countdown"),
            )
        }

        storyboard.step("Accept over the mesh -> TripConfirmed renders") {
            // Same no-op-tap defense as the request step: probe for the accepting /
            // confirmed / failed transition before trusting the tap.
            tapWithFallback(
                tag = "mesh_ride_accept",
                reactTags = listOf("mesh_ride_accepting", "mesh_ride_confirmed", "mesh_ride_failed"),
            )
            val deadline = System.currentTimeMillis() + 25_000
            while (System.currentTimeMillis() < deadline) {
                if (nodeExists("mesh_ride_confirmed")) break
                if (nodeExists("mesh_ride_failed")) {
                    org.junit.Assert.fail(
                        "mesh accept failed on-screen: '${firstNodeText("mesh_ride_failed")}'; " +
                            dumpTags("accept-failed"),
                    )
                }
                Thread.sleep(500)
            }
            assertTrue(
                "no trip confirmation 25s after the accept; " + dumpTags("confirm-timeout"),
                nodeExists("mesh_ride_confirmed"),
            )
        }

        var rideId = ""
        var driverAcceptBody = ""
        storyboard.step("A DIFFERENT assigned driver completes the trip (online path)") {
            val riderToken = loginToken(phone, password)
            val (hcode, hbody) = http("GET", "/v1/rides/history", token = riderToken)
            assertTrue("rider history failed (code=$hcode, body=$hbody)", hcode == 200)
            rideId = JSONObject(hbody).getJSONArray("rides").getJSONObject(0).getString("id")
            // Driver blindness on the rider's own DTO (the JVM proof's scan, on the wire).
            assertNoOriginLeakage("rider-history", hbody)
            val driverToken = loginToken(driverPhone, password)
            driverAcceptBody = differentDriverCompletes(driverToken, riderToken, rideId)
        }

        storyboard.step("Assertions: COMPLETED + blindness + admin mesh tables + audit") {
            val adminToken = loginToken(adminPhone, adminPassword)
            val riderToken = loginToken(phone, password)

            val (rcode, rbody) = http("GET", "/v1/rides/$rideId", token = riderToken)
            assertTrue("ride read failed (code=$rcode)", rcode == 200)
            assertEquals(
                "the mesh-origin trip must read COMPLETED after the assigned driver finishes",
                "COMPLETED", JSONObject(rbody).getString("status"),
            )
            assertNoOriginLeakage("ride-read", rbody)
            assertNoOriginLeakage("driver-accept-dto", driverAcceptBody)

            val (mcode, mbody) = http("GET", "/v1/admin/mesh/gateway-calls?limit=50", token = adminToken)
            assertTrue("admin gateway-calls failed (code=$mcode, body=$mbody)", mcode == 200)
            val rows = JSONObject(mbody).getJSONArray("items")
            assertTrue("both mesh legs must be recorded (got $rows rows)", rows.length() >= 2)
            var sawDirect = false
            var allLegsBoundToTrip = true
            for (r in 0 until rows.length()) {
                val row = rows.getJSONObject(r)
                // originChannel contract (MeshGatewayTest + the JVM proof): the
                // gateway forwards request-direction envelopes OPAQUELY (original
                // types RIDE_REQUEST / QUOTE_ACCEPT), so the backend records
                // mesh:direct. mesh:gateway_relay marks a GATEWAY_RELAY-wrapped
                // ARRIVAL - the response direction (gateway -> mesh), which never
                // re-enters POST /v1/mesh/gateway in this topology.
                if (row.getString("originChannel") == "mesh:direct") sawDirect = true
                if (row.getString("rideId") != rideId) allLegsBoundToTrip = false
            }
            val channels = (0 until rows.length()).map { rows.getJSONObject(it).getString("originChannel") }
            assertTrue("no mesh:direct leg recorded (channels=$channels)", sawDirect)
            assertTrue("a mesh leg is not bound to the completed trip $rideId", allLegsBoundToTrip)

            val (acode, abody) = http("GET", "/v1/admin/audit?limit=100", token = adminToken)
            assertTrue("admin audit failed (code=$acode)", acode == 200)
            assertTrue("mesh_quote_accepted missing from the audit chain", abody.contains("mesh_quote_accepted"))
            assertTrue("mesh_key_registered missing from the audit chain", abody.contains("mesh_key_registered"))
        }

        storyboard.step("Teardown: bridge channel back off (the HTTPS leg is the default)") {
            entryPoint().meshBridgeChannel().deactivate()
            assertFalse("bridge channel still active after teardown", entryPoint().meshBridgeChannel().active)
        }
    }

    private fun assertFalse(message: String, value: Boolean) {
        org.junit.Assert.assertTrue(message, !value)
    }

    private fun assertTrue(message: String, value: Boolean) {
        org.junit.Assert.assertTrue(message, value)
    }

    private fun instrumentedArg(key: String): String? =
        androidx.test.platform.app.InstrumentationRegistry.getArguments().getString(key)

    private companion object {
        /** The host sim bridge port the CI job adb-reverses (BridgeMain --port). */
        const val BRIDGE_PORT = 7300
    }
}
