package com.ridehailing.backend.db

import com.ridehailing.backend.support.SupportMessage
import com.ridehailing.backend.support.SupportStore
import com.ridehailing.backend.support.SupportTicket
import java.sql.Connection
import java.sql.ResultSet

/**
 * P8-7 PG-backed SupportStore (V17 migration: support_tickets + support_messages).
 * Same contract as [com.ridehailing.backend.support.InMemorySupportStore];
 * SupportStoreContractTest runs identical scenarios against both. transition() is a
 * guarded single-winner UPDATE (expected predecessor statuses in the WHERE, RETURNING
 * *) - two racing admins yield exactly one winner (PgSafetyStore pattern).
 */
class PgSupportStore(private val connect: () -> Connection) : SupportStore {

    private fun ResultSet.toTicket(): SupportTicket = SupportTicket(
        id = getString("id"),
        rideId = getString("ride_id"),
        creatorId = getString("creator_id"),
        creatorRole = getString("creator_role"),
        category = getString("category"),
        subject = getString("subject"),
        status = getString("status"),
        resolution = getString("resolution"),
        resolvedBy = getString("resolved_by"),
        resolvedAtEpochSec = getTimestamp("resolved_at")?.time?.div(1000),
        firstResponseAtEpochSec = getTimestamp("first_response_at")?.time?.div(1000),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
        updatedAtEpochSec = getTimestamp("updated_at").time / 1000,
    )

    private fun ResultSet.toMessage(): SupportMessage = SupportMessage(
        id = getString("id"),
        ticketId = getString("ticket_id"),
        senderId = getString("sender_id"),
        senderRole = getString("sender_role"),
        body = getString("body"),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
    )

    override fun insertTicket(ticket: SupportTicket): SupportTicket = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO support_tickets (id, ride_id, creator_id, creator_role, category, subject, status, " +
                "resolution, resolved_by, resolved_at, first_response_at, created_at, updated_at) " +
                "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?::uuid, ?, ?, to_timestamp(?), to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, ticket.id)
            if (ticket.rideId == null) ps.setNull(2, java.sql.Types.VARCHAR) else ps.setString(2, ticket.rideId)
            ps.setString(3, ticket.creatorId)
            ps.setString(4, ticket.creatorRole)
            ps.setString(5, ticket.category)
            ps.setString(6, ticket.subject)
            ps.setString(7, ticket.status)
            if (ticket.resolution == null) ps.setNull(8, java.sql.Types.VARCHAR) else ps.setString(8, ticket.resolution)
            if (ticket.resolvedBy == null) ps.setNull(9, java.sql.Types.VARCHAR) else ps.setString(9, ticket.resolvedBy)
            if (ticket.resolvedAtEpochSec == null) ps.setNull(10, java.sql.Types.TIMESTAMP)
            else ps.setTimestamp(10, java.sql.Timestamp(ticket.resolvedAtEpochSec * 1000))
            if (ticket.firstResponseAtEpochSec == null) ps.setNull(11, java.sql.Types.TIMESTAMP)
            else ps.setTimestamp(11, java.sql.Timestamp(ticket.firstResponseAtEpochSec * 1000))
            ps.setLong(12, ticket.createdAtEpochSec)
            ps.setLong(13, ticket.updatedAtEpochSec)
            ps.executeUpdate()
        }
        ticket
    }

    override fun ticketById(id: String): SupportTicket? = connect().use { c ->
        c.prepareStatement("SELECT * FROM support_tickets WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toTicket() else null }
        }
    }

    override fun listTickets(status: String?, limit: Int, offset: Int): List<SupportTicket> = connect().use { c ->
        val where = if (status != null) "WHERE status = ?" else ""
        c.prepareStatement(
            "SELECT * FROM support_tickets $where ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
        ).use { ps ->
            var i = 1
            if (status != null) ps.setString(i++, status)
            ps.setInt(i++, limit)
            ps.setInt(i, offset)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<SupportTicket>()
                while (rs.next()) out.add(rs.toTicket())
                out
            }
        }
    }

    override fun ticketsOf(creatorId: String, limit: Int, offset: Int): List<SupportTicket> = connect().use { c ->
        c.prepareStatement(
            "SELECT * FROM support_tickets WHERE creator_id = ?::uuid ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
        ).use { ps ->
            ps.setString(1, creatorId)
            ps.setInt(2, limit)
            ps.setInt(3, offset)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<SupportTicket>()
                while (rs.next()) out.add(rs.toTicket())
                out
            }
        }
    }

    override fun transition(
        id: String,
        from: Set<String>,
        to: String,
        firstResponseAtEpochSec: Long?,
        resolution: String?,
        resolvedBy: String?,
        resolvedAtEpochSec: Long?,
        bumpUpdatedAtEpochSec: Long?,
    ): SupportTicket? = connect().use { c ->
        // Guarded single-winner: the predecessor statuses ride in the WHERE.
        val inSql = from.joinToString(",") { "?" }
        c.prepareStatement(
            "UPDATE support_tickets SET status = ?, " +
                "first_response_at = COALESCE(?, first_response_at), " +
                "resolution = COALESCE(?, resolution), " +
                "resolved_by = COALESCE(?::uuid, resolved_by), " +
                "resolved_at = COALESCE(?, resolved_at), " +
                "updated_at = COALESCE(to_timestamp(?), updated_at) " +
                "WHERE id = ?::uuid AND status IN ($inSql) RETURNING *",
        ).use { ps ->
            var i = 1
            ps.setString(i++, to)
            if (firstResponseAtEpochSec == null) ps.setNull(i++, java.sql.Types.TIMESTAMP)
            else ps.setTimestamp(i++, java.sql.Timestamp(firstResponseAtEpochSec * 1000))
            if (resolution == null) ps.setNull(i++, java.sql.Types.VARCHAR) else ps.setString(i++, resolution)
            if (resolvedBy == null) ps.setNull(i++, java.sql.Types.VARCHAR) else ps.setString(i++, resolvedBy)
            if (resolvedAtEpochSec == null) ps.setNull(i++, java.sql.Types.TIMESTAMP)
            else ps.setTimestamp(i++, java.sql.Timestamp(resolvedAtEpochSec * 1000))
            if (bumpUpdatedAtEpochSec == null) ps.setNull(i++, java.sql.Types.DOUBLE)
            // to_timestamp(?) takes DOUBLE PRECISION epoch-sec - a Timestamp here makes
            // PG cast its text form ("1970-01-01 00:33:20+00") to double and fail
            // (invalid input syntax, the r47 CI dispatch run proved it).
            else ps.setLong(i++, bumpUpdatedAtEpochSec)
            ps.setString(i++, id)
            from.forEach { expected -> ps.setString(i++, expected) }
            ps.executeQuery().use { rs -> if (rs.next()) rs.toTicket() else null }
        }
    }

    override fun insertMessage(message: SupportMessage): SupportMessage = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO support_messages (id, ticket_id, sender_id, sender_role, body, created_at) " +
                "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, message.id)
            ps.setString(2, message.ticketId)
            ps.setString(3, message.senderId)
            ps.setString(4, message.senderRole)
            ps.setString(5, message.body)
            ps.setLong(6, message.createdAtEpochSec)
            ps.executeUpdate()
        }
        message
    }

    override fun messages(ticketId: String): List<SupportMessage> = connect().use { c ->
        c.prepareStatement(
            "SELECT * FROM support_messages WHERE ticket_id = ?::uuid ORDER BY created_at, id",
        ).use { ps ->
            ps.setString(1, ticketId)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<SupportMessage>()
                while (rs.next()) out.add(rs.toMessage())
                out
            }
        }
    }
}
