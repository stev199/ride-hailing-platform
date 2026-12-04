package com.ridehailing.core.map

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One-shot reachability probe for the self-hosted style origin (phone-fix 2026-12).
 *
 * The phone builds bake a TEMPORARY tunnel URL into MAP_STYLE_URL; when the tunnel dies
 * the old code kept loading the dead style forever and the rider saw a blank map. Before
 * the first style load, [alive] HEAD-probes the origin's TileJSON/data endpoint with a
 * short timeout: dead -> MapScreen renders the SAME bundled mono style against the
 * PUBLIC OpenFreeMap endpoints (MapConfig.FALLBACK_*) so the map works wherever the
 * device has internet. Deterministic - no dependency on MapLibre style-error callbacks.
 *
 * The verdict is cached per data URL for [CACHE_TTL_MS] so tab switches don't re-probe,
 * and the probe never throws (any failure = "not alive").
 */
object StyleOriginProbe {

    private const val CACHE_TTL_MS: Long = 60_000L
    private const val CONNECT_TIMEOUT_MS: Int = 2_500
    private const val READ_TIMEOUT_MS: Int = 2_500

    private val mutex = Mutex()
    private var cachedKey: String? = null
    private var cachedAlive: Boolean = false
    private var cachedAtMs: Long = 0L

    suspend fun alive(dataUrl: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        mutex.withLock {
            if (cachedKey == dataUrl && nowMs - cachedAtMs < CACHE_TTL_MS) return cachedAlive
        }
        val verdict = withContext(Dispatchers.IO) { probe(dataUrl) }
        mutex.withLock {
            cachedKey = dataUrl
            cachedAlive = verdict
            cachedAtMs = nowMs
        }
        return verdict
    }

    /** Visible for tests: pure HTTP verdict, no cache. Never throws. */
    fun probe(dataUrl: String): Boolean = try {
        val conn = URL(dataUrl).openConnection() as HttpURLConnection
        conn.requestMethod = "HEAD"
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        val ok = conn.responseCode in 200..299
        conn.disconnect()
        ok
    } catch (_: Throwable) {
        false
    }
}
