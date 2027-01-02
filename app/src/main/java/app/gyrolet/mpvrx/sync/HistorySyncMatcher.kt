// SPDX-License-Identifier: AGPL-3.0-or-later
package app.gyrolet.mpvrx.sync

import app.gyrolet.mpvrx.database.entities.PlaybackStateEntity
import app.gyrolet.mpvrx.database.entities.RecentlyPlayedEntity
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.domain.network.NetworkPlaybackUri
import kotlinx.serialization.Serializable
import java.net.URLDecoder
import kotlin.math.abs

private val portableSchemes = setOf("http", "https", "rtmp", "rtmps", "rtsp", "mms", "mmsh", "udp", "rtp")

/**
 * Duration difference allowed when matching two copies of the same local file across devices
 * (containers and scanners occasionally round by a second or two).
 */
internal const val HISTORY_DURATION_TOLERANCE_MS = 2_000L

/**
 * True for a media reference that means the same on every device. Local paths and content URIs do
 * not, and neither do SMB/FTP/SFTP/DLNA entries, which point at a saved connection by this device's
 * own row id. Loopback URLs belong to a player proxy running here.
 */
internal fun isPortableUri(value: String): Boolean {
  val scheme = value.substringBefore("://", "").lowercase()
  if (scheme !in portableSchemes) return false
  val rest = value.substring(scheme.length + 3).lowercase()
  return !(rest.startsWith("127.") || rest.startsWith("localhost") || rest.startsWith("[::1]"))
}

/**
 * Credential-free, device-independent identity for a file on a saved network share.
 * Two devices pointing at the same server and relative path can match and sync it even though
 * their Room `network_connections.id` values differ.
 */
@Serializable
internal data class SyncNetworkRef(
  val protocol: String,
  val host: String,
  val port: Int,
  val username: String,
  val rootPath: String,
  val filePath: String,
) {
  /** Stable string key suitable for tombstones and de-duplication. */
  fun stableKey(): String {
    val normRoot = normalizeNetworkRoot(rootPath)
    val normFile = normalizeNetworkRoot(filePath)
    return "net://$protocol|${host.lowercase()}|$port|$username|$normRoot|$normFile"
  }

  fun matchesConnection(connection: NetworkConnection): Boolean =
    connection.protocol.name.equals(protocol, ignoreCase = true) &&
      connection.host.equals(host, ignoreCase = true) &&
      connection.port == port &&
      connection.username == username &&
      normalizeNetworkRoot(connection.path) == normalizeNetworkRoot(rootPath)
}

internal fun normalizeNetworkRoot(path: String): String =
  runCatching { NetworkPath.from(path).value }.getOrDefault(path.trim().ifEmpty { "/" })

internal fun buildNetworkRef(
  filePath: String,
  connectionsById: Map<Long, NetworkConnection>,
): SyncNetworkRef? {
  val parsed = NetworkPlaybackUri.parse(filePath) ?: return null
  val conn = connectionsById[parsed.connectionId] ?: return null
  if (conn.host.isBlank()) return null
  return SyncNetworkRef(
    protocol = conn.protocol.name,
    host = conn.host.lowercase(),
    port = conn.port,
    username = conn.username,
    rootPath = normalizeNetworkRoot(conn.path),
    filePath = parsed.path.value,
  )
}

/**
 * Extracts the immediate parent folder name from a local path, `file://` URI, `mpvrx-network://`
 * URI, or percent-encoded SAF `content://` document URI. Returns null for root paths, bare file
 * names, or opaque MediaStore IDs that carry no folder information.
 */
internal fun parentFolderName(pathOrUri: String): String? {
  if (pathOrUri.isBlank()) return null
  val rawPath =
    when {
      pathOrUri.startsWith("file://", ignoreCase = true) -> {
        decodeSafely(pathOrUri.removePrefix("file://").substringBefore('?').substringBefore('#'))
      }
      pathOrUri.startsWith("content://", ignoreCase = true) -> {
        val afterAuthority = pathOrUri.substringAfter("://").substringAfter('/', "")
        val decoded = decodeSafely(afterAuthority.substringBefore('?').substringBefore('#'))
        // SAF document IDs often look like "document/primary:Shows/Season 1/01.mp4".
        // Opaque MediaStore URIs like "external/video/media/12345" should not yield "media".
        if (':' !in decoded) return null
        decoded.substringAfterLast(':')
      }
      pathOrUri.startsWith("${NetworkPlaybackUri.SCHEME}://", ignoreCase = true) -> {
        NetworkPlaybackUri.parse(pathOrUri)?.path?.value ?: return null
      }
      pathOrUri.contains("://") -> {
        decodeSafely(pathOrUri.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#'))
      }
      else -> pathOrUri
    }
  val cleaned = rawPath.replace('\\', '/').trimEnd('/')
  val slashIndex = cleaned.lastIndexOf('/')
  if (slashIndex <= 0) return null
  val parent = cleaned.substring(0, slashIndex).substringAfterLast('/').trim()
  return parent.takeIf { it.isNotEmpty() && it != "." && it != ".." }
}

private fun decodeSafely(value: String): String =
  runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

/**
 * Selects the best local [RecentlyPlayedEntity] matching a remote local/non-portable history row
 * without letting two different files that happen to share a `fileName` (e.g.
 * `Season 1/01.mp4` vs `Season 2/01.mp4`) collide.
 *
 * Rules:
 * - A candidate is rejected outright if both sides know a conflicting `parentFolder`, `fileSize`,
 *   or `duration` (beyond [HISTORY_DURATION_TOLERANCE_MS]).
 * - Remaining compatible candidates are ranked by how many distinguishing signals match
 *   (parent folder, file size, duration), with newest `timestamp` breaking ties.
 * - If no compatible candidate exists (every candidate conflicts on at least one signal), returns
 *   null so the wrong folder's entry is never overwritten.
 */
internal fun findBestLocalHistoryMatch(
  remote: RecentlyPlayedEntity,
  remoteParent: String?,
  candidates: List<RecentlyPlayedEntity>,
): RecentlyPlayedEntity? {
  if (candidates.isEmpty()) return null
  val normRemoteParent = remoteParent?.lowercase()?.takeIf { it.isNotEmpty() }

  var best: RecentlyPlayedEntity? = null
  var bestScore = -1
  var bestTimestamp = Long.MIN_VALUE

  for (candidate in candidates) {
    val localParent = parentFolderName(candidate.filePath)?.lowercase()
    var score = 0

    // Hard conflict check on parent folder when both sides know it.
    if (normRemoteParent != null && localParent != null) {
      if (normRemoteParent != localParent) continue
      score += 4
    }

    // Hard conflict check on file size when both sides know it.
    if (remote.fileSize > 0L && candidate.fileSize > 0L) {
      if (remote.fileSize != candidate.fileSize) continue
      score += 2
    }

    // Hard conflict check on duration when both sides know it.
    if (remote.duration > 0L && candidate.duration > 0L) {
      if (abs(remote.duration - candidate.duration) > HISTORY_DURATION_TOLERANCE_MS) continue
      score += 2
    }

    if (score > bestScore || (score == bestScore && candidate.timestamp > bestTimestamp)) {
      best = candidate
      bestScore = score
      bestTimestamp = candidate.timestamp
    }
  }
  return best
}

/**
 * Decides whether a remote [PlaybackStateEntity] should replace the local one during a merge.
 *
 * Priority:
 * 1. If both carry a dedicated [PlaybackStateEntity.updatedAt] timestamp (> 0), newer wins —
 *    so intentionally rewinding or restarting a video on another device beats an older position.
 * 2. Otherwise fall back to the paired [RecentlyPlayedEntity] last-played timestamps when both
 *    sides have one.
 * 3. Failing that, whichever got further (`lastPosition`) wins.
 */
internal fun prefersRemoteResume(
  remote: PlaybackStateEntity,
  local: PlaybackStateEntity,
  remotePlayedAt: Long?,
  localPlayedAt: Long?,
): Boolean =
  when {
    remote.updatedAt > 0L && local.updatedAt > 0L -> remote.updatedAt > local.updatedAt
    remotePlayedAt != null && localPlayedAt != null -> remotePlayedAt > localPlayedAt
    remote.updatedAt > 0L && local.updatedAt == 0L -> true
    else -> remote.lastPosition > local.lastPosition
  }
