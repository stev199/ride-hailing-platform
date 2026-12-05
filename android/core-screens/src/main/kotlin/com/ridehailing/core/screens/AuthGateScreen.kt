package com.ridehailing.core.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.OtpIssuedDto
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoDisplay
import com.ridehailing.core.ui.MonoInput
import com.ridehailing.core.ui.Mono
import com.ridehailing.core.ui.MonoIcons
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Board-01 login (the PDF's first screen): the app OPENS here. Phone number + Continue
 * issues a one-time code over the picked channel (sms | telegram | email); the code step
 * verifies and signs in. The demo-fill affordance only appears when the disposable test
 * backend's dev inbox answers (never on a real deployment - honest by construction).
 */
class AuthGateViewModel @Inject constructor(
    private val auth: AuthRepository,
) : ViewModel() {

    enum class Stage { PHONE, CODE }

    data class UiState(
        val stage: Stage = Stage.PHONE,
        val channel: String = "sms",
        val phone: String = "",
        val email: String = "",
        val code: String = "",
        val requestId: String? = null,
        val sentTo: String? = null,
        val busy: Boolean = false,
        val error: String? = null,
    ) {
        /** sms/telegram target = E.164 phone; email target = the email address. */
        val target: String
            get() = when (channel) {
                "email" -> email.trim()
                else -> "+213" + phone.replace(" ", "")
            }
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun onPhone(value: String) = _state.update {
        it.copy(phone = value.filter { c -> c.isDigit() || c == ' ' }.take(11), error = null)
    }

    fun onEmail(value: String) = _state.update { it.copy(email = value.trim(), error = null) }

    fun onCode(value: String) = _state.update {
        it.copy(code = value.filter { c -> c.isDigit() }.take(6), error = null)
    }

    /** "or continue with" buttons: switch the delivery channel (input adapts). */
    fun selectChannel(channel: String) = _state.update { it.copy(channel = channel, error = null) }

    fun backToPhone() = _state.update {
        it.copy(stage = Stage.PHONE, code = "", requestId = null, sentTo = null, error = null)
    }

    /** Continue: issue the one-time code over the picked channel. */
    fun requestCode() {
        val s = _state.value
        if (s.busy) return
        val target = s.target
        if (target.isBlank() || (s.channel == "email" && !target.contains('@'))) {
            _state.update { it.copy(error = null) }
            return
        }
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val issued: OtpIssuedDto = auth.requestOtp(s.channel, target)
                _state.update {
                    it.copy(busy = false, stage = Stage.CODE, requestId = issued.requestId, sentTo = target)
                }
            } catch (e: com.ridehailing.core.data.network.ApiRequestException) {
                _state.update { it.copy(busy = false, error = e.error.message) }
            } catch (t: Throwable) {
                _state.update { it.copy(busy = false, error = t.message ?: "otp_unavailable") }
            }
        }
    }

    /** Verify: signs in (or registers a rider when the identifier is new). */
    fun verify() {
        val s = _state.value
        if (s.busy || s.requestId == null || s.code.length < 4) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                auth.verifyOtp(requestId = s.requestId!!, code = s.code)
                // Session write flips the activity's sessionFlow -> the gate unmounts.
                _state.update { it.copy(busy = false) }
            } catch (e: com.ridehailing.core.data.network.ApiRequestException) {
                _state.update { it.copy(busy = false, error = e.error.message) }
            } catch (t: Throwable) {
                _state.update { it.copy(busy = false, error = t.message ?: "otp_verify_failed") }
            }
        }
    }

    /**
     * Demo-only: pull the code from the disposable backend's dev inbox (test profile
     * route GET /otp/latest). null -> the caller hides the affordance entirely.
     */
    fun fetchDemoCode(onResult: (String?) -> Unit) {
        val s = _state.value
        viewModelScope.launch {
            val code = try {
                auth.fetchDevOtp(s.target)
            } catch (_: Throwable) {
                null
            }
            onResult(code)
        }
    }
}

@Composable
fun AuthGateScreen(
    vm: AuthGateViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding(),
    ) {
        GateHero()
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.stage == AuthGateViewModel.Stage.PHONE) {
                PhoneStep(state = state, vm = vm)
            } else {
                CodeStep(state = state, vm = vm)
            }
            Text(
                text = stringResource(R.string.auth_legal_note),
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PhoneStep(state: AuthGateViewModel.UiState, vm: AuthGateViewModel) {
    if (state.channel == "email") {
        MonoInput(
            value = state.email,
            onValueChange = vm::onEmail,
            label = stringResource(R.string.gate_email_label),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            isError = state.error != null,
            testTag = "gate_email",
        )
    } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // +213 prefix tile (board-01): surface-2 square left of the input.
            Surface(
                shape = RoundedCornerShape(Mono.Radius.button.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.semantics { testTag = "gate_prefix" },
            ) {
                Text(
                    text = stringResource(R.string.gate_phone_prefix),
                    style = MonoBodyStrong,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp),
                )
            }
            Box(Modifier.weight(1f)) {
                MonoInput(
                    value = state.phone,
                    onValueChange = vm::onPhone,
                    label = stringResource(R.string.gate_phone_label),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    isError = state.error != null,
                    testTag = "gate_phone",
                )
            }
        }
    }
    state.error?.let { ErrorLine(it) }
    MonoButton(
        text = if (state.busy) stringResource(R.string.auth_signingIn) else stringResource(R.string.gate_continue),
        onClick = vm::requestCode,
        enabled = !state.busy,
        testTag = "gate_continue",
    )
    Text(
        text = stringResource(R.string.gate_or),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth(),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MonoButton(
            text = stringResource(R.string.gate_telegram),
            onClick = { vm.selectChannel("telegram") },
            variant = com.ridehailing.core.ui.MonoButtonVariant.SECONDARY,
            modifier = Modifier.weight(1f).semantics { testTag = "gate_channel_telegram" },
        )
        MonoButton(
            text = stringResource(R.string.gate_email),
            onClick = { vm.selectChannel("email") },
            variant = com.ridehailing.core.ui.MonoButtonVariant.SECONDARY,
            modifier = Modifier.weight(1f).semantics { testTag = "gate_channel_email" },
        )
    }
}

@Composable
private fun CodeStep(state: AuthGateViewModel.UiState, vm: AuthGateViewModel) {
    Text(
        text = stringResource(R.string.gate_code_sent_to, state.sentTo ?: "-"),
        style = MonoBody,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    MonoInput(
        value = state.code,
        onValueChange = vm::onCode,
        label = stringResource(R.string.gate_code_label),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        isError = state.error != null,
        testTag = "gate_code",
    )
    state.error?.let { ErrorLine(it) }
    // Demo affordance: only when the disposable test backend's dev inbox answers.
    var demoCode by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.requestId) {
        vm.fetchDemoCode { demoCode = it }
    }
    if (demoCode != null) {
        MonoButton(
            text = stringResource(R.string.gate_demo_fill, demoCode ?: ""),
            onClick = { vm.onCode(demoCode ?: "") },
            variant = com.ridehailing.core.ui.MonoButtonVariant.SECONDARY,
            testTag = "gate_demo_code",
        )
    }
    MonoButton(
        text = if (state.busy) stringResource(R.string.auth_signingIn) else stringResource(R.string.gate_verify),
        onClick = vm::verify,
        enabled = !state.busy && state.code.length >= 4,
        testTag = "gate_verify",
    )
    Text(
        text = stringResource(R.string.gate_back),
        style = MonoBodyStrong,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .padding(top = 4.dp)
            .clickable { vm.backToPhone() }
            .semantics { testTag = "gate_back" },
    )
}

@Composable
private fun ErrorLine(message: String) {
    Text(
        text = message,
        style = MonoBody,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { testTag = "gate_error" },
    )
}

/** Board-01 hero: the dark block bleeding to the top edge with the car glyph. */
@Composable
private fun GateHero() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(bottomStart = 32.dp, bottomEnd = 32.dp))
            .background(MaterialTheme.colorScheme.primary)
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 28.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center,
        ) {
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
