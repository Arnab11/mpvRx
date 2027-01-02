// SPDX-License-Identifier: AGPL-3.0-or-later
package app.gyrolet.mpvrx.sync

import android.content.Context
import app.gyrolet.mpvrx.data.network.credentials.NetworkCredentialCipher
import app.gyrolet.mpvrx.database.MpvRxDatabase
import app.gyrolet.mpvrx.database.entities.PlaybackStateEntity
import app.gyrolet.mpvrx.database.entities.PlaylistEntity
import app.gyrolet.mpvrx.database.entities.PlaylistItemEntity
import app.gyrolet.mpvrx.database.entities.RecentlyPlayedEntity
import app.gyrolet.mpvrx.database.entities.SyncTombstoneEntity
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkPlaybackUri
import app.gyrolet.mpvrx.domain.playbackstate.repository.PlaybackStateRepository
import app.gyrolet.mpvrx.preferences.SettingsManager
import app.gyrolet.mpvrx.remote.RemoteControlStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Builds the snapshot this device offers and merges one it receives. A section is offered and
 * accepted only while its toggle is on here, so each device decides for itself what leaves and
 * what comes in. History deletions are propagated via tombstones; other sections only add/update.
 */
internal class DeviceSyncEngine(
  private val context: Context,
  private val database: MpvRxDatabase,
  private val settingsManager: SettingsManager,
  private val playbackStates: PlaybackStateRepository,
  private val cipher: NetworkCredentialCipher,
  private val store: DeviceSyncStore,
  private val tracker: SyncSettingsTracker,
) {
  // Incoming merges from several peers, and a merge started from this device, take turns.
  private val applyLock = Mutex()

  suspend fun buildSnapshot(sinceTimestamp: Long = 0L): SyncSnapshot =
    withContext(Dispatchers.IO) {
      val config = store.load()
      val effectiveSince = sinceTimestamp.coerceAtLeast(0L)
      val tombstoneDao = database.syncTombstoneDao()
      if (config.history) {
        tombstoneDao.deleteOlderThan(System.currentTimeMillis() - TOMBSTONE_RETENTION_MS)
      }

      val connectionsById =
        if (config.history) {
          database.networkConnectionDao().getAllConnectionsIncludingDeleted().associateBy { it.id }
        } else {
          emptyMap()
        }

      val recentRows =
        if (config.history) {
          if (effectiveSince > 0L) {
            database.recentlyPlayedDao().getModifiedSince(effectiveSince)
          } else {
            database.recentlyPlayedDao().getAllForSync()
          }
        } else {
          null
        }

      val stateRows =
        if (config.history) {
          if (effectiveSince > 0L) {
            database.videoDataDao().getModifiedSince(effectiveSince)
          } else {
            playbackStates.getAllPlaybackStates()
          }
        } else {
          null
        }

      val tombstones =
        if (config.history) {
          if (effectiveSince > 0L) {
            tombstoneDao.getModifiedSince(effectiveSince)
          } else {
            tombstoneDao.getAll()
          }
        } else {
          null
        }

      val historyEntries =
        recentRows?.map { row ->
          SyncHistoryEntry(
            entity = row,
            parentFolder = parentFolderName(row.filePath),
            networkRef = buildNetworkRef(row.filePath, connectionsById),
          )
        }

      SyncSnapshot(
        deviceId = RemoteControlStore(context).tvId,
        settingsModifiedAt = if (config.settings) store.settingsModifiedAt else 0L,
        settingsXml =
          if (config.settings) settingsManager.exportForSync(config.credentials).decodeToString() else null,
        playbackStates = stateRows,
        recentlyPlayed = recentRows,
        historyEntries = historyEntries,
        historyTombstones = tombstones,
        sinceTimestamp = effectiveSince,
        playlists = if (config.library) readPlaylists() else null,
        bookmarks =
          if (config.library) {
            database.playbackBookmarkDao().getAllForSync().filter { isPortableUri(it.mediaId) }
          } else {
            null
          },
        connections = if (config.servers) readConnections(config.credentials) else null,
        streams = if (config.servers) database.networkStreamEntryDao().getForSync(STREAM_LIMIT) else null,
      )
    }

  /** Merges [snapshot] into this device. With [overwrite], the incoming version wins every conflict. */
  suspend fun apply(
    snapshot: SyncSnapshot,
    overwrite: Boolean,
  ): SyncSummary =
    applyLock.withLock {
      withContext(Dispatchers.IO) {
        val config = store.load()
        var summary = SyncSummary()
        if (config.settings) summary += applySettings(snapshot, overwrite, config.credentials)
        // Apply servers before history so newly synced connections exist when mapping network history items.
        if (config.servers) summary += applyServers(snapshot, overwrite, config.credentials)
        if (config.history) summary += applyHistory(snapshot, overwrite)
        if (config.library) summary += applyLibrary(snapshot)
        summary
      }
    }

  private suspend fun readPlaylists(): List<SyncPlaylist> {
    val dao = database.playlistDao()
    return dao
      .getAllPlaylists()
      // Xtream playlists hold a device-bound password, and M3U items are fetched again from their source.
      .filterNot { it.isXtreamPlaylist }
      .map { playlist ->
        val items =
          if (playlist.isM3uPlaylist) {
            emptyList()
          } else {
            dao.getPlaylistItems(playlist.id).filter { isPortableUri(it.filePath) }.take(PLAYLIST_ITEM_LIMIT)
          }
        SyncPlaylist(playlist, items)
      }
  }

  private suspend fun readConnections(includeCredentials: Boolean): List<NetworkConnection> =
    database.networkConnectionDao().getAllConnectionsList().map { connection ->
      connection.copy(password = if (includeCredentials) plainPassword(connection.password) else "")
    }

  private fun plainPassword(stored: String): String =
    when {
      stored.isEmpty() -> ""
      cipher.isEncrypted(stored) -> runCatching { cipher.decrypt(stored) }.getOrDefault("")
      else -> stored
    }

  private suspend fun applySettings(
    snapshot: SyncSnapshot,
    overwrite: Boolean,
    includeSecrets: Boolean,
  ): SyncSummary {
    val xml = snapshot.settingsXml ?: return SyncSummary()
    if (!overwrite && snapshot.settingsModifiedAt <= store.settingsModifiedAt) return SyncSummary()
    tracker.ignoreChangesFor(SETTINGS_IGNORE_MS)
    val stats = settingsManager.importFromSync(xml.encodeToByteArray(), includeSecrets).getOrThrow()
    // The two devices now hold the same settings, so they share one timestamp.
    store.settingsModifiedAt = snapshot.settingsModifiedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
    return SyncSummary(settingsApplied = stats.imported > 0)
  }

  private suspend fun applyHistory(
    snapshot: SyncSnapshot,
    overwrite: Boolean,
  ): SyncSummary {
    var changed = 0
    val recentDao = database.recentlyPlayedDao()
    val tombstoneDao = database.syncTombstoneDao()
    val localConnections = database.networkConnectionDao().getAllConnectionsIncludingDeleted()
    val connectionsById = localConnections.associateBy { it.id }

    // 1. Apply incoming deletion tombstones first so deleted items are removed only when the
    //    deletion is newer than the local copy (re-watching afterwards wins).
    for (tombstone in snapshot.historyTombstones.orEmpty()) {
      val existingTombstone = tombstoneDao.get(tombstone.entityType, tombstone.entityKey)
      if (existingTombstone == null || tombstone.deletedAt > existingTombstone.deletedAt) {
        tombstoneDao.upsert(tombstone)
      }
      when (tombstone.entityType) {
        SyncTombstoneEntity.TYPE_PLAYBACK_STATE -> {
          val local = playbackStates.getVideoDataByTitle(tombstone.entityKey) ?: continue
          if (overwrite || tombstone.deletedAt >= local.updatedAt) {
            playbackStates.deleteFromSync(tombstone.entityKey)
            changed++
          }
        }
        SyncTombstoneEntity.TYPE_RECENTLY_PLAYED -> {
          val target = findHistoryRowForTombstone(tombstone, recentDao, connectionsById) ?: continue
          if (overwrite || tombstone.deletedAt >= target.timestamp) {
            recentDao.deleteByFilePath(target.filePath)
            changed++
          }
        }
      }
    }

    val tombstonesByKey =
      tombstoneDao.getAll().associateBy { "${it.entityType}:${it.entityKey}" }

    val incomingEntries =
      snapshot.historyEntries
        ?: snapshot.recentlyPlayed.orEmpty().map { row ->
          SyncHistoryEntry(entity = row, parentFolder = parentFolderName(row.filePath))
        }
    val remoteRecent = incomingEntries.map { it.entity }

    // 2. Apply playback states using dedicated `updatedAt` timestamps when available.
    snapshot.playbackStates?.let { remoteStates ->
      val local = playbackStates.getAllPlaybackStates().associateBy { it.mediaTitle }
      val localPlayed = playedAt(recentDao.getAllForSync())
      val remotePlayed = playedAt(remoteRecent)
      for (remote in remoteStates) {
        val stateTombstone = tombstonesByKey["${SyncTombstoneEntity.TYPE_PLAYBACK_STATE}:${remote.mediaTitle}"]
        if (!overwrite && stateTombstone != null && stateTombstone.deletedAt >= remote.updatedAt) {
          continue
        }
        val current = local[remote.mediaTitle]
        val take =
          current == null ||
            overwrite ||
            prefersRemoteResume(remote, current, remotePlayed[remote.mediaTitle], localPlayed[remote.mediaTitle])
        if (!take) continue
        // External subtitle and audio files are paths on the other device.
        val merged =
          remote.copy(
            externalSubtitles = current?.externalSubtitles.orEmpty(),
            externalAudio = current?.externalAudio.orEmpty(),
          )
        if (merged == current) continue
        playbackStates.upsertFromSync(merged)
        changed++
      }
    }

    // 3. Apply recently played entries:
    //    - Network share refs mapped to local connection id (can insert or exact-update).
    //    - Portable URLs matched by exact filePath (can insert or exact-update).
    //    - Local/non-portable files matched using parent folder, file size, and duration so
    //      different folders with the same filename never collide.
    for (entry in incomingEntries) {
      val remote = entry.entity
      val networkRef = entry.networkRef
      val matchedConnection =
        networkRef?.let { ref ->
          localConnections.firstOrNull { !it.isDeleted && ref.matchesConnection(it) }
        }

      if (networkRef != null && matchedConnection != null) {
        val stableKey = networkRef.stableKey()
        val tombstone = tombstonesByKey["${SyncTombstoneEntity.TYPE_RECENTLY_PLAYED}:$stableKey"]
        if (!overwrite && tombstone != null && tombstone.deletedAt >= remote.timestamp) continue
        val localUri = runCatching { NetworkPlaybackUri.create(matchedConnection.id, networkRef.filePath) }.getOrNull()
        if (localUri != null) {
          if (upsertExactHistory(recentDao, remote.copy(filePath = localUri), overwrite)) changed++
          continue
        }
      }

      if (isPortableUri(remote.filePath)) {
        val tombstone = tombstonesByKey["${SyncTombstoneEntity.TYPE_RECENTLY_PLAYED}:${remote.filePath}"]
        if (!overwrite && tombstone != null && tombstone.deletedAt >= remote.timestamp) continue
        if (upsertExactHistory(recentDao, remote, overwrite)) changed++
      } else {
        val candidates = recentDao.getAllByFileName(remote.fileName)
        val current = findBestLocalHistoryMatch(remote, entry.parentFolder, candidates) ?: continue
        val tombstone = tombstonesByKey["${SyncTombstoneEntity.TYPE_RECENTLY_PLAYED}:${current.filePath}"]
        if (!overwrite && tombstone != null && tombstone.deletedAt >= remote.timestamp) continue
        if (isNewer(remote.timestamp, current.timestamp, overwrite)) {
          recentDao.insert(mergeHistoryMetadata(current, remote))
          changed++
        }
      }
    }
    return SyncSummary(history = changed)
  }

  private suspend fun upsertExactHistory(
    recentDao: app.gyrolet.mpvrx.database.dao.RecentlyPlayedDao,
    remote: RecentlyPlayedEntity,
    overwrite: Boolean,
  ): Boolean {
    val current = recentDao.getByFilePath(remote.filePath)
    return if (current == null) {
      recentDao.insert(remote.copy(id = 0, playlistId = null))
      true
    } else if (isNewer(remote.timestamp, current.timestamp, overwrite)) {
      recentDao.insert(mergeHistoryMetadata(current, remote))
      true
    } else {
      false
    }
  }

  private fun mergeHistoryMetadata(
    current: RecentlyPlayedEntity,
    remote: RecentlyPlayedEntity,
  ): RecentlyPlayedEntity =
    current.copy(
      timestamp = remote.timestamp,
      videoTitle = current.videoTitle ?: remote.videoTitle,
      duration = if (current.duration > 0L) current.duration else remote.duration,
      fileSize = if (current.fileSize > 0L) current.fileSize else remote.fileSize,
      width = if (current.width > 0) current.width else remote.width,
      height = if (current.height > 0) current.height else remote.height,
      artworkUrl = current.artworkUrl ?: remote.artworkUrl,
    )

  private suspend fun findHistoryRowForTombstone(
    tombstone: SyncTombstoneEntity,
    recentDao: app.gyrolet.mpvrx.database.dao.RecentlyPlayedDao,
    connectionsById: Map<Long, NetworkConnection>,
  ): RecentlyPlayedEntity? {
    if (tombstone.entityKey.startsWith("net://")) {
      return recentDao.getAllForSync().firstOrNull { row ->
        buildNetworkRef(row.filePath, connectionsById)?.stableKey() == tombstone.entityKey
      }
    }
    recentDao.getByFilePath(tombstone.entityKey)?.let { return it }
    if (tombstone.fileName.isNotBlank()) {
      val candidates = recentDao.getAllByFileName(tombstone.fileName)
      val stub =
        RecentlyPlayedEntity(
          filePath = tombstone.entityKey,
          fileName = tombstone.fileName,
          timestamp = tombstone.deletedAt,
        )
      return findBestLocalHistoryMatch(stub, tombstone.parentFolder.ifEmpty { null }, candidates)
    }
    return null
  }

  private fun isNewer(
    remote: Long,
    local: Long,
    overwrite: Boolean,
  ): Boolean = if (overwrite) remote != local else remote > local

  private fun playedAt(rows: List<RecentlyPlayedEntity>): Map<String, Long> =
    buildMap {
      for (row in rows) {
        for (key in setOf(row.fileName, row.fileName.substringBeforeLast('.'))) {
          if ((this[key] ?: 0L) < row.timestamp) put(key, row.timestamp)
        }
      }
    }

  private suspend fun applyLibrary(snapshot: SyncSnapshot): SyncSummary {
    var changed = 0
    val playlistDao = database.playlistDao()

    snapshot.playlists?.let { remotePlaylists ->
      val localPlaylists = playlistDao.getAllPlaylists().toMutableList()
      for (remote in remotePlaylists) {
        val playlist = remote.playlist
        if (playlist.isXtreamPlaylist) continue
        val items = remote.items.filter { isPortableUri(it.filePath) }
        val existing =
          localPlaylists.firstOrNull {
            it.name == playlist.name &&
              it.isAudio == playlist.isAudio &&
              it.isM3uPlaylist == playlist.isM3uPlaylist &&
              it.m3uSourceUrl == playlist.m3uSourceUrl
          }
        val target: PlaylistEntity
        if (existing != null) {
          target = existing
        } else {
          // A manual playlist whose entries are all local files would arrive empty.
          if (!playlist.isM3uPlaylist && items.isEmpty()) continue
          val id = playlistDao.insertPlaylist(playlist.copy(id = 0))
          target = playlist.copy(id = id.toInt())
          localPlaylists.add(target)
          changed++
        }
        if (playlist.isM3uPlaylist) continue
        val known = playlistDao.getPlaylistItems(target.id).map { it.filePath }.toSet()
        var position = (playlistDao.getMaxPosition(target.id) ?: -1) + 1
        val added: List<PlaylistItemEntity> =
          items
            .filter { it.filePath !in known }
            .map { it.copy(id = 0, playlistId = target.id, position = position++) }
        if (added.isNotEmpty()) {
          playlistDao.insertPlaylistItems(added)
          playlistDao.updatePlaylist(target.copy(updatedAt = maxOf(target.updatedAt, playlist.updatedAt)))
          changed += added.size
        }
      }
    }

    val bookmarkDao = database.playbackBookmarkDao()
    for (remote in snapshot.bookmarks.orEmpty()) {
      if (remote.bookTrackId != null || !isPortableUri(remote.mediaId)) continue
      if (bookmarkDao.countMatching(remote.mediaId, remote.positionMs, remote.title) == 0) {
        bookmarkDao.add(remote.copy(id = 0, bookTrackId = null))
        changed++
      }
    }
    return SyncSummary(library = changed)
  }

  private suspend fun applyServers(
    snapshot: SyncSnapshot,
    overwrite: Boolean,
    acceptCredentials: Boolean,
  ): SyncSummary {
    var changed = 0
    val connectionDao = database.networkConnectionDao()
    val localConnections = connectionDao.getAllConnectionsIncludingDeleted().toMutableList()
    for (remote in snapshot.connections.orEmpty()) {
      if (remote.host.isBlank()) continue
      val match = localConnections.firstOrNull { it.sameServerAs(remote) }
      val password = if (acceptCredentials && remote.password.isNotEmpty()) cipher.encrypt(remote.password) else ""
      if (match == null) {
        val id =
          connectionDao.insert(
            remote.copy(
              id = 0,
              password = password,
              autoConnect = remote.autoConnect && (remote.isAnonymous || password.isNotEmpty()),
              isDeleted = false,
            ),
          )
        localConnections.add(remote.copy(id = id, password = password))
        changed++
      } else if (!match.isDeleted && password.isNotEmpty() && (match.password.isEmpty() || overwrite)) {
        // A server deleted here stays deleted; an existing one only gains a missing password.
        connectionDao.updateEncryptedPassword(match.id, password)
        changed++
      }
    }

    val streamDao = database.networkStreamEntryDao()
    val remoteStreams = snapshot.streams.orEmpty()
    val localStreams =
      remoteStreams
        .map { it.stableKey }
        .chunked(SQL_VARIABLE_CHUNK)
        .flatMap { streamDao.getByStableKeys(it) }
        .associateBy { it.stableKey }
    for (remote in remoteStreams) {
      val current = localStreams[remote.stableKey]
      if (current != null && !isNewer(remote.updatedAt, current.updatedAt, overwrite)) continue
      // The torrent file index is unique, so an entry can clash with one stored under another key.
      if (runCatching { streamDao.upsert(remote) }.isSuccess) changed++
    }
    return SyncSummary(servers = changed)
  }

  private fun NetworkConnection.sameServerAs(other: NetworkConnection): Boolean =
    protocol == other.protocol &&
      host.equals(other.host, ignoreCase = true) &&
      port == other.port &&
      username == other.username &&
      path == other.path

  private companion object {
    const val STREAM_LIMIT = 500
    const val PLAYLIST_ITEM_LIMIT = 5_000
    const val SQL_VARIABLE_CHUNK = 500
    const val SETTINGS_IGNORE_MS = 3_000L
    const val TOMBSTONE_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L
  }
}
