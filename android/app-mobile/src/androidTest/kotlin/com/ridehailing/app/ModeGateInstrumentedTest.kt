package com.ridehailing.app

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridehailing.core.ui.R
import com.ridehailing.test.storyboard.StoryboardRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unified phone app smoke (one APK, two modes): the mode gate routes into the rider
 * shell, the Account switch flips to the driver shell and back. State note: the chosen
 * mode persists in DataStore - on a fresh emulator the gate shows; when an earlier
 * class already picked one, the test asserts the shell directly (both paths end at
 * "rider shell visible", so the test is deterministic either way).
 */
@RunWith(AndroidJUnit4::class)
class ModeGateInstrumentedTest {
    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    // Outermost (order 2): begin runs before the compose-rule activity launch (same
    // contract as the rider/driver launch suites).
    @get:Rule(order = 2)
    val storyboard = StoryboardRule(app = "mobile")

    private fun tagExists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()

    /**
     * Board-01 login-first entry: if the app opens on the login gate, sign in through
     * it (seeded demo rider +377 70 00 00 02 + the dev-inbox code the demo backend
     * exposes on the test profile). A stored session skips straight to the shell.
     */
    private fun signInThroughGate() {
        val deadline = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < deadline) {
            if (tagExists("map_search") || tagExists("duty_state")) return
            if (tagExists("gate_phone")) {
                try {
                    composeRule.onNodeWithTag("gate_phone").performTextInput("70000002")
                } catch (_: Throwable) {
                }
                try {
                    composeRule.onNodeWithTag("gate_continue").performClick()
                } catch (_: Throwable) {
                }
                // CODE stage: the demo-fill button appears once the dev inbox answers;
                // tapping it fills the 6-digit code, then verify signs in.
                val dl = System.currentTimeMillis() + 12_000
                while (System.currentTimeMillis() < dl && !tagExists("gate_demo_code")) {
                    Thread.sleep(300)
                }
                try {
                    composeRule.onNodeWithTag("gate_demo_code").performClick()
                } catch (_: Throwable) {
                }
                try {
                    composeRule.onNodeWithTag("gate_verify").performClick()
                } catch (_: Throwable) {
                }
                Thread.sleep(500)
                return
            }
            Thread.sleep(300)
        }
    }

    /**
     * Poll until the rider shell is up. Three possible start states (audit
     * 47489343374: `adb install -r` keeps app data across runs, so the class can
     * open on ANY of them): the mode gate (fresh data), the rider shell directly
     * (rider persisted), or the DRIVER shell (driver persisted by an earlier
     * run's flip - neither the gate nor map_search exists there). The login gate
     * (board-01, the new entry) signs in first when it shows.
     */
    private fun ensureRiderShell() {
        signInThroughGate()
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            if (tagExists("map_search")) return
            if (tagExists("gate_mode_rider")) {
                try {
                    composeRule.onNodeWithTag("gate_mode_rider", useUnmergedTree = true)
                        .performClick()
                } catch (_: Throwable) {
                }
                Thread.sleep(500)
                continue
            }
            if (tagExists("duty_state")) {
                flipToRiderFromDriverShell()
            }
            Thread.sleep(300)
        }
    }

    /** Driver shell -> settings -> switch row -> rider shell home. */
    private fun flipToRiderFromDriverShell() {
        try {
            composeRule.onNodeWithTag("tab_settings").performClick()
        } catch (_: Throwable) {
            try {
                composeRule.onNodeWithTag("tab_settings")
                    .performSemanticsAction(SemanticsActions.OnClick)
            } catch (_: Throwable) {
            }
        }
        val dl = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < dl && !tagExists("account_switch_mode")) {
            Thread.sleep(300)
        }
        try {
            composeRule.onNodeWithTag("account_switch_mode", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.OnClick)
        } catch (_: Throwable) {
            try {
                composeRule.onNodeWithTag("account_switch_mode", useUnmergedTree = true)
                    .performClick()
            } catch (_: Throwable) {
            }
        }
        // The flip preserves the settings route - go home so map_search composes.
        val dl2 = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < dl2 && !tagExists("map_search")) {
            if (!tagExists("duty_state")) {
                try {
                    composeRule.onNodeWithTag("tab_home").performClick()
                } catch (_: Throwable) {
                    try {
                        composeRule.onNodeWithTag("tab_home")
                            .performSemanticsAction(SemanticsActions.OnClick)
                    } catch (_: Throwable) {
                    }
                }
            }
            Thread.sleep(300)
        }
    }

    @Test
    fun shellBoots_afterModeChosen() {
        storyboard.step("Mode gate routes into the rider shell") {
            composeRule.waitForIdle()
            // Gate / rider shell / persisted driver shell - all three handled.
            ensureRiderShell()
            composeRule.onNodeWithTag("map_search", useUnmergedTree = true).assertExists(
                "rider shell (map search) must be visible after the mode is chosen",
            )
        }
    }

    @Test
    fun switchMode_roundTrip_riderToDriverAndBack() {
        val activity = composeRule.activity
        storyboard.step("Account switch flips the shell to the driver mode") {
            // Audit 47486795016 dump: this class's SECOND activity instance can open
            // on the MODE GATE (modePref null until the store emits / data cleared) -
            // every tap then lands on nothing. Ensure the rider shell first.
            ensureRiderShell()
            // Audit 47438039436 line 73: the bar tap fails touch injection on the
            // audit display. Semantics OnClick first, proven text tap as fallback,
            // marker poll decides (same pattern as DriverLaunch).
            try {
                composeRule.onNodeWithTag("tab_settings")
                    .performSemanticsAction(
                        androidx.compose.ui.semantics.SemanticsActions.OnClick,
                    )
            } catch (_: Throwable) {
            }
            try {
                composeRule.onNodeWithText(activity.getString(R.string.core_nav_account))
                    .performClick()
            } catch (_: Throwable) {
            }
            composeRule.waitForIdle()
            var switched = false
            val dl = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < dl) {
                if (tagExists("account_switch_mode")) {
                    switched = true
                    break
                }
                Thread.sleep(300)
            }
            if (!switched) {
                // Run 47455894244: this UNWRAPPED semantics retry was the uncaught
                // "Failed to perform OnClick action". The bar label text tap is the
                // path MeshConsent proves works - use it, guarded.
                try {
                    composeRule.waitForIdle()
                    composeRule.onNodeWithText(activity.getString(R.string.core_nav_account))
                        .performClick()
                } catch (_: Throwable) {
                }
            }
            // Audit 47458214822: the mobile shell's settings pane has NO
            // settings_pane_scroll tag (that is the rider pane) - the scroll threw
            // "could not find any node". The mode-switch section is the FIRST card
            // in the mobile settings pane, so no scroll is needed at all.
            composeRule.waitForIdle()
            // Audit 47441957253: the OnClick action itself can fail when the mode
            // flip recreates the shell mid-action - fall back to a touch click.
            try {
                composeRule.onNodeWithTag("account_switch_mode", useUnmergedTree = true)
                    .performSemanticsAction(
                        androidx.compose.ui.semantics.SemanticsActions.OnClick,
                    )
            } catch (_: Throwable) {
                try {
                    composeRule.onNodeWithTag("account_switch_mode", useUnmergedTree = true)
                        .performClick()
                } catch (_: Throwable) {
                }
            }
            composeRule.waitForIdle()
            // Audit 47462903656: the mode flip keeps the CURRENT nav route - the
            // shell lands back on the SETTINGS tab, where the duty card (home) is
            // not composed. Go home first, then wait for the duty card.
            try {
                composeRule.onNodeWithTag("tab_home", useUnmergedTree = true)
                    .performSemanticsAction(
                        androidx.compose.ui.semantics.SemanticsActions.OnClick,
                    )
            } catch (_: Throwable) {
                try {
                    composeRule.onNodeWithTag("tab_home", useUnmergedTree = true)
                        .performClick()
                } catch (_: Throwable) {
                }
            }
            composeRule.waitForIdle()
            // Driver shell: the duty card replaces the rider booking sheet.
            val shown = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < shown && !tagExists("duty_state")) {
                Thread.sleep(300)
            }
            if (!tagExists("duty_state")) {
                // 47464501300: dump the shell after the flip + tab_home tap.
                val onScreen = composeRule.onAllNodes(
                    androidx.compose.ui.test.SemanticsMatcher("any-node") { true },
                ).fetchSemanticsNodes()
                    .take(40)
                    .joinToString(" || ") { it.config.toString() }
                assert(false) {
                    "driver shell (duty card) must be visible after switching modes; " +
                        "on-screen configs: [$onScreen]"
                }
            }
            composeRule.onNodeWithTag("duty_state", useUnmergedTree = true).assertExists(
                "driver shell (duty card) must be visible after switching modes",
            )
            composeRule.onNodeWithText(activity.getString(R.string.core_nav_drive))
                .assertExists("the bottom bar label must read Drive in the driver shell")
        }
        storyboard.step("...and back to the rider mode") {
            // No settings_pane_scroll scrollTo here either - the mobile pane has
            // no such tag (audit 47458214822).
            composeRule.waitForIdle()
            try {
                composeRule.onNodeWithTag("account_switch_mode", useUnmergedTree = true)
                    .performSemanticsAction(
                        androidx.compose.ui.semantics.SemanticsActions.OnClick,
                    )
            } catch (_: Throwable) {
                try {
                    composeRule.onNodeWithTag("account_switch_mode", useUnmergedTree = true)
                        .performClick()
                } catch (_: Throwable) {
                }
            }
            // Back on the rider shell - same route-preservation fix: go home.
            try {
                composeRule.onNodeWithTag("tab_home", useUnmergedTree = true)
                    .performSemanticsAction(
                        androidx.compose.ui.semantics.SemanticsActions.OnClick,
                    )
            } catch (_: Throwable) {
                try {
                    composeRule.onNodeWithTag("tab_home", useUnmergedTree = true)
                        .performClick()
                } catch (_: Throwable) {
                }
            }
            composeRule.waitForIdle()
            // Same gate guard: a flip-triggered activity restart can land on the gate.
            ensureRiderShell()
            composeRule.onNodeWithTag("map_search", useUnmergedTree = true).assertExists(
                "rider shell must be visible after switching back",
            )
        }
    }
}
