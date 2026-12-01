package com.ridehailing.backend.db

import com.ridehailing.backend.mesh.MeshGatewayCall
import com.ridehailing.backend.mesh.MeshGatewayCallStore
import com.ridehailing.backend.mesh.MeshOriginKey
import com.ridehailing.backend.mesh.MeshOriginKeyStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * Part C Stage 5 PG-backed mesh stores (V23 migration: mesh_origin_keys +
 * mesh_gateway_calls). Same contracts as the in-memory pair; the store contract
 * test runs identical scenarios against both ports.
 *
 * mesh_gateway_calls.record() is INSERT ... ON CONFLICT (msg_id) DO NOTHING:
 * the durable replay guard - a duplicate msgId returns false exactly like the
 * in-memory port. The partial unique index idx_mesh_origin_keys_active backs
 * the one-active-key-per-owner rotation invariant.
 */
class PgMeshOriginKeyStore(private val connect: () -> Connection) : MeshOriginKeyStore {

    private fun ResultSet.toKey(): MeshOriginKey = MeshOriginKey(
        ownerId = getString("owner_id"),
        publicKeyRaw = getString("public_key_raw").hexToBytes(),
        sealingKeyRaw = getString("sealing_key_raw").hexToBytes(),
        epoch = getInt("epoch"),
        revoked = getBoolean("revoked"),
        registeredAtEpochSec = getTimestamp("registered_at").time / 1000,
    )

    override fun register(key: MeshOriginKey): Unit = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO mesh_origin_keys (owner_id, public_key_raw, sealing_key_raw, epoch, revoked, registered_at) " +
                "VALUES (?, ?, ?, ?, ?, to_timestamp(?)) ON CONFLICT (owner_id, epoch) DO UPDATE SET " +
                "public_key_raw = EXCLUDED.public_key_raw, sealing_key_raw = EXCLUDED.sealing_key_raw, revoked = EXCLUDED.revoked",
        ).use { ps ->
            ps.setString(1, key.ownerId)
            ps.setString(2, key.publicKeyRaw.toHex())
            ps.setString(3, key.sealingKeyRaw.toHex())
            ps.setInt(4, key.epoch)
            ps.setBoolean(5, key.revoked)
            ps.setLong(6, key.registeredAtEpochSec)
            ps.executeUpdate()
        }
        // Rotation: older epochs for the same owner flip revoked.
        c.prepareStatement(
            "UPDATE mesh_origin_keys SET revoked = TRUE WHERE owner_id = ? AND epoch < ? AND revoked = FALSE",
        ).use { ps ->
            ps.setString(1, key.ownerId)
            ps.setInt(2, key.epoch)
            ps.executeUpdate()
        }
    }

    override fun find(ownerId: String, epoch: Int): MeshOriginKey? = connect().use { c ->
        c.prepareStatement("SELECT * FROM mesh_origin_keys WHERE owner_id = ? AND epoch = ?").use { ps ->
            ps.setString(1, ownerId)
            ps.setInt(2, epoch)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toKey() else null }
        }
    }

    override fun findLatest(ownerId: String): MeshOriginKey? = connect().use { c ->
        c.prepareStatement("SELECT * FROM mesh_origin_keys WHERE owner_id = ? ORDER BY epoch DESC LIMIT 1").use { ps ->
            ps.setString(1, ownerId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toKey() else null }
        }
    }

    override fun revoke(ownerId: String): Unit = connect().use { c ->
        c.prepareStatement("UPDATE mesh_origin_keys SET revoked = TRUE WHERE owner_id = ? AND revoked = FALSE").use { ps ->
            ps.setString(1, ownerId)
            ps.executeUpdate()
        }
    }

    override fun all(): List<MeshOriginKey> = connect().use { c ->
        c.prepareStatement("SELECT * FROM mesh_origin_keys ORDER BY owner_id, epoch DESC").use { ps ->
            ps.executeQuery().use { rs ->
                val out = ArrayList<MeshOriginKey>()
                while (rs.next()) out.add(rs.toKey())
                out
            }
        }
    }
}

class PgMeshGatewayCallStore(private val connect: () -> Connection) : MeshGatewayCallStore {

    private fun ResultSet.toCall(): MeshGatewayCall = MeshGatewayCall(
        id = getString("id"),
        msgId = getString("msg_id"),
        originChannel = getString("origin_channel"),
        gatewayId = getString("gateway_id"),
        hopCount = getInt("hop_count"),
        path = getArray("path")?.array?.let { arr ->
            (arr as Array<*>).mapNotNull { it as? String }
        } ?: emptyList(),
        retries = getInt("retries"),
        failovers = getInt("failovers"),
        rideId = getString("ride_id"),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
    )

    override fun record(call: MeshGatewayCall): Boolean = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO mesh_gateway_calls (id, msg_id, origin_channel, gateway_id, hop_count, path, retries, failovers, ride_id, created_at) " +
                "VALUES (?::uuid, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::uuid, to_timestamp(?)) ON CONFLICT (msg_id) DO NOTHING",
        ).use { ps ->
            ps.setString(1, call.id)
            ps.setString(2, call.msgId)
            ps.setString(3, call.originChannel)
            ps.setString(4, call.gatewayId)
            ps.setInt(5, call.hopCount)
            // path is a JSON array of hex strings (no escaping needed).
            ps.setString(6, call.path.joinToString(",", "[", "]") { "\"$it\"" })
            ps.setInt(7, call.retries)
            ps.setInt(8, call.failovers)
            if (call.rideId == null) ps.setNull(9, java.sql.Types.VARCHAR) else ps.setString(9, call.rideId)
            ps.setLong(10, call.createdAtEpochSec)
            ps.executeUpdate() == 1
        }
    }

    override fun list(limit: Int, offset: Int): List<MeshGatewayCall> = connect().use { c ->
        c.prepareStatement("SELECT * FROM mesh_gateway_calls ORDER BY created_at DESC, id LIMIT ? OFFSET ?").use { ps ->
            ps.setInt(1, limit)
            ps.setInt(2, offset)
            ps.executeQuery().use { rs ->
                val out = ArrayList<MeshGatewayCall>()
                while (rs.next()) out.add(rs.toCall())
                out
            }
        }
    }

    override fun byId(id: String): MeshGatewayCall? = connect().use { c ->
        c.prepareStatement("SELECT * FROM mesh_gateway_calls WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toCall() else null }
        }
    }

    override fun count(): Int = connect().use { c ->
        c.prepareStatement("SELECT COUNT(*) FROM mesh_gateway_calls").use { ps ->
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    }
}

private fun String.hexToBytes(): ByteArray {
    val clean = this
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    return out
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
