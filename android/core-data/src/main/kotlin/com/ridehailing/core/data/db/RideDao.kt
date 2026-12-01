package com.ridehailing.core.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * User input -> FTS4 MATCH expression sanitizer. Each whitespace-separated token keeps
 * ONLY its letter/digit characters (Unicode-aware: [Char.isLetterOrDigit]) and becomes a
 * quoted, prefix-matched term ("tok"*). Quotes, stars and boolean keywords (OR/NOT/NEAR,
 * "and") are stripped or neutralized, so user input can never alter MATCH semantics.
 * Empty/whitespace-only or punctuation-only input yields null (caller skips the search).
 */
object FtsQuery {
    fun sanitize(raw: String): String? {
        val tokens = raw.split(Regex("\\s+"))
            .map { it.filter(Char::isLetterOrDigit) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") { "\"$it\"*" }
    }
}

@Dao
interface RideDao {
    @Upsert
    suspend fun upsert(ride: RideEntity)

    @Query("SELECT * FROM rides WHERE rideId = :rideId")
    suspend fun byId(rideId: String): RideEntity?

    @Query("SELECT * FROM rides WHERE serverId = :serverId LIMIT 1")
    suspend fun byServerId(serverId: String): RideEntity?

    @Query("SELECT * FROM rides WHERE rideId = :rideId")
    fun observeById(rideId: String): Flow<RideEntity?>

    @Query("SELECT * FROM rides ORDER BY createdAtMs DESC LIMIT :limit")
    fun history(limit: Int = 50): Flow<List<RideEntity>>

    /**
     * P8-4: the rider's ACTIVE (non-terminal) trips - the multi-trip list. The
     * status set mirrors the server's concurrent-trip count: REQUESTED/ACCEPTED/
     * ARRIVED/IN_PROGRESS collapse onto the local non-terminal enum values
     * (statusFromServer), and OFFERED is a local dispatch state that is
     * non-terminal too. Terminal rides (COMPLETED/CANCELLED) never appear.
     */
    @Query(
        "SELECT * FROM rides WHERE status IN " +
            "('REQUESTED', 'OFFERED', 'ACCEPTED', 'IN_PROGRESS') " +
            "ORDER BY createdAtMs DESC LIMIT :limit",
    )
    fun activeRides(limit: Int = 20): Flow<List<RideEntity>>

    @Query(
        "UPDATE rides SET status = :status, updatedAtMs = :updatedAtMs " +
            "WHERE rideId = :rideId",
    )
    suspend fun updateStatus(rideId: String, status: RideStatus, updatedAtMs: Long)

    /** Caller passes [FtsQuery.sanitize]d input; MATCH on the external-content FTS table. */
    @Query(
        "SELECT rides.* FROM rides JOIN rides_fts ON rides.rowid = rides_fts.rowid " +
            "WHERE rides_fts MATCH :ftsQuery " +
            "ORDER BY rides.createdAtMs DESC LIMIT :limit",
    )
    suspend fun search(ftsQuery: String, limit: Int = 50): List<RideEntity>

    @Query("DELETE FROM rides WHERE rideId = :rideId")
    suspend fun delete(rideId: String)

    /**
     * r49l: wipe EVERY local ride row - the sign-out companion. Trip data is PER-USER:
     * a shared device must never leak the previous user's active trips into the next
     * session's active-trips list (the sharded e2e caught the pollution: a sibling
     * class's leftover ACCEPTED ride grew the bottom-anchored booking column and
     * clipped booking_pickup off-window - run 46495101941).
     */
    @Query("DELETE FROM rides")
    suspend fun clearAll()
}
