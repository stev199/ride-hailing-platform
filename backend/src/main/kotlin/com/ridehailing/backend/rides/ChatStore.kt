package com.ridehailing.backend.rides

/**
 * P8-5a chat model + store port (RatingsStore pattern: in-memory default, PG-backed
 * via com.ridehailing.backend.db.PgChatStore - ChatStoreContractTest runs the shared
 * scenarios against BOTH).
 *
 * One message row per rider<->driver exchange on a ride. `seq` is per-ride 1..N
 * monotonic (unique(ride_id, seq) in PG is the concurrency backstop): clients pull
 * incrementally with afterSeq, which is also what the WS gateway (P8-5b) replays
 * from on reconnect. The SERVICE owns validation (participant guard, terminal-ride
 * refusal, 1..500 code-point body); the store persists and orders.
 */
data class ChatMessage(
    val id: String,
    val rideId: String,
    val senderId: String,
    /** RIDER or DRIVER (the participant roles only - admins read, never send). */
    val senderRole: String,
    /** Per-ride 1..N monotonic (service assigns count+1; the unique index backstops). */
    val seq: Long,
    /** Already trimmed by the service; 1..500 code points. */
    val body: String,
    val createdAtEpochSec: Long,
)

interface ChatStore {
    /** Insert one message. A unique (ride_id, seq) violation throws - the service maps it to 409 chat_seq_conflict. */
    fun insert(message: ChatMessage): ChatMessage

    /** Messages of one ride with seq > afterSeq, chain order (oldest first), capped. */
    fun byRide(rideId: String, afterSeq: Long, limit: Int): List<ChatMessage>

    /** Current message count for one ride (the service derives the next seq). */
    fun countForRide(rideId: String): Long
}
