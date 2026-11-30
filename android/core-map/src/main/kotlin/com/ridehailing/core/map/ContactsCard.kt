package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import com.ridehailing.core.data.network.EmergencyContactDto
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.safety.SafetyRepository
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
 * P8-6 rider emergency-contacts manager state (the settings-tab card). The SERVER is
 * the authority (cap 5, owner-guarded delete) - the client mirrors ONLY the two
 * value-level rules (invalid_name 1..64 code points, invalid_phone 6..24 digits/+)
 * to refuse garbage before the wire; server answers still win and render VERBATIM
 * (contacts_limit_reached / contact_not_found, B-04).
 */
@HiltViewModel
class ContactsViewModel @Inject constructor(
    private val safety: SafetyRepository,
    private val auth: AuthRepository,
) : ViewModel() {

    data class UiState(
        val contacts: List<EmergencyContactDto> = emptyList(),
        /** Server cap echo (5); surfaced so the rider sees how many slots exist. */
        val limit: Int = SafetyRepository.CONTACTS_LIMIT,
        val name: String = "",
        val phone: String = "",
        val busy: Boolean = false,
        val loadedOnce: Boolean = false,
        /** "invalid_name" | "invalid_phone" (client mirror) or the VERBATIM server error. */
        val error: String? = null,
        /** Local outcome token: "added". */
        val notice: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        refresh()
        // The card composes on the settings tab BEFORE login (auth_required error +
        // retry is honest); when a session appears, reload automatically so the
        // rider never has to tap retry right after signing in.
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
            safety.contacts()
                .onSuccess { list ->
                    _state.update {
                        it.copy(
                            contacts = list.contacts,
                            limit = list.limit,
                            loadedOnce = true,
                            error = null,
                        )
                    }
                }
                .onFailure { t ->
                    _state.update { it.copy(loadedOnce = true, error = t.message ?: "contacts_failed") }
                }
        }
    }

    fun setName(raw: String) = _state.update { it.copy(name = raw, error = null, notice = null) }

    fun setPhone(raw: String) = _state.update { it.copy(phone = raw, error = null, notice = null) }

    /** Add with the client-side mirror FIRST (no network for garbage), then the server. */
    fun add() {
        val s = _state.value
        if (s.busy) return
        if (!SafetyRepository.isValidName(s.name)) {
            _state.update { it.copy(error = "invalid_name") }
            return
        }
        if (!SafetyRepository.isValidPhone(s.phone)) {
            _state.update { it.copy(error = "invalid_phone") }
            return
        }
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            safety.addContact(s.name, s.phone)
                .onSuccess {
                    _state.update { it.copy(busy = false, name = "", phone = "", notice = "added") }
                    refresh()
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "contact_add_failed") }
                }
        }
    }

    fun remove(contactId: String) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, notice = null) }
        viewModelScope.launch {
            safety.removeContact(contactId)
                .onSuccess {
                    _state.update { it.copy(busy = false) }
                    refresh()
                }
                .onFailure { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "contact_remove_failed") }
                }
        }
    }
}

/**
 * P8-6 emergency-contacts manager card (rider settings slot, SessionScreen extraCard).
 * Lists the saved contacts with per-row delete, the honest cap note (the snapshot is
 * shared with the operator ONLY when SOS fires - T-06), and the add form with the
 * client mirror + verbatim server errors.
 */
@Composable
fun ContactsCard(
    modifier: Modifier = Modifier,
    vm: ContactsViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsState()
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.contacts_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "contacts_title" },
            )
            Text(
                text = stringResource(R.string.contacts_cap, state.limit),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "contacts_cap" },
            )
            Text(
                text = stringResource(R.string.contacts_count, state.contacts.size, state.limit),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "contacts_count" },
            )
            if (state.loadedOnce && state.contacts.isEmpty()) {
                Text(
                    text = stringResource(R.string.contacts_empty),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "contacts_empty" },
                )
            }
            state.contacts.forEachIndexed { index, contact ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = contact.name,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.semantics { testTag = "contacts_row_name_$index" },
                        )
                        Text(
                            text = contact.phone,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { testTag = "contacts_row_phone_$index" },
                        )
                    }
                    OutlinedButton(
                        onClick = { vm.remove(contact.id) },
                        enabled = !state.busy,
                        modifier = Modifier.semantics { testTag = "contacts_delete_$index" },
                    ) {
                        Text(stringResource(R.string.contacts_delete))
                    }
                }
            }
            TextField(
                value = state.name,
                onValueChange = vm::setName,
                singleLine = true,
                label = { Text(stringResource(R.string.contacts_name_hint)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "contacts_name" },
            )
            TextField(
                value = state.phone,
                onValueChange = vm::setPhone,
                singleLine = true,
                label = { Text(stringResource(R.string.contacts_phone_hint)) },
                modifier = Modifier.fillMaxWidth().semantics { testTag = "contacts_phone" },
            )
            Button(
                onClick = vm::add,
                enabled = !state.busy,
                modifier = Modifier.semantics { testTag = "contacts_add" },
            ) {
                Text(stringResource(R.string.contacts_add))
            }
            if (state.notice == "added") {
                Text(
                    text = stringResource(R.string.contacts_added),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "contacts_notice" },
                )
            }
            val error = state.error
            when (error) {
                "invalid_name" -> Text(
                    text = stringResource(R.string.contacts_invalid_name),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "contacts_error" },
                )
                "invalid_phone" -> Text(
                    text = stringResource(R.string.contacts_invalid_phone),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "contacts_error" },
                )
                null -> Unit
                else -> Text(
                    text = stringResource(R.string.contacts_error, error),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "contacts_error" },
                )
            }
            // Server-side failures (cap reached, offline, auth) get an honest retry;
            // the two client-mirror codes are FORM errors (fix the fields instead).
            if (error != null && error != "invalid_name" && error != "invalid_phone") {
                OutlinedButton(
                    onClick = vm::refresh,
                    enabled = !state.busy,
                    modifier = Modifier.semantics { testTag = "contacts_retry" },
                ) {
                    Text(stringResource(R.string.contacts_retry))
                }
            }
        }
    }
}
