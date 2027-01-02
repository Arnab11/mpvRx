// SPDX-License-Identifier: AGPL-3.0-or-later
package app.gyrolet.mpvrx.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.gyrolet.mpvrx.database.entities.SyncTombstoneEntity

@Dao
interface SyncTombstoneDao {
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(tombstone: SyncTombstoneEntity)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertAll(tombstones: List<SyncTombstoneEntity>)

  @Query("SELECT * FROM sync_tombstones WHERE entityType = :entityType AND entityKey = :entityKey LIMIT 1")
  suspend fun get(
    entityType: String,
    entityKey: String,
  ): SyncTombstoneEntity?

  @Query("SELECT * FROM sync_tombstones ORDER BY deletedAt DESC")
  suspend fun getAll(): List<SyncTombstoneEntity>

  @Query("SELECT * FROM sync_tombstones WHERE deletedAt >= :since ORDER BY deletedAt DESC")
  suspend fun getModifiedSince(since: Long): List<SyncTombstoneEntity>

  @Query("DELETE FROM sync_tombstones WHERE deletedAt < :cutoff")
  suspend fun deleteOlderThan(cutoff: Long)
}
