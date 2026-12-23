// SoundCloudStream.kt

package com.mochyy.mochymusic.importer

import com.mochyy.mochymusic.module.catalog.CatalogArtistRef
import com.mochyy.mochymusic.module.catalog.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URLEncoder

/** resolves direct playable audio streams and synthetic `sc:` ids for SoundCloud tracks */
object SoundCloudStream {
    const val PREFIX = "sc:"
    const val PROVIDER_ID = "soundcloud"
    const val PROVIDER_NAME = "SoundCloud"

    private const val API = "https://api-v2.soundcloud.com"
    private const val SOURCE_ID_PREFIX = "soundcloud:track:"
    private const val STREAM_CACHE_TTL_MS = 15L * 60L * 1000L
    private const val MAX_CACHE_ENTRIES = 128
    private val NUMERIC_ID_REGEX = Regex("""^\d+$""")

    private data class CachedStream(val stream: ResolvedStream, val expiresAtMs: Long)

    private val streamCache = java.util.concurrent.ConcurrentHashMap<String, CachedStream>()

    val playbackHeaders: Map<String, String> = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
    )

    data class TrackRef(val trackId: String, val secretToken: String? = null)

    data class TranscodingCandidate(
        val url: String,
        val protocol: String,
        val mimeType: String,
        val quality: String?,
        val snipped: Boolean,
    )

    data class ResolvedStream(
        val url: String,
        val isHls: Boolean,
        val codec: String?,
        val qualityLabel: String,
        val mimeType: String?,
        val isSnipped: Boolean = false,
    )

    fun invalidate(mediaId: String) {
        streamCache.remove("$mediaId|true")
        streamCache.remove("$mediaId|false")
    }

    fun isSoundCloudId(mediaId: String?): Boolean = mediaId != null && parseMediaId(mediaId) != null

    fun mediaId(trackId: String, secretToken: String? = null): String =
        if (secretToken.isNullOrBlank()) "$PREFIX$trackId" else "$PREFIX$trackId:$secretToken"

    fun parseMediaId(mediaId: String): TrackRef? {
        if (!mediaId.startsWith(PREFIX)) return null
        val rest = mediaId.removePrefix(PREFIX)
        val parts = rest.split(':', limit = 2)
        val id = parts.getOrNull(0) ?: return null
        if (!NUMERIC_ID_REGEX.matches(id)) return null
        val secret = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
        return TrackRef(trackId = id, secretToken = secret)
    }

    fun fromSourceId(sourceId: String?): TrackRef? {
        if (sourceId == null || !sourceId.startsWith(SOURCE_ID_PREFIX)) return null
        val rest = sourceId.removePrefix(SOURCE_ID_PREFIX)
        val parts = rest.split(':', limit = 2)
        val id = parts.getOrNull(0) ?: return null
        if (!NUMERIC_ID_REGEX.matches(id)) return null
        val secret = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
        return TrackRef(trackId = id, secretToken = secret)
    }

    fun toFallbackSongItem(track: ImportedTrack): SongItem? {
        val ref = fromSourceId(track.sourceId) ?: return null
        return SongItem(
            id = mediaId(ref.trackId, ref.secretToken),
            title = track.title,
            artists = TrackMatcher.splitArtists(track.artist).map { CatalogArtistRef(name = it, id = null) },
            album = null,
            duration = track.durationMs?.let { (it / 1000).toInt() }?.takeIf { it > 0 },
            thumbnail = track.thumbnailUrl.orEmpty(),
        )
    }

    internal fun selectTranscodings(trackObj: JsonObject, allowHls: Boolean = true): List<TranscodingCandidate> {
        val transcodings = trackObj["media"].obj()?.get("transcodings").array()
        return transcodings.mapNotNull { element ->
            val entry = element.obj() ?: return@mapNotNull null
            val url = entry.string("url")?.takeIf {
                it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
            } ?: return@mapNotNull null
            val format = entry["format"].obj()
            val protocol = format?.string("protocol")?.lowercase() ?: return@mapNotNull null
            if (protocol != "progressive" && protocol != "hls") return@mapNotNull null
            if (!allowHls && protocol != "progressive") return@mapNotNull null
            val mimeType = format.string("mime_type").orEmpty()
            val quality = entry.string("quality")?.lowercase()
            val snipped = (entry["snipped"] as? JsonPrimitive)?.booleanOrNull == true
            TranscodingCandidate(
                url = url,
                protocol = protocol,
                mimeType = mimeType,
                quality = quality,
                snipped = snipped,
            )
        }.sortedByDescending { scoreCandidate(it) }
    }

    private fun scoreCandidate(candidate: TranscodingCandidate): Int {
        val mimeLower = candidate.mimeType.lowercase()
        val base = if (!candidate.snipped) 1000 else 0
        val legacyMpegUrlPenalty = if ("mpegurl" in mimeLower) -500 else 0
        val qualityScore = when (candidate.quality) {
            "hq" -> 300
            "sq" -> 200
            "lq" -> 100
            else -> 0
        }
        val formatScore = when {
            candidate.protocol == "progressive" -> 40
            candidate.protocol == "hls" && ("mp4" in mimeLower || "aac" in mimeLower) -> 30
            candidate.protocol == "hls" && ("ogg" in mimeLower || "opus" in mimeLower) -> 20
            candidate.protocol == "hls" && "mpeg" in mimeLower && "mpegurl" !in mimeLower -> 10
            else -> 0
        }
        return base + legacyMpegUrlPenalty + qualityScore + formatScore
    }

    suspend fun resolve(mediaId: String, allowHls: Boolean = true): ResolvedStream? {
        val ref = parseMediaId(mediaId) ?: return null
        val cacheKey = "$mediaId|$allowHls"
        val now = System.currentTimeMillis()
        streamCache[cacheKey]?.takeIf { it.expiresAtMs > now }?.let { return it.stream }
        val endpoint = buildString {
            append("$API/tracks/${ref.trackId}")
            if (!ref.secretToken.isNullOrBlank()) {
                append("?secret_token=${URLEncoder.encode(ref.secretToken, "UTF-8")}")
            }
        }
        val trackObj = SoundCloudLink.api(endpoint) as? JsonObject ?: return null
        val trackAuth = trackObj.string("track_authorization")?.takeIf { it.isNotBlank() }

        for (candidate in selectTranscodings(trackObj, allowHls)) {
            val resolveUrl = buildString {
                append(candidate.url)
                if (trackAuth != null) {
                    append(if ('?' in candidate.url) '&' else '?')
                    append("track_authorization=${URLEncoder.encode(trackAuth, "UTF-8")}")
                }
            }
            val res = try {
                SoundCloudLink.api(resolveUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            val streamUrl = (res as? JsonObject)?.string("url")?.takeIf {
                it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
            } ?: continue
            val mimeLower = candidate.mimeType.lowercase()
            val codec = when {
                "mp4a.40.5" in mimeLower || "mp4a.40.29" in mimeLower -> "HE-AAC"
                "mp4" in mimeLower || "aac" in mimeLower -> "AAC"
                "opus" in mimeLower || "ogg" in mimeLower -> "OPUS"
                "mpeg" in mimeLower -> "MP3"
                else -> null
            }
            val qualityLabel = buildList {
                if (codec != null) add(codec)
                if (candidate.quality == "hq") add("HQ")
                if (candidate.snipped) add("Preview")
            }.joinToString(" ").ifEmpty { if (candidate.protocol == "hls") "HLS" else "Audio" }
            val resolved = ResolvedStream(
                url = streamUrl,
                isHls = candidate.protocol == "hls",
                codec = codec,
                qualityLabel = qualityLabel,
                mimeType = candidate.mimeType.ifBlank { null },
                isSnipped = candidate.snipped,
            )
            val cacheNow = System.currentTimeMillis()
            if (streamCache.size >= MAX_CACHE_ENTRIES) {
                streamCache.entries.removeIf { it.value.expiresAtMs <= cacheNow }
                if (streamCache.size >= MAX_CACHE_ENTRIES) {
                    streamCache.entries.minByOrNull { it.value.expiresAtMs }?.key?.let(streamCache::remove)
                }
            }
            streamCache[cacheKey] = CachedStream(resolved, cacheNow + STREAM_CACHE_TTL_MS)
            return resolved
        }
        return null
    }
}
