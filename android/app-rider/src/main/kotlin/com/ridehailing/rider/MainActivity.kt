package com.ridehailing.rider

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.ridehailing.core.data.outbox.OutboxRepository
import com.ridehailing.core.data.prefs.ThemeStore
import com.ridehailing.core.map.MapConfig
import com.ridehailing.core.map.RiderMapScreen
import androidx.compose.foundation.layout.Column
import com.ridehailing.core.map.ContactsCard
import com.ridehailing.core.map.FaqCard
import com.ridehailing.core.map.HistoryCard
import com.ridehailing.core.map.LegalCard
import com.ridehailing.core.map.MeshConsentCard
import com.ridehailing.core.map.MeshDiagnosticsCard
import com.ridehailing.core.map.NotificationsCard
import com.ridehailing.core.map.NotificationBannerHost
import com.ridehailing.core.map.OfflineMapCard
import com.ridehailing.core.map.PlacesCard
import com.ridehailing.core.map.SupportCard
import com.ridehailing.core.screens.SessionScreen
import com.ridehailing.core.screens.WalletScreen
import com.ridehailing.core.ui.AppMode
import com.ridehailing.core.ui.ModeNavApp
import com.ridehailing.core.ui.RideHailingTheme
import com.ridehailing.rider.BuildConfig
import com.ridehailing.core.data.network.BackendUrlResolver
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * Rider shell entry point (P2-1b navigation; P2-1c DI + DataStore theme + outbox drain).
 * Booking/map destinations land in P2-2/P2-4.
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
            RideHailingTheme(mode = AppMode.RIDER, darkTheme = darkTheme) {
                ModeNavApp(
                    mode = AppMode.RIDER,
                    homeBody = {
                        RiderMapScreen(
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
                                    // P8-6: emergency-contacts manager (rider settings slot).
                                    ContactsCard()
                                    // P8-7: support tickets + static help (FAQ + legal).
                                    SupportCard()
                                    FaqCard()
                                    LegalCard()
                                    // P9-1: notification inbox + preference center.
                                    NotificationsCard()
                                    // M-4c slice 2: rider mesh consent ("Use Offline Network") + aggregate diagnostics.
                                    MeshConsentCard(driverMode = false)
                                    MeshDiagnosticsCard()
                                }
                            },
                        )
                    },
                    // ux-overhaul board-06: ride history leaves the settings pane and gets
                    // its own mono Activity tab (filters, receipts, rebook, FTS search).
                    activityBody = { HistoryCard() },
                    // P7-3 rider wallet tab (driver shell passes nothing - stays earnings-only).
                    walletBody = { WalletScreen() },
                    banner = { NotificationBannerHost() },
                )
            }
        }
    }
}
