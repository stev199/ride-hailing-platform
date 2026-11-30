package com.ridehailing.core.map

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.NotificationDto
import com.ridehailing.core.data.network.NotificationPrefsDto
import com.ridehailing.core.data.notifications.NotificationRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * P9-1 rider/driver notification-inbox state (the settings-tab card). The SERVER
 * is the authority: rows are derived from the event chain (never user-writable),
 * read receipts are guarded single-winner (double-read = 409 already_read VERBATIM)
 * and the preference center is D75 full-replace (client-mirror gates BEFORE the
 * wire: non-empty category subset + 0..23 quiet hours; start == end disables).
 * Quiet hours mute only the LIVE WS push - rows are ALWAYS stored, so the inbox
 * shows everything and a muted alert is recovered on the next read (B-04 honesty).
 */
@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val notifications: NotificationRepository,
    private val auth: AuthRepository,
) : ViewModel() {

    data class UiState(
        val rows: List<NotificationDto> = emptyList(),
        val unread: Int = 0,
        val loadedOnce: Boolean = false,
        val busy: Boolean = false,
        val prefs: NotificationPrefsDto? = null,
        // preference-center editing state (pre-seeded from the effective prefs)
        val categories: Set<String> = NotificationRepository.CATEGORIES.toSet(),
        val quietStart: String = "0",
        val quietEnd: String = "0",
        /** Local outcome tokens: "read" | "marked" | "saved". */
        val notice: String? = null,
        /** Client-mirror codes or the VERBATIM server error. */
        val error: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        refresh()
        // The card composes on the settings tab BEFORE login (auth_required error +
        // retry is honest); when a session appears, reload automatically - the same
        // contract as ContactsViewModel/SupportViewModel.
        viewModelScope.launch {
            auth.sessionFlow
                .map { it.accessToken?.takeIf { token -> token.isNotEmpty() } }
                .distinctUntilChanged()
                .filter { it != null }
                .collect { refresh() }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            notifications.inbox()
                .onSuccess { page ->
                    _state.update {
                        it.copy(rows = page.notifications, unread = page.unread, loadedOnce = true, error = null)
                    }
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(loadedOnce = true, error = t.message ?: "notifications_failed")
                    }
                }
            notifications.preferences()
                .onSuccess { prefs ->
                    _state.update {
                        it.copy(
                            prefs = prefs,
                            categories = prefs.categories.toSet(),
                            quietStart = prefs.quietStartHour.toString(),
                            quietEnd = prefs.quietEndHour.toString(),
                        )
                    }
                }
                .onFailure { t ->
                    // The inbox already rendered; prefs failure surfaces verbatim too.
                    _state.update { it.copy(error = t.message ?: "prefs_failed") }
                }
        }
    }

    fun toggleCategory(category: String) = _state.update {
        val next = if (category in it.categories) it.categories - category else it.categories + category
        it.copy(categories = next, error = null, notice = null)
    }

    fun setQuietStart(raw: String) = _state.update { it.copy(quietStart = raw, error = null, notice = null) }

    fun setQuietEnd(raw: String) = _state.update { it.copy(quietEnd = raw, error = null, notice = null) }

    /** Save with the client-side mirrors FIRST (no network for garbage). */
    fun savePrefs() {
        val s = _state.value
        if (s.busy) return
        if (!NotificationRepository.isValidCategories(s.categories)) {
            _state.update { it.copy(error = "invalid_categories") }
            return
        }
        val start = s.quietStart.trim().toIntOrNull()
        val end = s.quietEnd.trim().toIntOrNull()
        if (start == null || end == null || !NotificationRepository.isValidQuietHours(start, end)) {
            _state.update { it.copy(error = "invalid_quiet_hours") }
            return
        }
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            notifications.putPreferences(s.categories, start, end)
                .onSuccess { prefs ->
                    _state.update {
                        it.copy(
                            busy = false,
                            prefs = prefs,
                            quietStart = prefs.quietStartHour.toString(),
                            quietEnd = prefs.quietEndHour.toString(),
                            notice = "saved",
                        )
                    }
                    refresh()
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "prefs_save_failed") }
                }
        }
    }

    /** One read receipt; the response carries the refreshed row + remaining unread. */
    fun markRead(id: String) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            notifications.markRead(id)
                .onSuccess { read ->
                    _state.update {
                        it.copy(
                            busy = false,
                            rows = it.rows.map { row -> if (row.id == id) read.notification else row },
                            unread = read.unread,
                            notice = "read",
                        )
                    }
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "notification_read_failed") }
                }
        }
    }

    fun markAllRead() {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            notifications.markAllRead()
                .onSuccess { marked ->
                    _state.update { it.copy(busy = false, notice = "marked", unread = 0) }
                    refresh()
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "notifications_mark_failed") }
                }
        }
    }
}

/**
 * P9-1 notification inbox card (both apps' settings slots). Sections: the inbox
 * (category badge + title + body, per-row read receipt when unread, mark-all),
 * and the preference center (category chips + quiet-hours window with the honest
 * note that quiet hours mute the LIVE push only).
 */
@Composable
fun NotificationsCard(
    modifier: Modifier = Modifier,
    vm: NotificationsViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsState()
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.notif_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "notif_title" },
            )
            Text(
                text = stringResource(R.string.notif_unread, state.unread),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "notif_unread" },
            )
            if (state.loadedOnce && state.rows.isEmpty()) {
                Text(
                    text = stringResource(R.string.notif_empty),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "notif_empty" },
                )
            }
            state.rows.forEachIndexed { index, row ->
                Column(modifier = Modifier.semantics { testTag = "notif_row_$index" }) {
                    Text(
                        text = notificationCategoryLabel(row.category),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "notif_row_cat_$index" },
                    )
                    Text(
                        text = row.title,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { testTag = "notif_row_title_$index" },
                    )
                    Text(
                        text = row.body,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "notif_row_body_$index" },
                    )
                    if (row.readAtEpochSec == null) {
                        OutlinedButton(
                            onClick = { vm.markRead(row.id) },
                            enabled = !state.busy,
                            modifier = Modifier.semantics { testTag = "notif_read_$index" },
                        ) {
                            Text(stringResource(R.string.notif_read_one))
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = vm::markAllRead,
                enabled = !state.busy,
                modifier = Modifier.semantics { testTag = "notif_mark_all" },
            ) {
                Text(stringResource(R.string.notif_mark_all))
            }
            OutlinedButton(
                onClick = vm::refresh,
                enabled = !state.busy,
                modifier = Modifier.semantics { testTag = "notif_reload" },
            ) {
                Text(stringResource(R.string.notif_reload))
            }

            // ---- preference center (D75 full-replace; quiet hours mute LIVE only) ----
            Text(
                text = stringResource(R.string.notif_prefs_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "notif_prefs_title" },
            )
            Text(
                text = stringResource(R.string.notif_quiet_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "notif_quiet_hint" },
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NotificationRepository.CATEGORIES.forEach { category ->
                    FilterChip(
                        selected = category in state.categories,
                        onClick = { vm.toggleCategory(category) },
                        label = { Text(notificationCategoryLabel(category)) },
                        modifier = Modifier.semantics { testTag = "notif_cat_$category" },
                    )
                }
            }
            TextField(
                value = state.quietStart,
                onValueChange = vm::setQuietStart,
                singleLine = true,
                label = { Text(stringResource(R.string.notif_quiet_start)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "notif_quiet_start" },
            )
            TextField(
                value = state.quietEnd,
                onValueChange = vm::setQuietEnd,
                singleLine = true,
                label = { Text(stringResource(R.string.notif_quiet_end)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "notif_quiet_end" },
            )
            Button(
                onClick = vm::savePrefs,
                enabled = !state.busy,
                modifier = Modifier.semantics { testTag = "notif_prefs_save" },
            ) {
                Text(stringResource(R.string.notif_prefs_save))
            }

            if (state.notice != null) {
                Text(
                    text = when (state.notice) {
                        "saved" -> stringResource(R.string.notif_prefs_saved)
                        "marked" -> stringResource(R.string.notif_marked, state.unread)
                        else -> stringResource(R.string.notif_read_done)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "notif_notice" },
                )
            }
            val error = state.error
            when (error) {
                "invalid_categories" -> Text(
                    text = stringResource(R.string.notif_invalid_categories),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "notif_error" },
                )
                "invalid_quiet_hours" -> Text(
                    text = stringResource(R.string.notif_invalid_quiet_hours),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "notif_error" },
                )
                null -> Unit
                else -> Text(
                    text = stringResource(R.string.notif_error, error),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "notif_error" },
                )
            }
            // Server-side failures (offline, auth) get an honest retry; the two
            // client-mirror codes are FORM errors (fix the fields instead).
            if (error != null && error != "invalid_categories" && error != "invalid_quiet_hours") {
                OutlinedButton(
                    onClick = vm::refresh,
                    enabled = !state.busy,
                    modifier = Modifier.semantics { testTag = "notif_retry" },
                ) {
                    Text(stringResource(R.string.notif_reload))
                }
            }
        }
    }
}

/** READ map of the wire category enum to the localized label. */
@Composable
fun notificationCategoryLabel(category: String): String = when (category) {
    "RIDES" -> stringResource(R.string.notif_cat_rides)
    "CHAT" -> stringResource(R.string.notif_cat_chat)
    "SUPPORT" -> stringResource(R.string.notif_cat_support)
    "SAFETY" -> stringResource(R.string.notif_cat_safety)
    else -> category
}
