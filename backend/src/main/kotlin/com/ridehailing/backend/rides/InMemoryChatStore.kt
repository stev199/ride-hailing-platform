package com.ridehailing.backend.rides

/**
 * P8-5a in-memory ChatStore (default graph + local tests). Synchronized: the seq
 * assignment (count+1) and the insert are one critical section, so concurrent
 * senders can never collide (the PG store needs the unique-index backstop for the
 * same guarantee - that difference is exactly what the contract test pins).
 */
class InMemoryChatStore : ChatStore {
    private val messages = java.util.Collections.synchronizedList(mutableListOf<ChatMessage>())

    override fun insert(message: ChatMessage): ChatMessage {
        synchronized(messages) {
            // Unique (ride_id, seq) backstop - SAME contract as the PG store's unique
            // index (ChatStoreContractTest pins the throw on both): the loser of a
            // seq race throws and the service maps it to 409 chat_seq_conflict.
            require(messages.none { it.rideId == message.rideId && it.seq == message.seq }) {
                "duplicate (ride_id, seq): ${message.rideId} #${message.seq}"
            }
            messages.add(message)
        }
        return message
    }

    override fun byRide(rideId: String, afterSeq: Long, limit: Int): List<ChatMessage> =
        synchronized(messages) {
            messages.filter { it.rideId == rideId && it.seq > afterSeq }
                .sortedBy { it.seq }
                .take(limit)
        }

    override fun countForRide(rideId: String): Long =
        synchronized(messages) { messages.count { it.rideId == rideId }.toLong() }
}
