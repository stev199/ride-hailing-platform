package com.ridehailing.driver

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridehailing.core.map.R as MapR
import com.ridehailing.core.ui.R
import com.ridehailing.mesh.android.ConsentStore
import com.ridehailing.mesh.android.MeshConsent
import com.ridehailing.test.storyboard.StoryboardRule
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * M-4d GATE 4 emulator cells (mesh Stage 4, driver side): the driver consent
 * card renders ALL THREE controls ("Accept offline riders", "Relay for other
 * riders", the relay-only-while-charging gate) with consent-first defaults OFF,
 * and the relay + charging-gate pair round-trips through the REAL DataStore.
 * The aggregate diagnostics card is shared with the rider app - asserted here
 * so the driver screenshot evidence exists too (VISIBILITY_SPEC).
 */
@RunWith(AndroidJUnit4::class)
class MeshConsentInstrumentedTest {
    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule(order = 2)
    val storyboard = StoryboardRule(app = "driver")

    private fun consent(): MeshConsent = runBlocking {
        EntryPointAccessors.fromApplication(
            composeRule.activity.application,
            com.ridehailing.mesh.android.MeshAccessEntryPoint::class.java,
        ).consentStore().consent.first()
    }

    private fun openSettings() {
        val activity = composeRule.activity
        var there = false
        for (attempt in 1..3) {
            composeRule.onNodeWithText(activity.getString(R.string.core_nav_account))
                .performClick()
            composeRule.waitForIdle()
            there = composeRule.onAllNodesWithTag("mesh_toggle_driver_accept")
                .fetchSemanticsNodes().isNotEmpty()
            if (there) break
        }
        check(there) { "settings tab never showed the driver mesh consent card" }
        // Scrollable pane (M-4d fix): the driver consent card sits BELOW the fold.
        // Audit 47433759760: performScrollToNode pins the TARGET at the bottom edge
        // of the scrollport - the toggle's center then sits below the 616dp display
        // and touch injection fails / assertIsDisplayed is false. Scroll to the LAST
        // toggle instead: accept + relay end up ABOVE it, charging is fully visible.
        composeRule.onNodeWithTag("settings_pane_scroll").performScrollToNode(hasTestTag("mesh_toggle_relay_charging"))
        composeRule.waitForIdle()
    }

    /**
     * r97b (nightly (30,en,light) + (30,fr,light)/(30,ar,dark) flake, named verbatim:
     * "Failed to assert the following: (ToggleableState = 'On')" right after
     * performClick+waitForIdle): the tap-to-recomposition write races the semantics
     * settle on a 2-core emulator - wait BOUNDED for the toggle's state, then the
     * honest assert still fails if the state never comes (the r91 bounded-waitUntil
     * pattern, one layer deeper: the tap itself).
     */
    private fun toggleAndWait(tag: String, expectOn: Boolean) {
        // The row's clickable lives on the inner material3 Switch - a touch at the
        // ROW center hits nothing. Invoke the merged OnClick action instead (the
        // switch exposes it to the tagged row node).
        composeRule.onNodeWithTag(tag).performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.OnClick,
        )
        val expected = if (expectOn) ToggleableState.On else ToggleableState.Off
        composeRule.waitUntil(timeoutMillis = 8_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
                .any { it.config.getOrNull(SemanticsProperties.ToggleableState) == expected }
        }
    }

    @Test
    fun driverConsentCard_threeToggles_consentFirstDefaults_andRoundTrip() {
        storyboard.step("Driver consent card shows accept + relay + charging gate") {
            openSettings()
            composeRule.onNodeWithTag("settings_pane_scroll").performScrollToNode(
                hasTestTag("mesh_toggle_relay_charging"),
            )
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("mesh_toggle_driver_accept").assertIsDisplayed()
            composeRule.onNodeWithTag("mesh_toggle_driver_relay").assertIsDisplayed()
            composeRule.onNodeWithTag("mesh_toggle_relay_charging").assertIsDisplayed()
        }
        storyboard.step("Consent-first: all three start OFF") {
            composeRule.waitForIdle()
            val c = consent()
            org.junit.Assert.assertFalse(c.driverAcceptOfflineRiders)
            org.junit.Assert.assertFalse(c.driverRelayForOthers)
            org.junit.Assert.assertFalse(c.relayOnlyWhileCharging)
            composeRule.onNodeWithTag("mesh_toggle_driver_accept").assertIsOff()
            composeRule.onNodeWithTag("mesh_toggle_driver_relay").assertIsOff()
        }
        storyboard.step("Relay ON + charging gate ON - both persist in the DataStore") {
            toggleAndWait("mesh_toggle_driver_relay", expectOn = true)
            toggleAndWait("mesh_toggle_relay_charging", expectOn = true)
            composeRule.onNodeWithTag("mesh_toggle_driver_relay").assertIsOn()
            composeRule.onNodeWithTag("mesh_toggle_relay_charging").assertIsOn()
            val deadline = System.currentTimeMillis() + 5_000
            var c = consent()
            while ((!c.driverRelayForOthers || !c.relayOnlyWhileCharging) && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
                c = consent()
            }
            org.junit.Assert.assertTrue(c.driverRelayForOthers)
            org.junit.Assert.assertTrue(c.relayOnlyWhileCharging)
        }
        storyboard.step("Relay cap honesty line shows the default cap") {
            // Phone-fix: the cap line sits at the BOTTOM of the board-10 consent card
            // (below the diagram + three toggles) - scroll it into view first, exactly
            // like the toggles in openSettings.
            // The cap line sits BELOW the toggles - scrolling to the last toggle
            // leaves it under the display edge. Scroll the line itself into view.
            composeRule.onNodeWithTag("settings_pane_scroll").performScrollToNode(
                hasText(composeRule.activity.getString(MapR.string.mesh_relay_cap, ConsentStore.DEFAULT_RELAY_DAILY_CAP)),
            )
            composeRule.waitForIdle()
            composeRule.onNodeWithText(
                composeRule.activity.getString(MapR.string.mesh_relay_cap, ConsentStore.DEFAULT_RELAY_DAILY_CAP),
            ).assertIsDisplayed()
        }
        storyboard.step("Restore consent-first defaults") {
            toggleAndWait("mesh_toggle_driver_relay", expectOn = false)
            toggleAndWait("mesh_toggle_relay_charging", expectOn = false)
            val deadline = System.currentTimeMillis() + 5_000
            var c = consent()
            while ((c.driverRelayForOthers || c.relayOnlyWhileCharging) && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
                c = consent()
            }
            org.junit.Assert.assertFalse(c.driverRelayForOthers)
            org.junit.Assert.assertFalse(c.relayOnlyWhileCharging)
        }
    }

    @Test
    fun diagnosticsCard_onDriverSettings_showsOfflineBadge() {
        storyboard.step("Driver diagnostics card + offline badge") {
            openSettings()
            composeRule.onNodeWithTag("settings_pane_scroll").performScrollToNode(hasTestTag("mesh_health_badge"))
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("mesh_health_badge").assertIsDisplayed()
            composeRule.onNodeWithText(composeRule.activity.getString(MapR.string.mesh_diag_health_offline))
                .assertIsDisplayed()
        }
    }
}
