package com.craxiom.networksurvey.logging.db.dao

import androidx.room.Dao
import androidx.room.Query
import com.craxiom.networksurvey.logging.db.model.WatchlistEntryEntity
import kotlinx.coroutines.flow.Flow

/**
 * DAO for managing watchlist entries (the networks the user has chosen to watch for).
 */
@Dao
interface WatchlistDao {
    /**
     * Observe all entries, newest first, for the watchlist history screen.
     */
    @Query("SELECT * FROM watchlist_entry ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<WatchlistEntryEntity>>

    /**
     * Observe a single entry by id (null once it is deleted). Backs the sighting-details screen.
     */
    @Query("SELECT * FROM watchlist_entry WHERE id = :id")
    fun observeById(id: Long): Flow<WatchlistEntryEntity?>

    /**
     * Observe only the enabled entries so the detection manager can keep its in-memory snapshot
     * current as the user adds, removes, enables, or disables entries.
     */
    @Query("SELECT * FROM watchlist_entry WHERE enabled = 1")
    fun observeEnabled(): Flow<List<WatchlistEntryEntity>>
}
