package com.ridehailing.core.data.network

import com.ridehailing.core.data.prefs.Session
import com.ridehailing.core.data.prefs.SessionStore
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Auth repository (P2-4): password login against POST /v1/auth/login/password, single-
 * flight refresh (rotating refresh token - reuse revokes the family, so EVERY refresh
 * must go through the mutex), best-effort logout that always clears local state.
 * Tokens live in the SessionStore (P2-1c); the repository is the ONLY writer.
 */
@Singleton
class AuthRepository @Inject constructor(
    @ApiClient private val client: HttpClient,
    private val sessionStore: SessionStore,
) {
    private val refreshMutex = Mutex()

    val sessionFlow: Flow<Session> = sessionStore.sessionFlow

    suspend fun currentSession(): Session = sessionStore.sessionFlow.first()

    suspend fun accessToken(): String? = currentSession().accessToken?.takeIf { it.isNotEmpty() }

    /**
     * PDF board-01 login flow (phone number + Continue): issue a one-time code over the
     * given channel. Returns the request id the verify step echoes back.
     */
    suspend fun requestOtp(channel: String, target: String, locale: String? = null): OtpIssuedDto =
        client.postTyped(
            "/v1/auth/otp/request",
            OtpIssueRequestDto(channel = channel, target = target.trim(), locale = locale),
        )

    /** Verify the one-time code: signs the user in (or registers-when-unknown, `created`). */
    suspend fun verifyOtp(requestId: String, code: String, displayName: String? = null): UserDto {
        val success = client.postTyped<AuthSuccessDto>(
            "/v1/auth/otp/verify",
            OtpVerifyRequestDto(requestId = requestId, code = code.trim(), displayName = displayName),
        )
        saveSession(success)
        return success.user
    }

    /**
     * Demo convenience (disposable seeded test backend only): fetch the dev-inbox code
     * for a target. The route lives under /test/ (test profile only) - production OTP
     * adapters never expose received codes, so the button simply disappears on a real
     * deployment. NOTE: the bare /otp/latest path serves the admin SPA catch-all, so
     * the /test/ prefix is REQUIRED.
     */
    suspend fun fetchDevOtp(target: String): String? =
        try {
            client.getTyped<OtpLatestDto>("/test/otp/latest?target=${android.net.Uri.encode(target.trim())}").code
        } catch (_: Exception) {
            null
        }

    /** Shared session write for both login paths (password + OTP verify). */
    private suspend fun saveSession(success: AuthSuccessDto) {
        sessionStore.save(
            Session(
                accessToken = success.tokens.accessToken,
                refreshToken = success.tokens.refreshToken,
                userId = success.user.id,
                phone = success.user.phone,
                displayName = success.user.displayName,
            ),
        )
    }

    /** Login (or register-when-unknown, backend `created` flag is part of AuthSuccess). */
    suspend fun login(identifier: String, password: String): UserDto {
        val success = client.postTyped<AuthSuccessDto>(
            "/v1/auth/login/password",
            PasswordLoginRequest(identifier = identifier.trim(), password = password),
        )
        saveSession(success)
        return success.user
    }

    /**
     * Rotate the token pair (single-flight). Returns false ONLY when the session is gone
     * (401 = family revoked by reuse detection or server-side logout); other errors throw.
     */
    suspend fun refreshOnce(): Boolean = refreshMutex.withLock {
        val session = currentSession()
        val refreshToken = session.refreshToken?.takeIf { it.isNotEmpty() } ?: return@withLock false
        try {
            val refreshed = client.postTyped<RefreshedDto>(
                "/v1/auth/refresh",
                RefreshRequest(refreshToken = refreshToken),
            )
            sessionStore.save(
                session.copy(
                    accessToken = refreshed.tokens.accessToken,
                    refreshToken = refreshed.tokens.refreshToken,
                ),
            )
            true
        } catch (e: ApiRequestException) {
            if (e.error.httpStatus == HttpStatusCode.Unauthorized.value) {
                // consumed refresh token -> family revoked (B-04/D35); sign the user out
                sessionStore.clear()
                false
            } else {
                throw e
            }
        }
    }

    /** Best-effort family revocation; local session is ALWAYS cleared afterwards. */
    suspend fun logout() {
        val session = currentSession()
        try {
            session.refreshToken?.takeIf { it.isNotEmpty() }?.let {
                client.postTyped<Unit>("/v1/auth/logout", LogoutRequest(refreshToken = it))
            }
        } catch (_: Exception) {
            // server unreachable / already revoked - local sign-out proceeds regardless
        }
        sessionStore.clear()
    }
}
