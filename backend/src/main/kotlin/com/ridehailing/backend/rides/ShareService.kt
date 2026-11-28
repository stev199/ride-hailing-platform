package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User

/**
 * P8-5c trip share (spec "trip sharing link"): a participant mints ONE opaque
 * share token per ride (idempotent); the PUBLIC GET /v1/share/{token} answers a
 * PII-FREE snapshot - status, city, ride type, stop NAMES, timestamps. NEVER in
 * the snapshot: rider/driver ids, coordinates, note text, quote/money fields
 * (the token is a bearer secret anyone with the link can read - the snapshot
 * stays useless for stalking or price profiling; pinned by tests).
 *
 * Minting: participant-only (403 not_your_ride), any ride state (sharing a
 * COMPLETED trip's memory is fine; the snapshot stays read-only). The token is
 * 32 hex chars (SecureRandom) - not the ride id, not enumerable.
 */
class ShareService(
    private val rides: RideStore,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
    private val eventRecorder: EventRecorder? = null,
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    sealed class MintResult {
        data class Minted(val token: String) : MintResult()
        data class Error(val status: Int, val code: String) : MintResult()
    }

    /** The public snapshot - exactly the fields a share viewer may see. */
    data class SharedTrip(
        val status: String,
        val city: String,
        val rideType: String,
        val pickupName: String?,
        val dropoffName: String?,
        val createdAtEpochSec: Long,
        val updatedAtEpochSec: Long,
    )

    private fun participantOrAdmin(ride: Ride, userId: String, isAdmin: Boolean): Boolean =
        ride.riderId == userId ||
            (ride.driverId != null && ride.driverId == userId) ||
            isAdmin

    fun mintShare(user: User, rideId: String): MintResult {
        val ride = rides.byId(rideId) ?: return MintResult.Error(404, "ride_not_found")
        if (!participantOrAdmin(ride, user.id, user.role.isAdmin)) {
            return MintResult.Error(403, "not_your_ride")
        }
        val existing = ride.shareToken
        if (existing != null) return MintResult.Minted(existing)
        val token = newShareToken()
        val updated = rides.ensureShareToken(rideId, token)
            ?: return MintResult.Error(404, "ride_not_found")
        eventRecorder?.append(
            "ride.shared",
            mapOf("rideId" to rideId, "byRole" to user.role.name),
        )
        return MintResult.Minted(updated.shareToken ?: token)
    }

    fun snapshot(token: String): SharedTrip? {
        val ride = rides.byShareToken(token) ?: return null
        return SharedTrip(
            status = ride.status.name,
            city = ride.city,
            rideType = ride.rideType,
            pickupName = ride.pickupName,
            dropoffName = ride.dropoffName,
            createdAtEpochSec = ride.createdAtEpochSec,
            updatedAtEpochSec = ride.updatedAtEpochSec,
        )
    }

    /** 128-bit opaque token (SecureRandom hex) - not the ride id, not enumerable. */
    private fun newShareToken(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
