package com.ridehailing.backend.db

import com.ridehailing.backend.rides.ScheduledRide
import com.ridehailing.backend.rides.ScheduledRideStatus
import com.ridehailing.backend.rides.ScheduledRideStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P8-3 PG-backed ScheduledRideStore (V10 migration: scheduled_rides). Same contract
 * as [com.ridehailing.backend.rides.InMemoryScheduledRideStore];
 * ScheduledRideStoreContractTest runs identical scenarios against both (in-memory
 * locally, this one on CI's PG container). The dispatch index (status, scheduled_for)
 * is the poller's read path.
 */
class PgScheduledRideStore(private val connect: () -> Connection) : ScheduledRideStore {

    private fun ResultSet.toScheduledRide(): ScheduledRide = ScheduledRide(
        id = getString("id"),
        riderId = getString("rider_id"),
        city = getString("city"),
        rideType = getString("ride_type"),
        paymentMethod = getString("payment_method"),
        note = getString("note"),
        pickupLat = getDouble("pickup_lat"),
        pickupLon = getDouble("pickup_lon"),
        dropoffLat = getDouble("dropoff_lat"),
        dropoffLon = getDouble("dropoff_lon"),
        pickupName = getString("pickup_name"),
        dropoffName = getString("dropoff_name"),
        scheduledForEpochSec = getTimestamp("scheduled_for").time / 1000,
        status = ScheduledRideStatus.valueOf(getString("status")),
        rideId = getString("ride_id"),
        attempts = getInt("attempts"),
        reminderSent = getBoolean("reminder_sent"),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
        updatedAtEpochSec = getTimestamp("updated_at").time / 1000,
    )

    override fun insert(sr: ScheduledRide): ScheduledRide = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO scheduled_rides (id, rider_id, city, ride_type, payment_method, note, " +
                "pickup_lat, pickup_lon, dropoff_lat, dropoff_lon, pickup_name, dropoff_name, " +
                "scheduled_for, status, ride_id, attempts, reminder_sent, created_at, updated_at) " +
                "VALUES (?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, to_timestamp(?), ?, ?::uuid, ?, ?, to_timestamp(?), to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, sr.id)
            ps.setString(2, sr.riderId)
            ps.setString(3, sr.city)
            ps.setString(4, sr.rideType)
            ps.setString(5, sr.paymentMethod)
            ps.setString(6, sr.note)
            ps.setDouble(7, sr.pickupLat)
            ps.setDouble(8, sr.pickupLon)
            ps.setDouble(9, sr.dropoffLat)
            ps.setDouble(10, sr.dropoffLon)
            ps.setString(11, sr.pickupName)
            ps.setString(12, sr.dropoffName)
            ps.setLong(13, sr.scheduledForEpochSec)
            ps.setString(14, sr.status.name)
            ps.setString(15, sr.rideId)
            ps.setInt(16, sr.attempts)
            ps.setBoolean(17, sr.reminderSent)
            ps.setLong(18, sr.createdAtEpochSec)
            ps.setLong(19, sr.updatedAtEpochSec)
            ps.executeUpdate()
        }
        sr
    }

    override fun byId(id: String): ScheduledRide? = connect().use { c ->
        c.prepareStatement("SELECT * FROM scheduled_rides WHERE id = ?::uuid").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toScheduledRide() else null }
        }
    }

    override fun forRider(riderId: String, limit: Int, offset: Int): List<ScheduledRide> = connect().use { c ->
        c.prepareStatement(
            "SELECT * FROM scheduled_rides WHERE rider_id = ?::uuid " +
                "ORDER BY created_at DESC LIMIT ? OFFSET ?",
        ).use { ps ->
            ps.setString(1, riderId)
            ps.setInt(2, limit.coerceIn(1, 100))
            ps.setInt(3, offset.coerceAtLeast(0))
            ps.executeQuery().use { rs ->
                val out = mutableListOf<ScheduledRide>()
                while (rs.next()) out.add(rs.toScheduledRide())
                out
            }
        }
    }

    override fun scheduledUntil(untilEpochSec: Long, limit: Int): List<ScheduledRide> = connect().use { c ->
        c.prepareStatement(
            "SELECT * FROM scheduled_rides WHERE status = 'SCHEDULED' AND scheduled_for <= to_timestamp(?) " +
                "ORDER BY scheduled_for ASC LIMIT ?",
        ).use { ps ->
            ps.setLong(1, untilEpochSec)
            ps.setInt(2, limit)
            ps.executeQuery().use { rs ->
                val out = mutableListOf<ScheduledRide>()
                while (rs.next()) out.add(rs.toScheduledRide())
                out
            }
        }
    }

    override fun updateStatus(
        id: String,
        status: ScheduledRideStatus,
        nowEpochSec: Long,
        rideId: String?,
        attempts: Int?,
        reminderSent: Boolean?,
    ): ScheduledRide? = connect().use { c ->
        // Single UPDATE with COALESCE-style per-column guards: ride_id only on
        // DISPATCHED (the service passes it exactly there), attempts/reminder only
        // when the caller supplies them.
        c.prepareStatement(
            "UPDATE scheduled_rides SET status = ?, ride_id = COALESCE(?::uuid, ride_id), " +
                "attempts = COALESCE(?, attempts), reminder_sent = COALESCE(?, reminder_sent), " +
                "updated_at = to_timestamp(?) WHERE id = ?::uuid",
        ).use { ps ->
            ps.setString(1, status.name)
            ps.setString(2, rideId)
            if (attempts != null) ps.setInt(3, attempts) else ps.setNull(3, java.sql.Types.INTEGER)
            if (reminderSent != null) ps.setBoolean(4, reminderSent) else ps.setNull(4, java.sql.Types.BOOLEAN)
            ps.setLong(5, nowEpochSec)
            ps.setString(6, id)
            val rows = ps.executeUpdate()
            if (rows == 0) return null
        }
        byId(id)
    }

    override fun updatePickupTime(id: String, scheduledForEpochSec: Long, nowEpochSec: Long): ScheduledRide? =
        connect().use { c ->
            c.prepareStatement(
                "UPDATE scheduled_rides SET scheduled_for = to_timestamp(?), updated_at = to_timestamp(?) " +
                    "WHERE id = ?::uuid",
            ).use { ps ->
                ps.setLong(1, scheduledForEpochSec)
                ps.setLong(2, nowEpochSec)
                ps.setString(3, id)
                val rows = ps.executeUpdate()
                if (rows == 0) return null
            }
            byId(id)
        }
}
