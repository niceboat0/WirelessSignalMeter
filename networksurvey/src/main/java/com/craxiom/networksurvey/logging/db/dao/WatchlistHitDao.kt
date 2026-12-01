package com.craxiom.networksurvey.logging.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.craxiom.networksurvey.logging.db.model.WatchlistGroupSummary
import com.craxiom.networksurvey.logging.db.model.WatchlistHitEntity
import kotlinx.coroutines.flow.Flow

/**
 * DAO for the watchlist "Seen" history (the log of past detections).
 */
@Dao
interface WatchlistHitDao {
    @Insert
    suspend fun insert(hit: WatchlistHitEntity): Long

    /**
     * Observe only the located hits (those with a recorded position), newest first, for the history
     * map. Filtering in SQL keeps the loaded rows and work down versus loading the whole table.
     */
    @Query("SELECT * FROM watchlist_hit WHERE latitude IS NOT NULL AND longitude IS NOT NULL ORDER BY timestamp DESC")
    fun observeLocated(): Flow<List<WatchlistHitEntity>>

    /**
     * Observe the history for a single entry, newest first.
     */
    @Query("SELECT * FROM watchlist_hit WHERE entryId = :entryId ORDER BY timestamp DESC")
    fun observeForEntry(entryId: Long): Flow<List<WatchlistHitEntity>>

    /**
     * Observe a per-entry aggregate (sighting count, strongest signal, most recent time) in a single
     * grouped query. Every column is an aggregate, so count and time always come from the same
     * emission (no transient mismatch). A row exists only for entries that have at least one hit, which
     * the history screen relies on to omit never-seen networks.
     */
    @Query("SELECT entryId AS entryId, COUNT(*) AS sightings, MAX(rssi) AS bestRssi, MAX(timestamp) AS lastSeen FROM watchlist_hit GROUP BY entryId")
    fun observeGroupSummaries(): Flow<List<WatchlistGroupSummary>>

    @Query("DELETE FROM watchlist_hit")
    suspend fun clearAll()

    /**
     * Delete every hit for a single entry. Backs the "clear this network's history" action on the
     * sighting-details screen (leaves the watched entry in place).
     */
    @Query("DELETE FROM watchlist_hit WHERE entryId = :entryId")
    suspend fun deleteForEntry(entryId: Long)

    /**
     * Delete history rows older than the given cutoff (milliseconds since epoch).
     *
     * @return the number of deleted rows.
     */
    @Query("DELETE FROM watchlist_hit WHERE timestamp < :cutoff")
    suspend fun pruneOlderThan(cutoff: Long): Int
}
