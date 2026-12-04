package com.ridehailing.core.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.ThemeStore
import com.ridehailing.core.ui.ExpandableSection
import com.ridehailing.core.ui.MonoAvatar
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoButtonVariant
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoCard
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoDisplay
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoInput
import com.ridehailing.core.ui.MonoTitle

/**
 * Account tab (P2-4; ux-overhaul board-01 + board-08): signed out -> the mono login
 * (dark hero, identifier = phone OR email + password — the only methods the backend
 * client implements; the board's Telegram/OTP chips have no client and are NOT faked).
 * Signed in -> the board-08 ACCOUNT page: profile card (real display name from the
 * login response), Language / Appearance as expandable rows, the app-provided sections
 * below, and the Log out row. Server errors verbatim; banned state keeps the honest
 * appeal path.
 */
@Composable
fun SessionScreen(
    currentTheme: String?,
    currentLanguage: String?,
    onThemeChange: (String?) -> Unit,
    onLanguageChange: (String?) -> Unit,
    modifier: Modifier = Modifier,
    extraCard: @Composable () -> Unit = {},
) {
    val vm: SessionViewModel = hiltViewModel()
    val session by vm.session.collectAsState()
    val signedIn = !session?.accessToken.isNullOrEmpty()

    // ux-overhaul: NO own verticalScroll here — both shells already wrap the settings
    // slot in a scrollable pane; an inner scroll inside it measures with infinite max
    // height and crashes (caught by e2e-offline-maps on CI round 2).
    Column(modifier = modifier.fillMaxSize()) {
        if (signedIn) {
            AccountBoard(
                session = session,
                onLogout = { vm.logout() },
                currentTheme = currentTheme,
                onThemeChange = onThemeChange,
                currentLanguage = currentLanguage,
                onLanguageChange = onLanguageChange,
            )
        } else {
            LoginCard(vm = vm)
        }
        // App-provided sections (P3-1 offline maps, places, contacts, support...)
        // render OUTSIDE the auth gate: an anonymous rider can prepare offline maps too.
        extraCard()
    }
}

@Composable
private fun LoginCard(vm: SessionViewModel, modifier: Modifier = Modifier) {
    val signingIn by vm.signingIn.collectAsState()
    val error by vm.loginError.collectAsState()
    var identifier by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }

    // Board-01 dark hero: charcoal block with rounded bottom corners, mono car glyph.
    SurfaceHero()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Restored for the mono restyle: the honest "errors are shown exactly as the
        // server reports them" line - the driver nav test (and P2-4 contract) waits
        // for this exact string on the login card.
        Text(
            text = stringResource(R.string.auth_subtitle),
            style = MonoCaption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { testTag = "auth_subtitle" },
        )
        MonoInput(
            value = identifier,
            onValueChange = { identifier = it },
            label = stringResource(R.string.auth_identifier),
            modifier = Modifier.semantics { testTag = "login_identifier" },
        )
        MonoInput(
            value = password,
            onValueChange = { password = it },
            label = stringResource(R.string.auth_password),
            password = true,
            modifier = Modifier.semantics { testTag = "login_password" },
        )
        error?.let { e ->
            Text(
                text = "${e.error.code}: ${e.error.message}",
                color = MaterialTheme.colorScheme.onSurface,
                style = MonoBody,
                modifier = Modifier.semantics { testTag = "login_error" },
            )
            // P9-2 banned-state surfacing: a 403 account_banned carries the reason
            // verbatim in the message (r48a); the generic verbatim line stays above,
            // and the dedicated card names the ban + the honest appeal path (the
            // BAN_APPEAL support-ticket category; filing needs SOME session, so the
            // hint says exactly that instead of promising an in-ban form).
            if (e.error.code == "account_banned") {
                MonoCard {
                    Text(
                        text = stringResource(R.string.auth_banned_title),
                        style = MonoBodyStrong,
                        modifier = Modifier.semantics { testTag = "login_banned" },
                    )
                    Text(
                        text = stringResource(R.string.auth_banned_appeal),
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .semantics { testTag = "login_banned_appeal" }
                            .padding(top = 4.dp),
                    )
                }
            }
        }
        MonoButton(
            text = if (signingIn) stringResource(R.string.auth_signingIn) else stringResource(R.string.auth_signIn),
            onClick = {
                android.util.Log.i("e2e-login", "submit onClick fired (idLen=${identifier.length} pwLen=${password.length})")
                vm.login(identifier, password)
            },
            enabled = !signingIn && identifier.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.semantics { testTag = "login_submit" },
        )
        // Round-15d: the tag dump must be able to tell "coroutine still running"
        // (login_busy present) from "never started / already finished" - CI #196
        // showed neither session_info nor login_error and the fork was invisible.
        if (signingIn) {
            LinearProgressIndicator(
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "login_busy" },
            )
        }
        Text(
            text = stringResource(R.string.auth_legal_note),
            style = com.ridehailing.core.ui.MonoCaption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 12.dp),
        )
    }
}

/** Board-01 hero block: ink surface, rounded bottom sheet radius, car glyph tile. */
@Composable
private fun SurfaceHero() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.primary,
                RoundedCornerShape(bottomStart = 32.dp, bottomEnd = 32.dp),
            )
            // The block itself bleeds to the top edge (board-01); the CONTENT clears
            // the status bar (CI screenshot: headline clipped behind the clock).
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 28.dp),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(16.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // In the dark hero the glyph rides on the surface2 tile: tint follows the
                // surface scheme so it stays monochrome in light AND dark themes.
                androidx.compose.material3.Icon(
                    com.ridehailing.core.ui.MonoIcons.Car,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(30.dp),
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = stringResource(R.string.auth_hero_title),
                style = MonoDisplay,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.auth_hero_subtitle),
                style = MonoBody,
                color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.72f),
            )
        }
    }
}

/**
 * Board-08 Account page: big mono title, profile card (avatar initial + display name +
 * signed-in-as line), Language / Appearance expandable rows (chips inline, board copy),
 * then the app sections + the Log out row. All prior tags preserved (session_info,
 * session_logout, theme_*, lang_*).
 */
@Composable
private fun AccountBoard(
    session: Session?,
    onLogout: () -> Unit,
    currentTheme: String?,
    onThemeChange: (String?) -> Unit,
    currentLanguage: String?,
    onLanguageChange: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(text = stringResource(R.string.auth_account_title), style = MonoTitle)

        // Profile card: the REAL name the login response carried (never invented);
        // falls back to phone / userId when no display name exists.
        val name = session?.displayName?.takeIf { it.isNotBlank() }
            ?: session?.phone?.takeIf { it.isNotBlank() }
            ?: session?.userId
            ?: "-"
        val initial = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
        MonoCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MonoAvatar(initial = initial, size = 52.dp)
                Column {
                    Text(
                        text = name,
                        style = MonoBodyStrong,
                        modifier = Modifier.semantics { testTag = "session_info" },
                    )
                    session?.phone?.takeIf { it.isNotBlank() && it != name }?.let {
                        Text(it, style = MonoCaption, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        ExpandableSection(
            title = stringResource(R.string.auth_language),
            trailing = languageLabel(currentLanguage),
            testTag = "account_language_row",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceRow(
                    current = currentLanguage,
                    onSelect = onLanguageChange,
                    choices = listOf(
                        Choice("en", R.string.auth_languageEn, "lang_en"),
                        Choice("fr", R.string.auth_languageFr, "lang_fr"),
                        Choice("ar", R.string.auth_languageAr, "lang_ar"),
                    ),
                )
            }
            Text(
                text = stringResource(R.string.auth_languageNote),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }

        ExpandableSection(
            title = stringResource(R.string.auth_theme),
            trailing = themeLabel(currentTheme),
            testTag = "account_theme_row",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceRow(
                    current = currentTheme,
                    onSelect = onThemeChange,
                    choices = listOf(
                        Choice(null, R.string.auth_themeSystem, "theme_system"),
                        Choice(ThemeStore.THEME_LIGHT, R.string.auth_themeLight, "theme_light"),
                        Choice(ThemeStore.THEME_DARK, R.string.auth_themeDark, "theme_dark"),
                    ),
                )
            }
        }

        MonoButton(
            text = stringResource(R.string.auth_logOut),
            variant = MonoButtonVariant.SECONDARY,
            onClick = onLogout,
            modifier = Modifier.semantics { testTag = "session_logout" },
        )
    }
}

@Composable
private fun languageLabel(value: String?): String = when (value) {
    "en" -> stringResource(R.string.auth_languageEn)
    "fr" -> stringResource(R.string.auth_languageFr)
    "ar" -> stringResource(R.string.auth_languageAr)
    else -> stringResource(R.string.auth_languageSystem)
}

@Composable
private fun themeLabel(value: String?): String = when (value) {
    ThemeStore.THEME_LIGHT -> stringResource(R.string.auth_themeLight)
    ThemeStore.THEME_DARK -> stringResource(R.string.auth_themeDark)
    else -> stringResource(R.string.auth_themeSystem)
}

private class Choice(val value: String?, val labelRes: Int, val tag: String)

/** Mono chip row — same tags as the old radio rows (theme_*, lang_*) so tests hold. */
@Composable
private fun ChoiceRow(current: String?, onSelect: (String?) -> Unit, choices: List<Choice>) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { choice ->
            MonoChip(
                text = stringResource(choice.labelRes),
                selected = current == choice.value,
                onClick = { onSelect(choice.value) },
                testTag = choice.tag,
            )
        }
    }
}
