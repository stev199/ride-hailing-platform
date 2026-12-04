package com.ridehailing.rider

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ridehailing.core.screens.R as ScreensR
import com.ridehailing.core.ui.R
import com.ridehailing.test.storyboard.StoryboardRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests (P0-C first-green surface + P2-1b navigation + P2-2 map + P2-3
 * storyboard): the rider shell launches with the rider title and the Home/Settings tabs
 * navigate both ways. Since P2-2 the Home tab is the RIDER MAP SCREEN (the P2-1b
 * placeholder is gone) - the navigation test asserts the map screen's booking-card text
 * instead: resource-resolved (locale-agnostic, en/fr/ar + RTL safe) and INDEPENDENT of
 * map tiles (the card renders with or without the self-hosted tile server reachable).
 * Every meaningful action is wrapped in step() (VISIBILITY_SPEC E2); StoryboardRule
 * fails any test that finishes with zero step() calls.
 */
@RunWith(AndroidJUnit4::class)
class RiderLaunchInstrumentedTest {
    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    // Outermost (order 2): begin runs before the compose-rule activity launch and the
    // FAIL capture sees compose assertion failures (VISIBILITY_SPEC E2).
    @get:Rule(order = 2)
    val storyboard = StoryboardRule(app = "rider")

    @Test
    fun shellLaunches_withLocalizedRiderTitle() {
        storyboard.step("Rider shell carries the localized title (mono shell has no top bar)") {
            composeRule.waitForIdle()
            // ux-overhaul: the mono shell drops the TopAppBar (boards show no top bar), so
            // localization coverage moves to the activity title itself.
            val expected = composeRule.activity.getString(R.string.core_title_rider)
            org.junit.Assert.assertEquals(expected, composeRule.activity.title)
        }
    }

    @Test
    fun navigationSwitchesToSettings_andBack() {
        val activity = composeRule.activity

        storyboard.step("Switch to the Settings tab - session screen (P2-4)") {
            composeRule.onNodeWithText(activity.getString(R.string.core_nav_account))
                .performClick()
            composeRule.waitForIdle()
            // Round-15m: taps are intermittently eaten on this emulator (the login
            // saga proved it) - if the pane did not switch in 3s, invoke the tab's
            // OnClick semantics directly (accessibility-equivalent).
            run {
                var switched = false
                val dl = System.currentTimeMillis() + 3_000
                while (System.currentTimeMillis() < dl) {
                    if (composeRule.onAllNodes(
                            SemanticsMatcher("any-node") { true },
                            useUnmergedTree = true,
                        ).fetchSemanticsNodes().any {
                            it.config.getOrNull(
                                androidx.compose.ui.semantics.SemanticsProperties.TestTag,
                            ) == "offline_download"
                        }
                    ) {
                        switched = true
                        break
                    }
                    Thread.sleep(300)
                }
                if (!switched) {
                    composeRule.onNodeWithTag("tab_settings", useUnmergedTree = true)
                        .performSemanticsAction(
                            androidx.compose.ui.semantics.SemanticsActions.OnClick,
                        )
                }
            }
            // P2-4: the Settings tab is the SessionScreen now. Since the booking e2e
            // logs in FOR REAL (round 15l+) and the shard shares the app's DataStore,
            // this test may run SIGNED-IN: assert the offline-maps card - it renders
            // OUTSIDE the auth gate in BOTH states (signed-out login card / signed-in
            // session card).
            // The pane scrolls (settings_pane_scroll) and the signed-out login card is
            // tall (mono hero + auth_subtitle) - offline_download can be composed
            // below the fold. Scroll it into view first; assertIsDisplayed without
            // performScrollTo is the wrong API on a scrollable ancestor.
            composeRule.onNodeWithTag("offline_download", useUnmergedTree = true)
                .performScrollTo()
                .assertIsDisplayed()
        }

        storyboard.step("Return to the Home tab - rider map screen") {
            composeRule.onNodeWithText(activity.getString(R.string.core_nav_ride))
                .performClick()
            composeRule.waitForIdle()
            // P4-4: the bottom card is the REAL booking flow now (the old Phase-5
            // placeholder string is gone) - the pickup row is the card's first node.
            // r49l: repeat(3) FULL switch cycles (the r49j prescription - a single
            // fallback window is not enough on the shared shard, run 46495101941),
            // each cycle = a switch attempt (tap text on the first, OnClick semantics
            // on the rest) + a 5s assertIsDisplayed poll. The app side now also wipes
            // the local ride rows on sign-out (r49l SessionViewModel.logout), so the
            // sibling classes' leftover ACCEPTED rides can no longer grow the
            // bottom-anchored booking column and clip booking_pickup off-window.
            run {
                var displayed = false
                for (attempt in 0 until 3) {
                    if (attempt == 0) {
                        composeRule.onNodeWithText(activity.getString(R.string.core_nav_ride))
                            .performClick()
                    } else {
                        composeRule.onNodeWithTag("tab_home", useUnmergedTree = true)
                            .performSemanticsAction(
                                androidx.compose.ui.semantics.SemanticsActions.OnClick,
                            )
                    }
                    val dl = System.currentTimeMillis() + 5_000
                    while (System.currentTimeMillis() < dl) {
                        try {
                            // T17 (run 47249009175): the booking card has an INTERNAL
                            // verticalScroll (round-6 fix) - with recents populated by a
                            // sibling class's booking, the pickup row can be composed but
                            // scrolled out of the CARD viewport. performScrollTo first
                            // (same class as the T8 offline_download fix); fall back to a
                            // plain display poll when no scrollable ancestor exists.
                            composeRule.onNodeWithTag("booking_pickup", useUnmergedTree = true)
                                .performScrollTo()
                                .assertIsDisplayed()
                            displayed = true
                            break
                        } catch (_: AssertionError) {
                            Thread.sleep(300)
                        }
                    }
                    if (displayed) break
                }
                if (!displayed) {
                    // Round-15i pattern: the failure message carries the on-screen tag
                    // map so a composed-but-invisible node is diagnosable from the log.
                    val tags = composeRule.onAllNodes(
                        androidx.compose.ui.test.SemanticsMatcher("any-node") { true },
                        useUnmergedTree = true,
                    ).fetchSemanticsNodes().mapNotNull { n ->
                        val t = n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)
                            ?: return@mapNotNull null
                        "$t=${n.boundsInRoot}"
                    }
                    org.junit.Assert.fail(
                        "booking_pickup not displayed after 3 full switch cycles; on-screen tags: " +
                            tags.joinToString()
                    )
                }
            }
        }
    }
}
