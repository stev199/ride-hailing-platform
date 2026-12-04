package com.ridehailing.core.data.network

import com.ridehailing.core.data.prefs.SettingsDataStore
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Durable-URL design (2026-12): quick-tunnel hostnames die with their runner job, so
 * the phone builds resolve the CURRENT backend at startup from the STABLE
 * phone-backend branch file (raw.githubusercontent, pinned in BuildConfig as
 * BACKEND_URL_BOOTSTRAP). [current] feeds [ApiClientFactory]'s per-request
 * DefaultRequest AND [com.ridehailing.core.data.di.NetworkModule.resolveBaseUrl];
 * the last-good value is persisted so a restart without connectivity still reaches
 * the most recent backend. Dev builds (empty bootstrap) never touch this path.
 */
object BackendUrl {
    /** Live override; null = use the baked BuildConfig base. @Volatile: read per request. */
    @Volatile
    var current: String? = null
}

/** Pure URL picker (JVM-tested): first non-blank line must be a plain http(s) URL. */
fun pickBackendUrl(body: String?): String? = body
    ?.trim()
    ?.lineSequence()
    ?.firstOrNull { it.isNotBlank() }
    ?.trim()
    ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

@Singleton
class BackendUrlResolver @Inject constructor(
    @ApiClient private val client: HttpClient,
    @SettingsDataStore private val dataStore: DataStore<Preferences>,
) {
    private object Keys {
        val lastGood = stringPreferencesKey("backend.url.last_good")
    }

    suspend fun lastGoodUrl(): String? = dataStore.data.first()[Keys.lastGood]
        .takeIf { !it.isNullOrEmpty() }

    /**
     * Fetch the bootstrap file; on a valid URL: publish to [BackendUrl.current] and
     * persist as last-good. Returns the URL actually in effect (null = keep baked).
     * Never throws - a dead bootstrap leaves the previous value untouched.
     */
    suspend fun refresh(bootstrapUrl: String?): String? {
        if (bootstrapUrl.isNullOrBlank()) return null
        return try {
            val body = withContext(Dispatchers.IO) {
                client.get(bootstrapUrl.trim()).bodyAsText()
            }
            val url = pickBackendUrl(body) ?: return null
            BackendUrl.current = url
            dataStore.edit { it[Keys.lastGood] = url }
            url
        } catch (_: Throwable) {
            null
        }
    }
}
