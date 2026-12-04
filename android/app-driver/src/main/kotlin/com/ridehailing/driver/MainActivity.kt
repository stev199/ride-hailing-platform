package com.ridehailing.driver

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.ridehailing.core.data.outbox.OutboxRepository
import com.ridehailing.core.data.prefs.ThemeStore
import com.ridehailing.core.map.DriverMapScreen
import com.ridehailing.core.map.HistoryCard
import com.ridehailing.core.map.MapConfig
import com.ridehailing.core.map.MeshConsentCard
import com.ridehailing.core.map.MeshDiagnosticsCard
import com.ridehailing.core.map.NotificationsCard
import com.ridehailing.core.map.NotificationBannerHost
import androidx.compose.foundation.layout.Column
import com.ridehailing.core.map.OfflineMapCard
import com.ridehailing.core.map.PlacesCard
import com.ridehailing.core.map.SupportCard
import com.ridehailing.core.screens.DriverEarningsScreen
import com.ridehailing.core.screens.SessionScreen
import com.ridehailing.core.screens.WalletScreen
import com.ridehailing.core.ui.AppMode
import com.ridehailing.core.ui.ModeNavApp
import com.ridehailing.core.ui.RideHailingTheme
import com.ridehailing.driver.BuildConfig
import com.ridehailing.core.data.network.BackendUrlResolver
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * Driver shell entry point (P2-1b navigation; P2-1c DI + DataStore theme + outbox drain).
 * Duty/map destinations land in P2-2/P2-4.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject
    lateinit var themeStore: ThemeStore

    @Inject
    lateinit var outbox: OutboxRepository

    @Inject
    lateinit var backendUrlResolver: com.ridehailing.core.data.network.BackendUrlResolver

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Outbox v1: drain on start. No transport is bound yet (Phase 5 wires the network
        // client); the call is a real graph exercise that reports every due row as skipped.
        lifecycleScope.launch { outbox.drain(transport = null) }
        // Durable-URL: resolve the CURRENT backend tunnel before the first screen
        // composes (dev/CI bootstrap is empty -> no-op, baked 10.0.2.2 stays).
        lifecycleScope.launch {
            backendUrlResolver.refresh(BuildConfig.BACKEND_URL_BOOTSTRAP)
        }
        setContent {
            val systemDark = isSystemInDarkTheme()
            // Persisted theme choice (null = follow system). Until the settings screen
            // exists (P2-4) nothing writes a non-null value, so behavior is unchanged.
            val themePref by themeStore.themePreference
                .collectAsState(initial = ThemeStore.THEME_SYSTEM)
            val languagePref by themeStore.language.collectAsState(initial = null)
            val darkTheme = when (themePref) {
                ThemeStore.THEME_DARK -> true
                ThemeStore.THEME_LIGHT -> false
                else -> systemDark
            }
            RideHailingTheme(mode = AppMode.DRIVER, darkTheme = darkTheme) {
                ModeNavApp(
                    mode = AppMode.DRIVER,
                    homeBody = {
                        DriverMapScreen(
                            // ux-overhaul: map display follows the persisted theme (mono
                            // light/dark style variants); styleUrl stays the offline target.
                            config = MapConfig(
                                styleUrl = BuildConfig.MAP_STYLE_URL,
                                darkMap = darkTheme,
                            ),
                        )
                    },
                    settingsBody = {
                        SessionScreen(
                            currentTheme = themePref,
                            currentLanguage = languagePref,
                            onThemeChange = { value ->
                                lifecycleScope.launch { themeStore.setTheme(value) }
                            },
                            onLanguageChange = { value ->
                                lifecycleScope.launch { themeStore.setLanguage(value) }
                            },
                            extraCard = {
                                Column {
                                    OfflineMapCard(config = MapConfig(styleUrl = BuildConfig.MAP_STYLE_URL))
                                    PlacesCard(config = MapConfig(styleUrl = BuildConfig.MAP_STYLE_URL))
                                    // P8-7: support tickets are creator-scoped server-side -
                                    // the same role-agnostic card serves the driver app.
                                    SupportCard()
                                    // P9-1: notification inbox + preference center.
                                    NotificationsCard()
                                    // P9-5: driver trip history (syncs /v1/driver/rides/history; rebook hidden).
                                    HistoryCard(driverMode = true)
                                    // M-4c slice 2: driver mesh consent (accept/relay/charging gate) + aggregate diagnostics.
                                    MeshConsentCard(driverMode = true)
                                    MeshDiagnosticsCard()
                                }
                            },
                        )
                    },
                    // P7-4 driver earnings tab (rider shell passes nothing - stays wallet-only).
                    earningsBody = { DriverEarningsScreen() },
                    // ux-overhaul defect D-UX-06 fix: the shared wallet surface finally
                    // mounts in the driver app too (Drive · Earnings · Wallet · Account,
                    // same mono tabs as the rider shell).
                    walletBody = { WalletScreen() },
                    banner = { NotificationBannerHost() },
                )
            }
        }
    }
}
