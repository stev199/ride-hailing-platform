package com.ridehailing.rider

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ridehailing.core.ui.R
import com.ridehailing.mesh.android.MeshConsent
import com.ridehailing.test.storyboard.StoryboardRule
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * B-3 RE-ENABLE PATH (BLOCKERS.md round-78 design, landed r87): the parked
 * permission-revocation cell REWRITTEN as a RECOVERY cell.
 *
 * The round-78 root cause stands: the PLATFORM force-stops the app-under-test
 * when its runtime permissions are revoked ("Killing ... permissions revoked")
 * - the app does NOT survive a mid-session revocation BY DESIGN, so the old
 * cell's premise ("the app survives the revocation") contradicted the platform
 * model and the pm-revoke cycle kept aborting the shared gradle shard with
 * "Process crashed" run-abort semantics.
 *
 * The recovery design splits the contracts into two cells that each run in
 * their OWN am-instrument invocation (the dedicated nightly lane runs
 * inv 1 -> HOST-SIDE `pm revoke` -> inv 2; the revoke lands BETWEEN
 * invocations, so no shared shard can be poisoned by the expected kill):
 *
 * - [consentOn_appHealthy]: consent ON via the REAL toggle + DataStore
 *   read-back + the app fully interactive. Reports OK BEFORE the revoke.
 * - [relaunchAfterRevoke_consentSurvived_appRecovers]: runs AFTER the host
 *   revoked POST_NOTIFICATIONS (asserted as a precondition - the kill context
 *   is real). The fresh relaunch must come up RESUMED with the consent choice
 *   SURVIVED in the REAL DataStore and the consent surface fully rendered -
 *   the crash-immunity contracts the JVM tier pins (consent-first gates,
 *   MeshStateStore/SnapshotCodec persistence) proven across a REAL platform
 *   process death.
 *
 * LANE-ONLY (r88): BOTH cells assume the `revocationLane` instrumentation
 * arg that ONLY the nightly recovery lane passes. In a shared gradle shard
 * (android-ui-rider runs the full suite) the assumption fails and the runner
 * records the cells as IGNORED - an honest skip that cannot poison the shard
 * (cell 1 must not leave consent ON for the defaults-OFF assertions of the
 * consent cells; cell 2's revoked precondition is false in a shared shard).
 */
@RunWith(AndroidJUnit4::class)
class MeshRevocationRecoveryInstrumentedTest {
    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule(order = 2)
    val storyboard = StoryboardRule(app = "rider")

    /** Access the REAL app-scoped mesh singletons (same graph the cards use). */
    private fun entryPoint(): com.ridehailing.mesh.android.MeshAccessEntryPoint =
        EntryPointAccessors.fromApplication(
            composeRule.activity.application,
            com.ridehailing.mesh.android.MeshAccessEntryPoint::class.java,
        )

    private fun consent(): MeshConsent = runBlocking { entryPoint().consentStore().consent.first() }

    /** Settings-tab tap with the eaten-tap retry (round-18 pattern, 3 bounded attempts). */
    private fun openSettings() {
        val activity = composeRule.activity
        var there = false
        for (attempt in 1..3) {
            composeRule.onNodeWithText(activity.getString(R.string.core_nav_settings))
                .performClick()
            composeRule.waitForIdle()
            there = composeRule.onAllNodesWithTag("mesh_toggle_rider_use")
                .fetchSemanticsNodes().isNotEmpty()
            if (there) break
        }
        check(there) { "settings tab never showed the mesh consent card" }
        // The settings pane is a scrollable Column (M-4d fix): the mesh cards sit
        // BELOW the fold on the emulator - bring the toggle on-screen.
        composeRule.onNodeWithTag("settings_pane_scroll").performScrollToNode(hasTestTag("mesh_toggle_rider_use"))
        composeRule.waitForIdle()
    }

    /** Toggle the rider mesh consent ON through the REAL UI toggle. */
    private fun toggleConsentOn() {
        composeRule.onNodeWithTag("mesh_toggle_rider_use").performClick()
        composeRule.waitForIdle()
        val deadline = System.currentTimeMillis() + 5_000
        while (!consent().riderUseOfflineNetwork && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        org.junit.Assert.assertTrue(
            "consent toggle did not land in the REAL DataStore",
            consent().riderUseOfflineNetwork,
        )
    }

    /**
     * Lane-only guard (see the class KDoc): a shared gradle shard never passes
     * `revocationLane`, so both cells assume-fail there and the runner records
     * them as ignored - never a vacuous pass, never state pollution.
     */
    private fun assumeLaneOnly() {
        org.junit.Assume.assumeTrue(
            "B-3 recovery cells are lane-only (nightly mesh-revocation-recovery)",
            InstrumentationRegistry.getArguments().getString("revocationLane") == "true",
        )
    }

    /**
     * Invocation 1 (runs BEFORE the host-side revoke): the app toggles consent
     * ON and stays fully healthy. The choice persists in the REAL DataStore -
     * what the second invocation checks across the platform process death.
     */
    @Test
    fun consentOn_appHealthy() {
        assumeLaneOnly()
        storyboard.step("Settings tab shows the rider mesh consent card") {
            openSettings()
            composeRule.onNodeWithTag("mesh_toggle_rider_use").assertIsDisplayed()
        }
        storyboard.step("Toggle ON - the write lands in the REAL DataStore") {
            toggleConsentOn()
        }
        storyboard.step("The app is healthy: the diagnostics card still renders") {
            composeRule.onNodeWithTag("settings_pane_scroll")
                .performScrollToNode(hasTestTag("mesh_health_badge"))
            composeRule.onNodeWithTag("mesh_health_badge").assertIsDisplayed()
        }
    }

    /**
     * Invocation 2 (runs AFTER the host-side revoke): the platform may have
     * killed the previous process BY DESIGN - the fresh relaunch must recover.
     */
    @Test
    fun relaunchAfterRevoke_consentSurvived_appRecovers() {
        assumeLaneOnly()
        storyboard.step("Precondition: POST_NOTIFICATIONS is REVOKED (the kill context is real)") {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val granted = target.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            org.junit.Assert.assertFalse(
                "the lane must run this cell AFTER pm revoked POST_NOTIFICATIONS",
                granted,
            )
        }
        storyboard.step("The app relaunches RESUMED (no crash loop after the platform kill)") {
            // The compose rule launched MainActivity fresh for this invocation -
            // reaching the activity at all IS the recovery assertion's first half.
            composeRule.waitForIdle()
            org.junit.Assert.assertNotNull("activity resumed", composeRule.activity)
        }
        storyboard.step("The consent choice SURVIVED the process death in the REAL DataStore") {
            org.junit.Assert.assertTrue(
                "consent did not survive the platform process death",
                consent().riderUseOfflineNetwork,
            )
        }
        storyboard.step("The consent surface renders interactive with the permission revoked") {
            openSettings()
            composeRule.onNodeWithTag("mesh_toggle_rider_use").assertIsOn()
            composeRule.onNodeWithTag("settings_pane_scroll")
                .performScrollToNode(hasTestTag("mesh_health_badge"))
            composeRule.onNodeWithTag("mesh_health_badge").assertIsDisplayed()
        }
    }
}
