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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.network.OtpIssuedDto
import com.ridehailing.core.ui.Mono
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoButtonVariant
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoDisplay
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoInput
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch

/**
 * Board-01 login (the PDF's first screen): the app OPENS here. Phone number + Continue
 * issues a one-time code over the picked channel (sms | telegram | email); the code step
 * verifies and signs in. The demo-fill affordance only appears when the disposable test
 * backend's dev inbox answers (never on a real deployment - honest by construction).
 *
 * NO ViewModel on purpose: this screen is composed directly from setContent, where
 * `hiltViewModel()` falls back to the reflection factory (the Hilt factory only wires
 * through a NavBackStackEntry) and crashes the app at startup (audit 47508827258,
 * NoSuchMethodException on the generated constructor). The auth repository comes
 * through a Hilt EntryPoint; all state is plain composable state.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AuthGateEntryPoint {
    fun authRepository(): AuthRepository
}

/** The two steps of the gate: phone/channel input, then the 6-digit code. */
private enum class GateStage { PHONE, CODE }

@Composable
fun AuthGateScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val auth = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AuthGateEntryPoint::class.java)
            .authRepository()
    }

    var stage by rememberSaveable { mutableStateOf(GateStage.PHONE) }
    var channel by rememberSaveable { mutableStateOf("sms") }
    var phone by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var requestId by rememberSaveable { mutableStateOf<String?>(null) }
    var sentTo by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var demoCode by remember { mutableStateOf<String?>(null) }

    /** sms/telegram target = E.164 phone; email target = the email address. */
    fun target(): String = when (channel) {
        "email" -> email.trim()
        else -> "+377" + phone.replace(" ", "")
    }

    fun requestCode() {
        if (busy) return
        val t = target()
        if (t.isBlank() || (channel == "email" && !t.contains('@'))) return
        busy = true
        error = null
        scope.launch {
            try {
                val issued: OtpIssuedDto = auth.requestOtp(channel, t)
                requestId = issued.requestId
                sentTo = t
                stage = GateStage.CODE
                // Demo convenience (disposable test backend only): pull the code from
                // the dev inbox; null hides the fill button entirely (real deployments).
                demoCode = try {
                    auth.fetchDevOtp(t)
                } catch (_: Throwable) {
                    null
                }
            } catch (e: ApiRequestException) {
                error = e.error.message
            } catch (t: Throwable) {
                error = t.message ?: "otp_unavailable"
            }
            busy = false
        }
    }

    fun verify() {
        val id = requestId ?: return
        if (busy || code.length < 4) return
        busy = true
        error = null
        scope.launch {
            try {
                auth.verifyOtp(requestId = id, code = code)
                // Session write flips the activity's sessionFlow -> the gate unmounts.
            } catch (e: ApiRequestException) {
                error = e.error.message
            } catch (t: Throwable) {
                error = t.message ?: "otp_verify_failed"
            }
            busy = false
        }
    }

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
            if (stage == GateStage.PHONE) {
                if (channel == "email") {
                    MonoInput(
                        value = email,
                        onValueChange = { email = it; error = null },
                        label = stringResource(R.string.gate_email_label),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        isError = error != null,
                        testTag = "gate_email",
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // +377 prefix tile (board-01): surface-2 square left of the input.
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
                                value = phone,
                                onValueChange = {
                                    phone = it.filter { c -> c.isDigit() || c == ' ' }.take(11)
                                    error = null
                                },
                                label = stringResource(R.string.gate_phone_label),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                isError = error != null,
                                testTag = "gate_phone",
                            )
                        }
                    }
                }
                error?.let { ErrorLine(it) }
                MonoButton(
                    text = if (busy) stringResource(R.string.auth_signingIn) else stringResource(R.string.gate_continue),
                    onClick = ::requestCode,
                    enabled = !busy,
                    testTag = "gate_continue",
                )
                Text(
                    text = stringResource(R.string.gate_or),
                    style = MonoCaption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MonoButton(
                        text = stringResource(R.string.gate_telegram),
                        onClick = { channel = "telegram"; error = null },
                        variant = MonoButtonVariant.SECONDARY,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { testTag = "gate_channel_telegram" },
                    )
                    MonoButton(
                        text = stringResource(R.string.gate_email),
                        onClick = { channel = "email"; error = null },
                        variant = MonoButtonVariant.SECONDARY,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { testTag = "gate_channel_email" },
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.gate_code_sent_to, sentTo ?: "-"),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MonoInput(
                    value = code,
                    onValueChange = { code = it.filter { c -> c.isDigit() }.take(6); error = null },
                    label = stringResource(R.string.gate_code_label),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    isError = error != null,
                    testTag = "gate_code",
                )
                error?.let { ErrorLine(it) }
                if (demoCode != null) {
                    MonoButton(
                        text = stringResource(R.string.gate_demo_fill, demoCode ?: ""),
                        onClick = { code = demoCode ?: "" },
                        variant = MonoButtonVariant.SECONDARY,
                        testTag = "gate_demo_code",
                    )
                }
                MonoButton(
                    text = if (busy) stringResource(R.string.auth_signingIn) else stringResource(R.string.gate_verify),
                    onClick = ::verify,
                    enabled = !busy && code.length >= 4,
                    testTag = "gate_verify",
                )
                Text(
                    text = stringResource(R.string.gate_back),
                    style = MonoBodyStrong,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clickable {
                            stage = GateStage.PHONE
                            code = ""
                            requestId = null
                            sentTo = null
                            error = null
                        }
                        .semantics { testTag = "gate_back" },
                )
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
                MonoIcons.Car,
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
