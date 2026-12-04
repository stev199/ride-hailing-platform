package com.ridehailing.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController

/**
 * Shared tab shell (ux-overhaul, boards 02/06/07/08/12): a mono bottom bar with NO top
 * app bar — screens carry their own mono titles. Rider wires Ride/Activity/Wallet/Account
 * (4 tabs, board-02); driver wires Drive/Earnings/Account. Destination bodies are SLOTS
 * (P2-2) so core-ui stays independent of core-map/core-data. Tab selection follows the
 * back stack entry and every label is resource-resolved (en/fr/ar + RTL transparent).
 *
 * TEST-TAG CONTRACT (unchanged by the restyle): tab_home, tab_activity (new), tab_wallet,
 * tab_settings, tab_earnings. The settings route keeps its id even though its mono label
 * is now "Account" (board-08) so every existing tab-switch test keeps working.
 */
object TabRoutes {
    const val HOME: String = "home"
    const val ACTIVITY: String = "activity"
    const val SETTINGS: String = "settings"
    const val WALLET: String = "wallet"
    const val EARNINGS: String = "earnings"
}

@Composable
fun ModeNavApp(
    mode: AppMode,
    homeBody: @Composable () -> Unit = {
        TabBody(text = stringResource(R.string.core_body_home))
    },
    settingsBody: @Composable () -> Unit = {
        TabBody(text = stringResource(R.string.core_body_settings))
    },
    /** ux-overhaul: rider Activity tab (board-06) — null keeps the shell without it. */
    activityBody: (@Composable () -> Unit)? = null,
    /** P7-3: optional wallet tab - null keeps the shell two-tab (driver app unchanged). */
    walletBody: (@Composable () -> Unit)? = null,
    /** P7-4: optional driver earnings tab - null keeps the shell two-tab (rider app unchanged). */
    earningsBody: (@Composable () -> Unit)? = null,
    /**
     * P9-1: optional live-notification banner overlay (floating TopCenter over every
     * tab; the host owns connect/reconnect/dedup/dismiss - core-map NotificationsLive).
     */
    banner: @Composable () -> Unit = {},
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: TabRoutes.HOME

    // Board-02 rider order: Ride · Activity · Wallet · Account; driver: Drive · Earnings · Account.
    data class TabSpec(val route: String, val labelRes: Int, val tag: String)
    val tabs = buildList {
        add(TabSpec(TabRoutes.HOME, if (mode == AppMode.RIDER) R.string.core_nav_ride else R.string.core_nav_drive, "tab_home"))
        if (activityBody != null) add(TabSpec(TabRoutes.ACTIVITY, R.string.core_nav_activity, "tab_activity"))
        if (walletBody != null) add(TabSpec(TabRoutes.WALLET, R.string.core_nav_wallet, "tab_wallet"))
        if (earningsBody != null) add(TabSpec(TabRoutes.EARNINGS, R.string.core_nav_earnings, "tab_earnings"))
        add(TabSpec(TabRoutes.SETTINGS, R.string.core_nav_account, "tab_settings"))
    }

    Scaffold(
        modifier = Modifier.semantics { testTag = "app_shell" },
        bottomBar = {
            // Board-02/06/07/08/12 mono bar: LABELS ONLY - the selected tab sits in a
            // surface-2 pill with W800 ink text, the rest stay plain muted labels (no
            // icons anywhere in the board bar). Tags preserved: tab_home, tab_activity,
            // tab_wallet, tab_earnings, tab_settings.
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                Column {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        for (tab in tabs) {
                            val selected = currentRoute == tab.route
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(Mono.Radius.chip.dp))
                                        .background(
                                            if (selected) {
                                                MaterialTheme.colorScheme.surfaceVariant
                                            } else {
                                                Color.Transparent
                                            },
                                        )
                                        .clickable { navController.navigateSingleTop(tab.route) }
                                        .defaultMinSize(minWidth = 56.dp, minHeight = 44.dp)
                                        .padding(horizontal = 14.dp, vertical = 8.dp)
                                        .semantics { testTag = tab.tag },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        stringResource(tab.labelRes),
                                        style = MonoBody,
                                        fontWeight = if (selected) FontWeight.W800 else FontWeight.W500,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            NavHost(
                navController = navController,
                startDestination = TabRoutes.HOME,
            ) {
                composable(TabRoutes.HOME) {
                    homeBody()
                }
                if (activityBody != null) {
                    composable(TabRoutes.ACTIVITY) {
                        // board-06: the activity surface scrolls like the settings pane.
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .semantics { testTag = "activity_pane_scroll" },
                        ) {
                            activityBody()
                        }
                    }
                }
                composable(TabRoutes.SETTINGS) {
                    // M-4d fix: the settings surface grew to 7+ cards (mesh consent,
                    // diagnostics, history, support...) - without a scroll container the
                    // tail cards CLIP off-screen on small devices (the GATE 4 emulator
                    // cells caught it: "component is not displayed"). One scrollable
                    // pane for every app's settings slot.
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .semantics { testTag = "settings_pane_scroll" },
                    ) {
                        settingsBody()
                    }
                }
                if (walletBody != null) {
                    composable(TabRoutes.WALLET) {
                        walletBody()
                    }
                }
                if (earningsBody != null) {
                    composable(TabRoutes.EARNINGS) {
                        earningsBody()
                    }
                }
            }
            // P9-1 live-notification banner - an overlay, never a layout sibling of
            // the tab bodies (map/booking screens keep filling the shell untouched).
            Box(modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()) {
                banner()
            }
        }
    }
}

private fun NavHostController.navigateSingleTop(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
