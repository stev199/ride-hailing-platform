package com.ridehailing.backend.db

import com.ridehailing.backend.rides.Rating
import com.ridehailing.backend.rides.RatingAggregate
import com.ridehailing.backend.rides.RatingsStore
import java.sql.Connection
import java.sql.ResultSet

/**
 * P8-2 PG-backed RatingsStore (V9 migration: ride_ratings). Same contract as
 * [com.ridehailing.backend.rides.InMemoryRatingsStore]; RatingsReportsStoreContractTest
 * runs identical scenarios against both (in-memory locally, this one on CI's PG
 * container). The unique (ride_id, rater_id) index is the hard backstop behind the
 * service's already_rated pre-check.
 */
class PgRatingsStore(private val connect: () -> Connection) : RatingsStore {

    private fun ResultSet.toRating(): Rating = Rating(
        id = getString("id"),
        rideId = getString("ride_id"),
        raterId = getString("rater_id"),
        raterRole = getString("rater_role"),
        rateeId = getString("ratee_id"),
        stars = getInt("stars"),
        comment = getString("comment"),
        tipMinor = getLong("tip_minor"),
        createdAtEpochSec = getTimestamp("created_at").time / 1000,
    )

    override fun insert(rating: Rating): Rating = connect().use { c ->
        c.prepareStatement(
            "INSERT INTO ride_ratings (id, ride_id, rater_id, rater_role, ratee_id, stars, comment, tip_minor, created_at) " +
                "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?::uuid, ?, ?, ?, to_timestamp(?))",
        ).use { ps ->
            ps.setString(1, rating.id)
            ps.setString(2, rating.rideId)
            ps.setString(3, rating.raterId)
            ps.setString(4, rating.raterRole)
            ps.setString(5, rating.rateeId)
            ps.setInt(6, rating.stars)
            ps.setString(7, rating.comment)
            ps.setLong(8, rating.tipMinor)
            ps.setLong(9, rating.createdAtEpochSec)
            ps.executeUpdate()
        }
        rating
    }

    override fun byRideAndRater(rideId: String, raterId: String): Rating? = connect().use { c ->
        c.prepareStatement("SELECT * FROM ride_ratings WHERE ride_id = ?::uuid AND rater_id = ?::uuid").use { ps ->
            ps.setString(1, rideId)
            ps.setString(2, raterId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toRating() else null }
        }
    }

    override fun aggregateForRatee(rateeId: String): RatingAggregate = connect().use { c ->
        c.prepareStatement(
            "SELECT COUNT(*) AS cnt, COALESCE(SUM(stars), 0) AS total FROM ride_ratings WHERE ratee_id = ?::uuid",
        ).use { ps ->
            ps.setString(1, rateeId)
            ps.executeQuery().use { rs ->
                rs.next()
                RatingAggregate(count = rs.getLong("cnt"), sumStars = rs.getLong("total"))
            }
        }
    }
}
