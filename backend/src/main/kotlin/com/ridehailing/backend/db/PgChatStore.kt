package com.ridehailing.backend.db

import com.ridehailing.backend.rides.ChatMessage
import com.ridehailing.backend.rides.ChatStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P8-5a PG-backed ChatStore (V12 migration: chat_messages). Same contract as
 * com.ridehailing.backend.rides.InMemoryChatStore; ChatStoreContractTest runs
 * identical scenarios against both (in-memory locally, this one on CI's PG
 * container). The unique (ride_id, seq) index is the hard backstop behind the
 * service's count+1 seq assignment: two racing senders cannot both land - the
 * loser's insert throws and the service maps it to 409 chat_seq_conflict.
 */
class PgChatStore(private val connect: () -> Connection) : ChatStore {

    private fun ResultSet.toMessage(): ChatMessage = ChatMessage(
        id = getString("id"),
        rideId = getString("ride_id"),
        senderId = getString("sender_id"),
        senderRole = getString("sender_role"),
        seq = getLong("seq"),
        body = getString("body"),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
    )

    override fun insert(message: ChatMessage): ChatMessage = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO chat_messages (id, ride_id, sender_id, sender_role, seq, body, created_at) " +
                "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, ?, to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, message.id)
            ps.setString(2, message.rideId)
            ps.setString(3, message.senderId)
            ps.setString(4, message.senderRole)
            ps.setLong(5, message.seq)
            ps.setString(6, message.body)
            ps.setLong(7, message.createdAtEpochSec)
            ps.executeUpdate()
        }
        message
    }

    override fun byRide(rideId: String, afterSeq: Long, limit: Int): List<ChatMessage> = connect().use { c ->
        c.prepareStatement(
            "SELECT * FROM chat_messages WHERE ride_id = ?::uuid AND seq > ? ORDER BY seq ASC LIMIT ?",
        ).use { ps ->
            ps.setString(1, rideId)
            ps.setLong(2, afterSeq)
            ps.setInt(3, limit)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<ChatMessage>()
                while (rs.next()) out.add(rs.toMessage())
                out
            }
        }
    }

    override fun countForRide(rideId: String): Long = connect().use { c ->
        c.prepareStatement("SELECT COUNT(*) AS cnt FROM chat_messages WHERE ride_id = ?::uuid").use { ps ->
            ps.setString(1, rideId)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.getLong("cnt")
            }
        }
    }
}
