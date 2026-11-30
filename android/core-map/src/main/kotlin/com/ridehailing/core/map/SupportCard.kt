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
import com.ridehailing.core.data.network.SupportTicketDetailDto
import com.ridehailing.core.data.network.SupportTicketDto
import com.ridehailing.core.data.support.SupportRepository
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
 * P8-7 rider support-tickets state (the settings-tab card under /v1/support/tickets*).
 * The SERVER is the authority: the 24h first-response SLA is COMPUTED server-side
 * (due = createdAt + 24h; breached only while OPEN past due) and arrives fresh on
 * every read - the UI renders it read-only, never as local state. The client mirrors
 * ONLY the two value-level rules (subject 1..200 cp, message 1..500 cp, both
 * surrogate-aware) to refuse garbage BEFORE the wire; server answers still win and
 * render VERBATIM (invalid_category / ride_not_found / ticket_not_found /
 * ticket_resolved, B-04). A participant reply on an ANSWERED ticket RE-OPENS it
 * (the response arrives with status OPEN - surfaced with an explicit notice); a
 * reply on a RESOLVED ticket is 409 ticket_resolved - the thread sheet hides the
 * reply box entirely once RESOLVED. Contact with operations is TEXT-ONLY by design
 * (D76 skip, B-04 honesty).
 */
@HiltViewModel
class SupportViewModel @Inject constructor(
    private val support: SupportRepository,
    private val auth: AuthRepository,
) : ViewModel() {

    data class UiState(
        val tickets: List<SupportTicketDto> = emptyList(),
        val loadedOnce: Boolean = false,
        val busy: Boolean = false,
        // create form
        val category: String = SupportRepository.CATEGORIES.first(),
        val subject: String = "",
        val body: String = "",
        // thread sheet (inline expansion - the codebase has no sheets/dialogs)
        val detail: SupportTicketDetailDto? = null,
        val reply: String = "",
        /** Local outcome tokens: "created" | "sent" | "reopened". */
        val notice: String? = null,
        /** Client-mirror codes ("invalid_subject" | "invalid_message") or the VERBATIM server error. */
        val error: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        refresh()
        // The card composes on the settings tab BEFORE login (auth_required error +
        // retry is honest); when a session appears, reload automatically - the same
        // contract as ContactsViewModel.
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
            support.myTickets()
                .onSuccess { page ->
                    _state.update {
                        it.copy(tickets = page.tickets, loadedOnce = true, error = null)
                    }
                }
                .onFailure { t ->
                    _state.update {
                        it.copy(loadedOnce = true, error = t.message ?: "support_list_failed")
                    }
                }
        }
    }

    fun setCategory(raw: String) = _state.update { it.copy(category = raw, error = null, notice = null) }

    fun setSubject(raw: String) = _state.update { it.copy(subject = raw, error = null, notice = null) }

    fun setBody(raw: String) = _state.update { it.copy(body = raw, error = null, notice = null) }

    fun setReply(raw: String) = _state.update { it.copy(reply = raw, error = null, notice = null) }

    /** Open the thread sheet (inline): fetch the full detail (404 ticket_not_found verbatim). */
    fun openThread(ticketId: String) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            support.ticket(ticketId)
                .onSuccess { detail ->
                    _state.update { it.copy(busy = false, detail = detail) }
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "support_open_failed") }
                }
        }
    }

    fun closeThread() = _state.update { it.copy(detail = null, reply = "", error = null) }

    /** Create with the client-side mirrors FIRST (no network for garbage), then the server. */
    fun create() {
        val s = _state.value
        if (s.busy) return
        if (!SupportRepository.isValidSubject(s.subject)) {
            _state.update { it.copy(error = "invalid_subject") }
            return
        }
        if (!SupportRepository.isValidMessage(s.body)) {
            _state.update { it.copy(error = "invalid_message") }
            return
        }
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            support.create(s.category, s.subject, s.body)
                .onSuccess {
                    _state.update {
                        it.copy(busy = false, subject = "", body = "", notice = "created")
                    }
                    refresh()
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "support_create_failed") }
                }
        }
    }

    /**
     * Reply inside the open thread: client-gated non-empty, then the wire. On an
     * ANSWERED ticket the reply RE-OPENS it (response status OPEN -> "reopened"
     * notice); on a RESOLVED ticket the server answers 409 ticket_resolved VERBATIM.
     */
    fun sendReply() {
        val s = _state.value
        val detail = s.detail ?: return
        if (s.busy) return
        if (!SupportRepository.isValidMessage(s.reply)) {
            _state.update { it.copy(error = "invalid_message") }
            return
        }
        val wasAnswered = detail.ticket.status == "ANSWERED"
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            support.reply(detail.ticket.id, s.reply)
                .onSuccess { updated ->
                    _state.update {
                        it.copy(
                            busy = false,
                            detail = updated,
                            reply = "",
                            notice = if (wasAnswered && updated.ticket.status == "OPEN") "reopened" else "sent",
                        )
                    }
                    refresh()
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "support_reply_failed") }
                }
        }
    }
}

/**
 * P8-7 support-tickets card (rider settings slot, SessionScreen extraCard - the same
 * slot as ContactsCard). Three sections: my tickets (status chip + read-only computed
 * SLA badge, tap opens the thread), the thread (role badges, reply box hidden on
 * RESOLVED, re-open note on ANSWERED), and the create form (category chips, subject/
 * body counters 200/500 cp, client-mirror validation BEFORE POST, verbatim errors).
 */
@Composable
fun SupportCard(
    modifier: Modifier = Modifier,
    vm: SupportViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsState()
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.support_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "support_title" },
            )
            if (state.loadedOnce && state.tickets.isEmpty() && state.detail == null) {
                Text(
                    text = stringResource(R.string.support_empty),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "support_empty" },
                )
            }
            state.tickets.forEachIndexed { index, ticket ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = ticket.subject,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.semantics { testTag = "support_row_$index" },
                        )
                        Text(
                            text = supportStatusLabel(ticket.status),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { testTag = "support_row_status_$index" },
                        )
                        if (ticket.firstResponseBreached) {
                            Text(
                                text = stringResource(R.string.support_sla_breached),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { testTag = "support_row_sla_$index" },
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { vm.openThread(ticket.id) },
                        enabled = !state.busy,
                        modifier = Modifier.semantics { testTag = "support_open_$index" },
                    ) {
                        Text(stringResource(R.string.support_row_open))
                    }
                }
            }
            OutlinedButton(
                onClick = vm::refresh,
                enabled = !state.busy,
                modifier = Modifier.semantics { testTag = "support_reload" },
            ) {
                Text(stringResource(R.string.support_reload))
            }

            // ---- thread sheet (inline expansion; hidden reply box once RESOLVED) ----
            val detail = state.detail
            if (detail != null) {
                Text(
                    text = stringResource(R.string.support_thread_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { testTag = "support_thread" },
                )
                Text(
                    text = detail.ticket.subject,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { testTag = "support_thread_subject" },
                )
                Text(
                    text = supportStatusLabel(detail.ticket.status),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "support_thread_status" },
                )
                if (detail.ticket.firstResponseBreached) {
                    Text(
                        text = stringResource(R.string.support_sla_breached),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "support_thread_sla" },
                    )
                }
                detail.messages.forEachIndexed { index, message ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = message.senderRole,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { testTag = "support_thread_role_$index" },
                        )
                        Text(
                            text = message.body,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { testTag = "support_thread_msg_$index" },
                        )
                    }
                }
                if (detail.ticket.status == "RESOLVED") {
                    // Terminal state: no reply box, the resolution is shown instead.
                    // Local capture: smart-cast on a cross-module property is forbidden.
                    val resolution = detail.ticket.resolution
                    if (resolution != null) {
                        Text(
                            text = stringResource(R.string.support_resolution, resolution),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { testTag = "support_resolution" },
                        )
                    }
                } else {
                    if (detail.ticket.status == "ANSWERED") {
                        Text(
                            text = stringResource(R.string.support_reopen_note),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { testTag = "support_reopen_note" },
                        )
                    }
                    TextField(
                        value = state.reply,
                        onValueChange = vm::setReply,
                        label = { Text(stringResource(R.string.support_reply_hint)) },
                        modifier = Modifier.fillMaxWidth().semantics { testTag = "support_reply" },
                    )
                    Button(
                        onClick = vm::sendReply,
                        enabled = !state.busy,
                        modifier = Modifier.semantics { testTag = "support_reply_send" },
                    ) {
                        Text(stringResource(R.string.support_reply_send))
                    }
                }
                OutlinedButton(
                    onClick = vm::closeThread,
                    enabled = !state.busy,
                    modifier = Modifier.semantics { testTag = "support_thread_close" },
                ) {
                    Text(stringResource(R.string.support_thread_close))
                }
            }

            // ---- create form (category chips + counters + client-mirror gates) ----
            Text(
                text = stringResource(R.string.support_create_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "support_create_title" },
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SupportRepository.CATEGORIES.forEach { category ->
                    FilterChip(
                        selected = state.category == category,
                        onClick = { vm.setCategory(category) },
                        label = { Text(supportCategoryLabel(category)) },
                        modifier = Modifier.semantics { testTag = "support_cat_$category" },
                    )
                }
            }
            TextField(
                value = state.subject,
                onValueChange = vm::setSubject,
                singleLine = true,
                label = { Text(stringResource(R.string.support_subject_hint)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "support_subject" },
            )
            Text(
                text = stringResource(R.string.support_counter_subject, SupportRepository.countCodePoints(state.subject)),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "support_subject_counter" },
            )
            TextField(
                value = state.body,
                onValueChange = vm::setBody,
                label = { Text(stringResource(R.string.support_body_hint)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "support_body" },
            )
            Text(
                text = stringResource(R.string.support_counter_body, SupportRepository.countCodePoints(state.body)),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "support_body_counter" },
            )
            Button(
                onClick = vm::create,
                enabled = !state.busy,
                modifier = Modifier.semantics { testTag = "support_submit" },
            ) {
                Text(stringResource(R.string.support_submit))
            }

            if (state.notice == "created") {
                Text(
                    text = stringResource(R.string.support_created),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "support_notice" },
                )
            }
            if (state.notice == "sent" || state.notice == "reopened") {
                Text(
                    text = if (state.notice == "reopened") {
                        stringResource(R.string.support_reply_reopened)
                    } else {
                        stringResource(R.string.support_reply_sent)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "support_notice" },
                )
            }
            val error = state.error
            when (error) {
                "invalid_subject" -> Text(
                    text = stringResource(R.string.support_invalid_subject),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "support_error" },
                )
                "invalid_message" -> Text(
                    text = stringResource(R.string.support_invalid_message),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "support_error" },
                )
                null -> Unit
                else -> Text(
                    text = stringResource(R.string.support_error, error),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "support_error" },
                )
            }
        }
    }
}

/** READ map of the wire status enum to the localized label (OPEN | ANSWERED | RESOLVED). */
@Composable
fun supportStatusLabel(status: String): String = when (status) {
    "OPEN" -> stringResource(R.string.support_status_open)
    "ANSWERED" -> stringResource(R.string.support_status_answered)
    "RESOLVED" -> stringResource(R.string.support_status_resolved)
    else -> status
}

/** READ map of the wire category enum to the localized label. */
@Composable
fun supportCategoryLabel(category: String): String = when (category) {
    "ISSUE" -> stringResource(R.string.support_cat_issue)
    "LOST_ITEM" -> stringResource(R.string.support_cat_lost_item)
    "BILLING" -> stringResource(R.string.support_cat_billing)
    "SAFETY" -> stringResource(R.string.support_cat_safety)
    "OTHER" -> stringResource(R.string.support_cat_other)
    else -> category
}
