// SPDX-License-Identifier: AGPL-3.0-or-later
package app.gyrolet.mpvrx.database.entities

import androidx.room.Entity
import kotlinx.serialization.Serializable

/**
 * Records a user-initiated deletion so local network device sync can propagate deletions across
 * paired devices instead of resurrecting deleted history or resume entries on the next merge.
 */
@Serializable
@Entity(
  tableName = "sync_tombstones",
  primaryKeys = ["entityType", "entityKey"],
)
data class SyncTombstoneEntity(
  val entityType: String,
  val entityKey: String,
  val deletedAt: Long,
  val fileName: String = "",
  val parentFolder: String = "",
) {
  companion object {
    const val TYPE_RECENTLY_PLAYED = "recently_played"
    const val TYPE_PLAYBACK_STATE = "playback_state"
  }
}
