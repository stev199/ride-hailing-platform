package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.lengthInCodePoints

/**
 * P8-5a rider<->driver chat (spec "in-app chat" live-trip comms):
 *
 * - send: PARTICIPANT-ONLY (403 not_your_ride - same guard class as ratings; a
 *   chat is only ever possible on a ride where the assignment/booking existed),
 *   ride must be NON-TERMINAL (409 chat_not_allowed - post-ride communication is
 *   the reports flow's job, A-16), body trimmed 1..500 CODE POINTS (400
 *   chat_empty / chat_too_long, round-37 rule). seq = store count + 1; a lost
 *   insert race (unique(ride_id, seq)) surfaces as 409 chat_seq_conflict and the
 *   client retries (the retry recomputes the seq - idempotent for the sender).
 *   Event chat.message {rideId, senderId, seq}.
 * - transcript: incremental pull (afterSeq) - the transport for v1 is polling;
 *   the WS gateway (P8-5b) replays the SAME rows on reconnect, so persistence is
 *   the source of truth, not the socket.
 *
 * Honest scope (recorded in the openapi description + BACKLOG): admins read the
 * transcript in the trip timeline (TRIPS_READ) but never send; there is no
 * typing/_delivery receipt in v1.
 */
class ChatService(
    private val rides: RideStore,
    private val chat: ChatStore,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
    private val eventRecorder: EventRecorder? = null,
) {
    fun interface EventRecorder {
        fun append(type: String, payload: Map<String, String?>)
    }

    sealed class SendResult {
        data class Sent(val message: ChatMessage) : SendResult()
        data class Error(val status: Int, val code: String) : SendResult()
    }

    /** RIDER when [userId] books the ride, DRIVER when assigned, null otherwise (403 not_your_ride). */
    private fun participantRoleOf(ride: Ride, userId: String): String? = when {
        ride.riderId == userId -> Role.RIDER.name
        ride.driverId != null && ride.driverId == userId -> Role.DRIVER.name
        else -> null
    }

    fun send(sender: User, rideId: String, body: String): SendResult {
        val ride = rides.byId(rideId) ?: return SendResult.Error(404, "ride_not_found")
        val role = participantRoleOf(ride, sender.id) ?: return SendResult.Error(403, "not_your_ride")
        if (ride.status.terminal) return SendResult.Error(409, "chat_not_allowed")
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return SendResult.Error(400, "chat_empty")
        if (trimmed.lengthInCodePoints() > MAX_CHAT_CHARS) return SendResult.Error(400, "chat_too_long")

        val now = clock()
        val message = try {
            chat.insert(
                ChatMessage(
                    id = com.ridehailing.backend.auth.Ids.newId(),
                    rideId = rideId,
                    senderId = sender.id,
                    senderRole = role,
                    seq = chat.countForRide(rideId) + 1,
                    body = trimmed,
                    createdAtEpochSec = now.epochSecond,
                ),
            )
        } catch (_: Exception) {
            // Unique (ride_id, seq) race lost - the client retries with a fresh seq.
            return SendResult.Error(409, "chat_seq_conflict")
        }
        eventRecorder?.append(
            "chat.message",
            mapOf(
                "rideId" to rideId,
                "senderId" to sender.id,
                "senderRole" to role,
                "seq" to message.seq.toString(),
            ),
        )
        return SendResult.Sent(message)
    }

    /** Incremental transcript pull (participants via the routes; admins via the trip detail). */
    fun transcript(rideId: String, afterSeq: Long, limit: Int): List<ChatMessage> =
        chat.byRide(rideId, afterSeq, limit.coerceIn(1, MAX_TRANSCRIPT_LIMIT))

    /**
     * READ guard for the transcript route: null = unknown ride (404), false =
     * non-participant (403), true = participant (proceed).
     */
    fun canRead(user: User, rideId: String): Boolean? {
        val ride = rides.byId(rideId) ?: return null
        return participantRoleOf(ride, user.id) != null
    }

    companion object {
        /** Openapi ChatSend.body maxLength (code points, round-37). */
        const val MAX_CHAT_CHARS = 500

        /** Openapi chat GET limit cap. */
        const val MAX_TRANSCRIPT_LIMIT = 500
    }
}
