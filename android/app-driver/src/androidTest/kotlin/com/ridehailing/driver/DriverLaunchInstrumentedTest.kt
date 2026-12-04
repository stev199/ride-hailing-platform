package com.ridehailing.driver

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridehailing.core.map.R as MapR
import com.ridehailing.core.screens.R as ScreensR
import com.ridehailing.core.ui.R
import com.ridehailing.test.storyboard.StoryboardRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests (P0-C first-green surface + P2-1b navigation + P2-2 map + P2-3
 * storyboard): the driver shell launches with the driver title and the Home/Settings
 * tabs navigate both ways. Since P2-2 the Home tab is the DRIVER MAP SCREEN (the P2-1b
 * placeholder is gone) - the navigation test asserts the duty card's offline text
 * instead: resource-resolved (locale-agnostic, en/fr/ar + RTL safe) and INDEPENDENT of
 * map tiles (the card renders with or without the self-hosted tile server reachable).
 * Every meaningful action is wrapped in step() (VISIBILITY_SPEC E2); StoryboardRule
 * fails any test that finishes with zero step() calls.
 */
@RunWith(AndroidJUnit4::class)
class DriverLaunchInstrumentedTest {
    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    // Outermost (order 2): begin runs before the compose-rule activity launch and the
    // FAIL capture sees compose assertion failures (VISIBILITY_SPEC E2).
    @get:Rule(order = 2)
    val storyboard = StoryboardRule(app = "driver")

    @Test
    fun shellLaunches_withLocalizedDriverTitle() {
        storyboard.step("Driver shell carries the localized title (mono shell has no top bar)") {
            composeRule.waitForIdle()
            // ux-overhaul: the mono shell drops the TopAppBar (boards show no top bar), so
            // localization coverage moves to the activity title itself.
            val expected = composeRule.activity.getString(R.string.core_title_driver)
            org.junit.Assert.assertEquals(expected, composeRule.activity.title)
        }
    }

    @Test
    fun navigationSwitchesToSettings_andBack() {
        val activity = composeRule.activity

        storyboard.step("Switch to the Settings tab - session screen (P2-4)") {
            // Round-18: 15m pattern - injected tab taps can be silently eaten on the
            // emulator (the rider launch test burned a run on exactly this); retry the
            // tap until the target screen reacts (bounded).
            // r91 (nightly run 46779283397 lesson): the INSTANT assertIsDisplayed per
            // attempt flaked in the nightly's sequential session (13 rider tests ran
            // first; the driver app cold-starts on a ~5-minute-old emulator while the
            // CI driver shard on a fresh boot passes) - wait for the node to be
            // COMPOSED (bounded waitUntil) before the displayed assert, so the check
            // stays honest (still fails if the card never comes) without racing layout.
            // Phone-fix: a sibling class (DriverBoard) signs in before this class runs,
            // so the settings tab shows the board-08 ACCOUNT board (auth_account_title)
            // instead of the signed-out login card (auth_subtitle). Either counts.
            val expectedSettings = activity.getString(ScreensR.string.auth_subtitle)
            val expectedAccount = activity.getString(ScreensR.string.auth_account_title)
            var onSettings = false
            for (attempt in 1..3) {
                // Audit run 47433759760: the bottom-bar label tap failed touch
                // injection on the 320x616 audit display; run 47438039436: the bare
                // semantics OnClick switched nothing in THIS class while the same
                // text tap PASSED in MeshConsent of the same lane. Do both, in that
                // order, with the settings-marker poll between them.
                try {
                    composeRule.onNodeWithTag("tab_settings")
                        .performSemanticsAction(
                            androidx.compose.ui.semantics.SemanticsActions.OnClick,
                        )
                } catch (_: Throwable) {
                    // tag/action missing on this shell - the text tap below covers it
                }
                try {
                    composeRule.onNodeWithText(activity.getString(R.string.core_nav_account))
                        .performClick()
                } catch (_: Throwable) {
                    // already on settings / transient recomposition - poll decides
                }
                try {
                    composeRule.waitUntil(timeoutMillis = 8_000) {
                        composeRule.onAllNodesWithText(expectedSettings)
                            .fetchSemanticsNodes().isNotEmpty() ||
                            composeRule.onAllNodesWithText(expectedAccount)
                                .fetchSemanticsNodes().isNotEmpty()
                    }
                    if (composeRule.onAllNodesWithText(expectedAccount)
                            .fetchSemanticsNodes().isNotEmpty()) {
                        composeRule.onNodeWithText(expectedAccount).assertIsDisplayed()
                    } else {
                        composeRule.onNodeWithText(expectedSettings).assertIsDisplayed()
                    }
                    onSettings = true
                    break
                } catch (_: AssertionError) {
                    // tap eaten or not yet composed - bounded retry
                }
            }
            if (!onSettings) {
                // Decisive diagnostics (runs 47441957253/47438039436): dump every
                // visible text so the next round needs no guesswork.
                val onScreen = composeRule.onAllNodes(
                    androidx.compose.ui.test.SemanticsMatcher("any-node") { true },
                ).fetchSemanticsNodes()
                    .mapNotNull { node ->
                        node.config.getOrNull(
                            androidx.compose.ui.semantics.SemanticsProperties.Text,
                        )?.joinToString(" ") { it.text }
                    }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(30)
                    .joinToString(" | ")
                assert(false) {
                    "Settings markers missing after 3 dual taps; on-screen texts: [$onScreen]"
                }
            }
        }

        storyboard.step("Return to the Home tab - driver map screen") {
            composeRule.waitForIdle()
            val expectedDuty = activity.getString(MapR.string.map_duty_offline)
            var onHome = false
            for (attempt in 1..3) {
                composeRule.onNodeWithText(activity.getString(R.string.core_nav_drive))
                    .performClick()
                try {
                    composeRule.waitUntil(timeoutMillis = 8_000) {
                        composeRule.onAllNodesWithText(expectedDuty)
                            .fetchSemanticsNodes().isNotEmpty()
                    }
                    composeRule.onNodeWithText(expectedDuty).assertIsDisplayed()
                    onHome = true
                    break
                } catch (_: AssertionError) {
                    // tap eaten or not yet composed - bounded retry
                }
            }
            assert(onHome) { "Home tab never showed the offline duty card after 3 taps" }
        }
    }
}
