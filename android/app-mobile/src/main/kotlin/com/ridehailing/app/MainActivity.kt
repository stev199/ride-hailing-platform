package com.ridehailing.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.ridehailing.core.data.outbox.OutboxRepository
import com.ridehailing.core.data.prefs.ModeStore
import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.ThemeStore
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.BackendUrlResolver
import com.ridehailing.core.map.ContactsCard
import com.ridehailing.core.map.DriverMapScreen
import com.ridehailing.core.map.FaqCard
import com.ridehailing.core.map.HistoryCard
import com.ridehailing.core.map.LegalCard
import com.ridehailing.core.map.MapConfig
import com.ridehailing.core.map.MeshConsentCard
import com.ridehailing.core.map.MeshDiagnosticsCard
import com.ridehailing.core.map.NotificationsCard
import com.ridehailing.core.map.NotificationBannerHost
import com.ridehailing.core.map.OfflineMapCard
import com.ridehailing.core.map.PlacesCard
import com.ridehailing.core.map.RiderMapScreen
import com.ridehailing.core.map.SupportCard
import com.ridehailing.core.screens.DriverEarningsScreen
import com.ridehailing.core.screens.SessionScreen
import com.ridehailing.core.screens.WalletScreen
import com.ridehailing.core.ui.AppMode
import com.ridehailing.core.ui.ListRow
import com.ridehailing.core.ui.ModeNavApp
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoButtonVariant
import com.ridehailing.core.ui.MonoCard
import com.ridehailing.core.ui.MonoTitle
import com.ridehailing.core.ui.RideHailingTheme
import com.ridehailing.app.BuildConfig
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * Unified phone app entry point (one APK, two modes): the ModeStore picks the shell —
 * first launch shows the mode gate; every later launch boots straight into the chosen
 * mode (rider: Ride/Activity/Wallet/Account, driver: Drive/Earnings/Wallet/Account).
 * Switching modes happens in the Account tab and persists immediately. Theme, language,
 * outbox drain and the notification banner behave exactly like the single-mode shells.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject
    lateinit var themeStore: ThemeStore

    @Inject
    lateinit var modeStore: ModeStore

    @Inject
    lateinit var outbox: OutboxRepository

    @Inject
    lateinit var auth: AuthRepository

    @Inject
    lateinit var backendUrlResolver: BackendUrlResolver

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Outbox v1: drain on start (same contract as the single-mode shells).
        lifecycleScope.launch { outbox.drain(transport = null) }
        // Durable-URL: resolve the CURRENT backend tunnel at startup (empty bootstrap
        // in dev/CI -> no-op). Login/booking keep working across tunnel re-mints.
        lifecycleScope.launch {
            backendUrlResolver.refresh(BuildConfig.BACKEND_URL_BOOTSTRAP)
        }
        setContent {
            val systemDark = isSystemInDarkTheme()
            val themePref by themeStore.themePreference
                .collectAsState(initial = ThemeStore.THEME_SYSTEM)
            val languagePref by themeStore.language.collectAsState(initial = null)
            val modePref by modeStore.mode.collectAsState(initial = null)
            val session by auth.sessionFlow.collectAsState(initial = Session(null, null, null, null, null))
            val riderName = session.displayName?.takeIf { it.isNotBlank() }
            val darkTheme = when (themePref) {
                ThemeStore.THEME_DARK -> true
                ThemeStore.THEME_LIGHT -> false
                else -> systemDark
            }
            val appMode = if (modePref == ModeStore.MODE_DRIVER) AppMode.DRIVER else AppMode.RIDER
            RideHailingTheme(mode = appMode, darkTheme = darkTheme) {
                if (session.accessToken == null) {
                    // Board-01 login gate: the app OPENS at the phone-number login (PDF
                    // p1) - no more mode picker first. A stored session (returning user)
                    // boots straight into the shell; Log out returns to this gate.
                    com.ridehailing.core.screens.AuthGateScreen()
                } else {
                    // No mode gate: the mode defaults to RIDER on first use and switches
                    // from the Account tab (account_switch_mode) afterwards.
                    MobileShell(
                        mode = appMode,
                        riderName = riderName,
                        darkTheme = darkTheme,
                        themePref = themePref,
                        languagePref = languagePref,
                        onThemeChange = { value -> lifecycleScope.launch { themeStore.setTheme(value) } },
                        onLanguageChange = { value -> lifecycleScope.launch { themeStore.setLanguage(value) } },
                        onSwitchMode = { mode ->
                            lifecycleScope.launch { modeStore.setMode(mode) }
                        },
                    )
                }
            }
        }
    }
}

/** One shell for BOTH modes: slot wiring decides the tabs and the map surface. */
@Composable
private fun MobileShell(
    mode: AppMode,
    riderName: String?,
    darkTheme: Boolean,
    themePref: String?,
    languagePref: String?,
    onThemeChange: (String?) -> Unit,
    onLanguageChange: (String?) -> Unit,
    onSwitchMode: (String) -> Unit,
) {
    ModeNavApp(
        mode = mode,
        homeBody = {
            when (mode) {
                AppMode.RIDER -> RiderMapScreen(
                    config = MapConfig(
                        styleUrl = BuildConfig.MAP_STYLE_URL,
                        darkMap = darkTheme,
                    ),
                    riderName = riderName,
                )
                AppMode.DRIVER -> DriverMapScreen(
                    config = MapConfig(
                        styleUrl = BuildConfig.MAP_STYLE_URL,
                        darkMap = darkTheme,
                    ),
                )
            }
        },
        // Rider-only Activity tab (board-06); the driver's trip history lives in Account.
        activityBody = if (mode == AppMode.RIDER) {
            { HistoryCard() }
        } else {
            null
        },
        settingsBody = {
            SessionScreen(
                currentTheme = themePref,
                currentLanguage = languagePref,
                onThemeChange = onThemeChange,
                onLanguageChange = onLanguageChange,
                extraCard = { AccountSections(mode, onSwitchMode) },
            )
        },
        walletBody = { WalletScreen() },
        earningsBody = if (mode == AppMode.DRIVER) {
            { DriverEarningsScreen() }
        } else {
            null
        },
        banner = { NotificationBannerHost() },
    )
}

/**
 * Board-08 account sections as PDF p8 rows + DEDICATED SUB-SCREENS (p9/p10): each row
 * navigates to its own pane with a back header, so the Account tab stays a clean list
 * instead of a card dump (the "screens are mixed" complaint). Rows: Saved places,
 * Emergency contacts (rider) / Trip history (driver), Offline maps, Offline network,
 * Notifications, Privacy and data, Help and support - then the mode-switch row.
 */
@Composable
private fun AccountSections(mode: AppMode, onSwitchMode: (String) -> Unit) {
    var sub by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    Column {
        if (sub == null) {
            // Board-08 bottom row: switch between the two modes of THIS install (honest:
            // it flips the shell immediately - same session, same wallet, same history).
            MonoCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Column {
                    Text(
                        text = stringResource(
                            if (mode == AppMode.RIDER) R.string.section_mode_rider else R.string.section_mode_driver,
                        ),
                        style = MonoBodyStrong,
                    )
                    MonoButton(
                        text = stringResource(
                            if (mode == AppMode.RIDER) R.string.section_switch_to_driver else R.string.section_switch_to_rider,
                        ),
                        variant = MonoButtonVariant.SECONDARY,
                        onClick = {
                            onSwitchMode(
                                if (mode == AppMode.RIDER) ModeStore.MODE_DRIVER else ModeStore.MODE_RIDER,
                            )
                        },
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .semantics { testTag = "account_switch_mode" },
                    )
                }
            }

            // p8 rows list - one row per sub-screen, chevron marks navigation.
            ListRow(
                title = stringResource(R.string.section_places),
                showChevron = true,
                onClick = { sub = "places" },
                testTag = "acct_row_places",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (mode == AppMode.RIDER) {
                ListRow(
                    title = stringResource(R.string.section_contacts),
                    showChevron = true,
                    onClick = { sub = "contacts" },
                    testTag = "acct_row_contacts",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            } else {
                ListRow(
                    title = stringResource(R.string.section_history),
                    showChevron = true,
                    onClick = { sub = "history" },
                    testTag = "acct_row_history",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            ListRow(
                title = stringResource(R.string.section_offline_maps),
                showChevron = true,
                onClick = { sub = "offline_maps" },
                testTag = "acct_row_offline_maps",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            ListRow(
                title = stringResource(R.string.section_mesh),
                showChevron = true,
                onClick = { sub = "offline_network" },
                testTag = "acct_row_offline_network",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            ListRow(
                title = stringResource(R.string.section_notifications),
                showChevron = true,
                onClick = { sub = "notifications" },
                testTag = "acct_row_notifications",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            ListRow(
                title = stringResource(R.string.section_support),
                showChevron = true,
                onClick = { sub = "help" },
                testTag = "acct_row_help",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        } else {
            SubPaneHeader(
                title = stringResource(subTitleRes(sub)),
                onBack = { sub = null },
            )
            when (sub) {
                "places" -> PlacesCard(config = MapConfig(styleUrl = BuildConfig.MAP_STYLE_URL))
                "contacts" -> ContactsCard()
                // P9-5: driver trip history (syncs /v1/driver/rides/history; rebook hidden).
                "history" -> HistoryCard(driverMode = true)
                "offline_maps" -> OfflineMapCard(config = MapConfig(styleUrl = BuildConfig.MAP_STYLE_URL))
                "offline_network" -> {
                    MeshConsentCard(driverMode = mode == AppMode.DRIVER)
                    MeshDiagnosticsCard()
                }
                "notifications" -> NotificationsCard()
                // P8-7: support tickets + static help (FAQ + legal).
                else -> {
                    SupportCard()
                    FaqCard()
                    LegalCard()
                }
            }
        }
    }
}

private fun subTitleRes(sub: String?): Int = when (sub) {
    "places" -> R.string.section_places
    "contacts" -> R.string.section_contacts
    "history" -> R.string.section_history
    "offline_maps" -> R.string.section_offline_maps
    "offline_network" -> R.string.section_mesh
    "notifications" -> R.string.section_notifications
    else -> R.string.section_support
}

/** Sub-pane header (p9/p10): circular back tile + the pane title. */
@Composable
private fun SubPaneHeader(title: String, onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 2.dp,
            modifier = Modifier
                .size(44.dp)
                .semantics { testTag = "acct_sub_back" }
                .clickable { onBack() },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    com.ridehailing.core.ui.MonoIcons.Back,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Text(title, style = MonoTitle)
    }
}
