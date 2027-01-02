// SPDX-License-Identifier: AGPL-3.0-or-later
package app.gyrolet.mpvrx.sync

import app.gyrolet.mpvrx.database.entities.PlaybackStateEntity
import app.gyrolet.mpvrx.database.entities.RecentlyPlayedEntity
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistorySyncMatcherTest {
  private fun recent(
    path: String,
    name: String = "01.mp4",
    timestamp: Long = 1_000L,
    duration: Long = 0L,
    fileSize: Long = 0L,
  ) = RecentlyPlayedEntity(
    filePath = path,
    fileName = name,
    timestamp = timestamp,
    duration = duration,
    fileSize = fileSize,
  )

  private fun state(
    title: String = "01.mp4",
    position: Int = 100,
    updatedAt: Long = 0L,
  ) = PlaybackStateEntity(
    mediaTitle = title,
    lastPosition = position,
    playbackSpeed = 1.0,
    sid = -1,
    subDelay = 0,
    subSpeed = 1.0,
    aid = -1,
    audioDelay = 0,
    updatedAt = updatedAt,
  )

  @Test
  fun parentFolderNameHandlesLocalFileSafAndOpaqueUris() {
    assertEquals("Season 1", parentFolderName("/storage/emulated/0/Shows/Season 1/01.mp4"))
    assertEquals("Movies", parentFolderName("file:///sdcard/Movies/film.mkv"))
    assertEquals(
      "Season 2",
      parentFolderName("content://com.android.externalstorage.documents/document/primary%3AShows%2FSeason%202%2F01.mp4"),
    )
    assertNull(parentFolderName("content://media/external/video/media/12345"))
    assertNull(parentFolderName("01.mp4"))
    assertNull(parentFolderName("/01.mp4"))
  }

  @Test
  fun sameFilenameInDifferentFoldersDoesNotCollide() {
    val season1 = recent("/videos/Season 1/01.mp4", timestamp = 5_000L, duration = 1_200_000L, fileSize = 500L)
    val season2 = recent("/videos/Season 2/01.mp4", timestamp = 9_000L, duration = 1_200_000L, fileSize = 500L)
    val remoteSeason1 = recent("/other/Season 1/01.mp4", timestamp = 10_000L, duration = 1_200_000L, fileSize = 500L)

    val match = findBestLocalHistoryMatch(remoteSeason1, "Season 1", listOf(season2, season1))
    assertEquals(season1, match)
  }

  @Test
  fun conflictingFolderSizeOrDurationReturnsNull() {
    val local = recent("/videos/Season 2/01.mp4", duration = 1_200_000L, fileSize = 500L)

    val diffFolder = recent("/other/Season 1/01.mp4", duration = 1_200_000L, fileSize = 500L)
    assertNull(findBestLocalHistoryMatch(diffFolder, "Season 1", listOf(local)))

    val diffSize = recent("/other/Season 2/01.mp4", duration = 1_200_000L, fileSize = 999L)
    assertNull(findBestLocalHistoryMatch(diffSize, "Season 2", listOf(local)))

    val diffDuration = recent("/other/Season 2/01.mp4", duration = 1_500_000L, fileSize = 500L)
    assertNull(findBestLocalHistoryMatch(diffDuration, "Season 2", listOf(local)))
  }

  @Test
  fun durationRoundingWithinToleranceStillMatches() {
    val local = recent("/videos/Season 1/01.mp4", duration = 1_200_000L, fileSize = 500L)
    val remote = recent("/other/Season 1/01.mp4", duration = 1_201_500L, fileSize = 500L)

    assertEquals(local, findBestLocalHistoryMatch(remote, "Season 1", listOf(local)))
  }

  @Test
  fun prefersRemoteResumeUsesDedicatedUpdatedAtOverPosition() {
    // User intentionally restarted video on remote device (position 10 < 500, but updatedAt is newer).
    val local = state(position = 500, updatedAt = 1_000L)
    val remote = state(position = 10, updatedAt = 2_000L)

    assertTrue(prefersRemoteResume(remote, local, remotePlayedAt = 1_000L, localPlayedAt = 2_000L))
    assertFalse(prefersRemoteResume(local, remote, remotePlayedAt = 2_000L, localPlayedAt = 1_000L))
  }

  @Test
  fun prefersRemoteResumeFallsBackWhenUpdatedAtMissing() {
    val local = state(position = 100, updatedAt = 0L)
    val remote = state(position = 200, updatedAt = 0L)

    assertTrue(prefersRemoteResume(remote, local, remotePlayedAt = 2_000L, localPlayedAt = 1_000L))
    assertFalse(prefersRemoteResume(remote, local, remotePlayedAt = 500L, localPlayedAt = 1_000L))
    assertTrue(prefersRemoteResume(remote, local, remotePlayedAt = null, localPlayedAt = null))
  }

  @Test
  fun syncNetworkRefMatchesSameServerIgnoringCaseAndConnectionId() {
    val ref =
      SyncNetworkRef(
        protocol = NetworkProtocol.SMB.name,
        host = "nas.local",
        port = 445,
        username = "alice",
        rootPath = "/media",
        filePath = "/Season 1/01.mp4",
      )
    val sameServerOtherId =
      NetworkConnection(
        id = 42L,
        name = "Home NAS",
        protocol = NetworkProtocol.SMB,
        host = "NAS.LOCAL",
        port = 445,
        username = "alice",
        path = "/media/",
      )
    val differentServer = sameServerOtherId.copy(host = "other.local")

    assertTrue(ref.matchesConnection(sameServerOtherId))
    assertFalse(ref.matchesConnection(differentServer))
    assertNotNull(ref.stableKey())
    assertTrue(ref.stableKey().startsWith("net://SMB|nas.local|445|alice|/media|/Season 1/01.mp4"))
  }

  @Test
  fun syncSnapshotBackwardsCompatibleRoundTrip() {
    val oldJson = """{"formatVersion":1,"deviceId":"dev1","recentlyPlayed":[]}"""
    val compressed =
      java.io.ByteArrayOutputStream().use { out ->
        java.util.zip.GZIPOutputStream(out).use { it.write(oldJson.encodeToByteArray()) }
        out.toByteArray()
      }
    val decoded = SyncTransfer.decode(compressed)
    assertEquals("dev1", decoded.deviceId)
    assertNull(decoded.historyEntries)
    assertNull(decoded.historyTombstones)
    assertEquals(0L, decoded.sinceTimestamp)
  }
}
