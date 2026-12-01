package com.ridehailing.backend.security

/**
 * P9-4 security center model (spec admin §security center: fraud signals, login
 * anomalies, GDPR-style data-export/delete per hard constraint 8).
 *
 * ONE append-only queue (SecurityEvent) carries BOTH halves of the surface:
 *  - DETECTION (machine-appended from the auth routes): NEW_DEVICE / NEW_IP /
 *    FAILED_LOGIN_SPIKE - the anomaly list the spec asks for. IP and device-label
 *    values ride the `detail` field; this is the admin-only SECURITY_READ surface
 *    (PII-minimization: never in the event chain, never in client responses).
 *  - WORKFLOW (user- or admin-appended): DOC_RECHECK (admin follow-up requests on
 *    the P6-1 verification queue - the declared-docs re-review itself stays the
 *    VERIFIER flow), DATA_EXPORT_REQUEST / DATA_DELETE_REQUEST (rider privacy
 *    center; hard constraint 8).
 *
 * userId is NULLABLE by design: spike events key on the ATTEMPTED identifier, which
 * may match no account (credential stuffing) - the detail field carries the key.
 *
 * Sightings answer "has THIS user logged in from THIS device label / IP before?"
 * independent of the session DeviceStore (which links sessions, not histories -
 * P1-3). First sighting of a key appends the anomaly event exactly once.
 */
enum class SecurityEventType {
    NEW_DEVICE,
    NEW_IP,
    FAILED_LOGIN_SPIKE,
    DOC_RECHECK,
    DATA_EXPORT_REQUEST,
    DATA_DELETE_REQUEST,
}

enum class SecurityEventStatus { OPEN, RESOLVED }

data class SecurityEvent(
    val id: String,
    val type: SecurityEventType,
    val userId: String?,
    /** Device label / IP / spike key / doc note / request note (type-dependent, PII admin-only). */
    val detail: String?,
    val status: SecurityEventStatus,
    val createdAtEpochSec: Long,
    val resolvedAtEpochSec: Long? = null,
    val resolution: String? = null,
)

/** Persistence port for the security-event queue (D49-style filters, PG impl V21). */
interface SecurityEventStore {
    fun append(event: SecurityEvent): SecurityEvent
    fun findById(id: String): SecurityEvent?
    fun list(status: SecurityEventStatus?, type: SecurityEventType?, userId: String?, limit: Int, offset: Int): List<SecurityEvent>
    fun resolve(id: String, resolution: String, atSec: Long): SecurityEvent?
    /** TRUE when an OPEN event of [type] with detail == [key] exists (spike dedup only). */
    fun hasOpen(type: SecurityEventType, key: String): Boolean
}

/**
 * Persistence port for login sightings keyed (userId, kind, key). [firstSeen]
 * returns TRUE exactly once per new key (first caller wins - the sighting row is
 * the memory), FALSE for every later login from the same key.
 */
interface SecuritySightingStore {
    fun firstSeen(userId: String, kind: String, key: String, atSec: Long): Boolean
}

class InMemorySecurityEventStore : SecurityEventStore {
    private val byId = LinkedHashMap<String, SecurityEvent>()

    @Synchronized
    override fun append(event: SecurityEvent): SecurityEvent {
        byId[event.id] = event
        return event
    }

    @Synchronized
    override fun findById(id: String): SecurityEvent? = byId[id]

    @Synchronized
    override fun list(
        status: SecurityEventStatus?,
        type: SecurityEventType?,
        userId: String?,
        limit: Int,
        offset: Int,
    ): List<SecurityEvent> = byId.values
        .filter { status == null || it.status == status }
        .filter { type == null || it.type == type }
        .filter { userId == null || it.userId == userId }
        .sortedByDescending { it.createdAtEpochSec }
        .drop(offset)
        .take(limit)

    @Synchronized
    override fun resolve(id: String, resolution: String, atSec: Long): SecurityEvent? {
        // Guarded single-winner (the PG UPDATE ... WHERE status = 'OPEN' RETURNING *
        // mirror): an already-RESOLVED row answers null, a re-resolve can never win.
        val current = byId[id] ?: return null
        if (current.status != SecurityEventStatus.OPEN) return null
        val resolved = current.copy(
            status = SecurityEventStatus.RESOLVED,
            resolvedAtEpochSec = atSec,
            resolution = resolution,
        )
        byId[id] = resolved
        return resolved
    }

    @Synchronized
    override fun hasOpen(type: SecurityEventType, key: String): Boolean =
        byId.values.any { it.type == type && it.status == SecurityEventStatus.OPEN && it.detail == key }
}

class InMemorySecuritySightingStore : SecuritySightingStore {
    private val seen = HashSet<Triple<String, String, String>>()

    @Synchronized
    override fun firstSeen(userId: String, kind: String, key: String, atSec: Long): Boolean =
        seen.add(Triple(userId, kind, key))
}

/**
 * Sliding-window failed-login counter (in-memory by design: the spike signal is
 * operational, worst case a recycle resets the window). Key = normalized identifier
 * (trim + lowercase). [record] returns the failure count inside the window AFTER
 * this failure; a successful login for the identifier clears it ([clear]).
 */
class FailedLoginWindow(
    private val windowSeconds: Long = WINDOW_SECONDS,
    private val threshold: Int = THRESHOLD,
    private val clock: () -> Long,
) {
    private val failures = HashMap<String, ArrayDeque<Long>>()

    companion object {
        /** Code constants v1 (no admin config): 5 failures in 10 minutes = spike. */
        const val WINDOW_SECONDS = 600L
        const val THRESHOLD = 5
        fun normalize(identifier: String): String = identifier.trim().lowercase()
    }

    @Synchronized
    fun record(identifier: String): Int {
        val key = normalize(identifier)
        val now = clock()
        val deque = failures.getOrPut(key) { ArrayDeque() }
        while (deque.isNotEmpty() && now - deque.first() > windowSeconds) deque.removeFirst()
        deque.addLast(now)
        return deque.size
    }

    @Synchronized
    fun clear(identifier: String) {
        failures.remove(normalize(identifier))
    }

    fun atThreshold(count: Int): Boolean = count >= threshold
}

/**
 * Auth-side detection facade: the routes call it on login outcomes (B-04: the
 * anomaly signals ride the SAME verbatim outcomes, no extra round-trips). The
 * center never touches tokens or credentials - detection only.
 */
class SecurityCenter(
    private val events: SecurityEventStore,
    private val sightings: SecuritySightingStore,
    private val idGen: () -> String = { com.ridehailing.backend.auth.Ids.newId() },
    private val clock: () -> java.time.Instant = java.time.Instant::now,
) {
    private val window = FailedLoginWindow(clock = { clock().epochSecond })

    companion object {
        const val KIND_DEVICE = "DEVICE"
        const val KIND_IP = "IP"
        const val DETAIL_MAX_CODE_POINTS = 256
        const val NOTE_MAX_CODE_POINTS = 200
    }

    /**
     * Successful auth (password login, OTP login or registration): first sighting of
     * the device label / client IP appends exactly one NEW_DEVICE / NEW_IP event.
     * detail is truncated to DETAIL_MAX (labels are capped at 64 upstream; IPs are
     * short - the cap is belt-and-braces against crafted headers). A successful
     * password login clears that identifier's failure window ([identifier]).
     */
    fun onAuthSuccess(userId: String, identifier: String?, deviceLabel: String?, ip: String?) {
        val atSec = clock().epochSecond
        deviceLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { label ->
            val key = label.take(64)
            if (sightings.firstSeen(userId, KIND_DEVICE, key, atSec)) {
                events.append(
                    SecurityEvent(
                        id = idGen(), type = SecurityEventType.NEW_DEVICE, userId = userId,
                        detail = key.take(DETAIL_MAX_CODE_POINTS),
                        status = SecurityEventStatus.OPEN, createdAtEpochSec = atSec,
                    ),
                )
            }
        }
        ip?.trim()?.takeIf { it.isNotEmpty() }?.let { address ->
            if (sightings.firstSeen(userId, KIND_IP, address.take(DETAIL_MAX_CODE_POINTS), atSec)) {
                events.append(
                    SecurityEvent(
                        id = idGen(), type = SecurityEventType.NEW_IP, userId = userId,
                        detail = address.take(DETAIL_MAX_CODE_POINTS),
                        status = SecurityEventStatus.OPEN, createdAtEpochSec = atSec,
                    ),
                )
            }
        }
        identifier?.let { window.clear(it) }
    }

    /**
     * Wrong-password outcome (invalid_credentials only - a banned/disabled login is
     * NOT a credential-stuffing signal). At THRESHOLD failures inside the window,
     * ONE OPEN FAILED_LOGIN_SPIKE event per identifier while it stays OPEN (dedup
     * matches the OPEN queue by the identifier PREFIX of detail - the event's detail
     * carries the count suffix, so exact-match hasOpen cannot dedup). The attack
     * cannot flood the queue.
     */
    fun onLoginFailure(identifier: String, ip: String?) {
        val count = window.record(identifier)
        if (!window.atThreshold(count)) return
        val key = FailedLoginWindow.normalize(identifier)
        val openSpike = events.list(
            SecurityEventStatus.OPEN, SecurityEventType.FAILED_LOGIN_SPIKE, null, 200, 0,
        ).any { it.detail == key || it.detail?.startsWith("$key x") == true }
        if (openSpike) return
        events.append(
            SecurityEvent(
                id = idGen(), type = SecurityEventType.FAILED_LOGIN_SPIKE, userId = null,
                detail = "$key x$count in ${FailedLoginWindow.WINDOW_SECONDS}s",
                status = SecurityEventStatus.OPEN, createdAtEpochSec = clock().epochSecond,
            ),
        )
    }
}
