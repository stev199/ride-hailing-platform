package com.ridehailing.backend.db

import com.ridehailing.backend.rides.EmergencyContact
import com.ridehailing.backend.rides.EmergencyContactStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P8-6 PG-backed EmergencyContactStore (V15 migration: emergency_contacts). Same
 * contract as [com.ridehailing.backend.rides.InMemoryEmergencyContactStore];
 * SafetyStoreContractTest runs identical scenarios against both. delete() is
 * OWNER-GUARDED in the WHERE (id AND user_id) so a racing/foreign delete can never
 * remove another user's contact.
 */
class PgEmergencyContactStore(private val connect: () -> Connection) : EmergencyContactStore {

    private fun ResultSet.toContact(): EmergencyContact = EmergencyContact(
        id = getString("id"),
        userId = getString("user_id"),
        name = getString("name"),
        phone = getString("phone"),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
    )

    override fun insert(contact: EmergencyContact): EmergencyContact = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO emergency_contacts (id, user_id, name, phone, created_at) " +
                "VALUES (?::uuid, ?::uuid, ?, ?, to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, contact.id)
            ps.setString(2, contact.userId)
            ps.setString(3, contact.name)
            ps.setString(4, contact.phone)
            ps.setLong(5, contact.createdAtEpochSec)
            ps.executeUpdate()
        }
        contact
    }

    override fun byId(id: String): EmergencyContact? = connect().use { c ->
        c.prepareStatement("SELECT * FROM emergency_contacts WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toContact() else null }
        }
    }

    override fun list(userId: String): List<EmergencyContact> = connect().use { c ->
        c.prepareStatement(
            "SELECT * FROM emergency_contacts WHERE user_id = ?::uuid ORDER BY created_at, id",
        ).use { ps ->
            ps.setString(1, userId)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<EmergencyContact>()
                while (rs.next()) out.add(rs.toContact())
                out
            }
        }
    }

    override fun delete(userId: String, id: String): Boolean = connect().use { c ->
        c.prepareStatement(
            "DELETE FROM emergency_contacts WHERE id = ?::uuid AND user_id = ?::uuid",
        ).use { ps ->
            ps.setString(1, id)
            ps.setString(2, userId)
            ps.executeUpdate() > 0
        }
    }
}
