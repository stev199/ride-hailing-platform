package com.ridehailing.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import com.ridehailing.core.ui.ExpandableSection
import com.ridehailing.core.ui.ModeNavApp
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoButtonVariant
import com.ridehailing.core.ui.MonoCard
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
                if (modePref == null) {
                    ModeGateScreen { mode ->
                        lifecycleScope.launch { modeStore.setMode(mode) }
                    }
                } else {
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
 * Board-08 account sections: every feature card becomes ONE expandable row (title +
 * chevron), so the Account tab reads like the board's rows list instead of a card dump.
 * The offline-maps row stays available signed-out (P3-1 contract via SessionScreen's
 * extraCard slot).
 */
@Composable
private fun AccountSections(mode: AppMode, onSwitchMode: (String) -> Unit) {
    Column {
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

        ExpandableSection(
            title = stringResource(R.string.section_offline_maps),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            OfflineMapCard(config = MapConfig(styleUrl = BuildConfig.MAP_STYLE_URL))
        }
        ExpandableSection(
            title = stringResource(R.string.section_places),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            PlacesCard(config = MapConfig(styleUrl = BuildConfig.MAP_STYLE_URL))
        }
        if (mode == AppMode.RIDER) {
            ExpandableSection(
                title = stringResource(R.string.section_contacts),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                ContactsCard()
            }
        } else {
            ExpandableSection(
                title = stringResource(R.string.section_history),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                // P9-5: driver trip history (syncs /v1/driver/rides/history; rebook hidden).
                HistoryCard(driverMode = true)
            }
        }
        ExpandableSection(
            title = stringResource(R.string.section_mesh),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            MeshConsentCard(driverMode = mode == AppMode.DRIVER)
            MeshDiagnosticsCard()
        }
        ExpandableSection(
            title = stringResource(R.string.section_notifications),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            NotificationsCard()
        }
        ExpandableSection(
            title = stringResource(R.string.section_support),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            // P8-7: support tickets + static help (FAQ + legal).
            SupportCard()
            FaqCard()
            LegalCard()
        }
    }
}
