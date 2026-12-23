// SoundCloudLink.kt

package com.mochyy.mochymusic.importer

import androidx.annotation.StringRes
import com.mochyy.mochymusic.App
import com.mochyy.mochymusic.R
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer

/** reads public soundcloud playlists, albums, tracks, likes, reposts, and user libraries through soundcloud's web api and hydration json */
internal object SoundCloudLink {

    private const val API = "https://api-v2.soundcloud.com"
    private const val TRACK_BATCH = 50
    private const val TRACK_MINI_BATCH = 10
    private const val MAX_PAGES = 40
    private const val MAX_USER_PLAYLISTS = 30
    private const val MAX_CLIENT_ID_CANDIDATES = 3

    private val RESOLVED_HOSTS = setOf(
        "soundcloud.com",
        "www.soundcloud.com",
        "m.soundcloud.com",
        "mobile.soundcloud.com",
    )
    private val ACCEPTED_HOSTS = RESOLVED_HOSTS + setOf(
        "api.soundcloud.com",
        "api-v2.soundcloud.com",
    )
    private val RESERVED_USER_SEGMENTS = setOf(
        "discover", "stream", "feed", "upload", "signin", "signup", "you", "search",
        "charts", "stations", "pages", "terms-of-use", "privacy", "imprint", "jobs",
        "messages", "notifications", "settings", "popular", "people",
    )
    private val RESERVED_TRACK_SEGMENTS = setOf(
        "following", "followers", "comments", "recommended", "related", "spotlight",
    )
    private val SECRET_QUERY_REGEX = Regex("""(?:^|&)secret_token=(s-[A-Za-z0-9_-]+)""")
    private val SECRET_SEGMENT_REGEX = Regex("""^s-[A-Za-z0-9_-]+$""")
    private val NUMERIC_ID_REGEX = Regex("""^\d+$""")
    private val CLIENT_ID_REGEX = Regex("""client_?id["']?\s*[:=]\s*["']([A-Za-z0-9]{20,40})["']""", RegexOption.IGNORE_CASE)
    private val ASSET_SCRIPT_REGEX = Regex("""https://[a-z0-9-]+\.sndcdn\.com/assets/[^"'\s]+\.js""", RegexOption.IGNORE_CASE)
    private val HYDRATION_REGEX = Regex("""window\.__sc_hydration\s*=\s*(\[[\s\S]*?\])\s*;?\s*</script>""")
    private val ARTIST_TITLE_SEPARATORS = listOf(" - ", " – ", " — ", " | ")

    // the id stays good for weeks, so one read per run is plenty; a 401/403 rotates to the next discovered id
    @Volatile private var clientId: String? = null
    private val clientIdMutex = Mutex()

    internal sealed interface Kind {
        data class Playlist(val user: String, val set: String, val secret: String?) : Kind
        data class PlaylistId(val id: String, val secret: String?) : Kind
        data class Track(val user: String, val track: String, val secret: String?) : Kind
        data class TrackId(val id: String, val secret: String?) : Kind
        data class ResolveUrl(val canonicalUrl: String, val secret: String?) : Kind
        data class UserLikes(val user: String) : Kind
        data class UserTracks(val user: String) : Kind
        data class UserReposts(val user: String) : Kind
        data class UserSets(val user: String) : Kind
        data class UserAlbums(val user: String) : Kind
        data class UserProfile(val user: String) : Kind
    }

    internal data class ParsedSoundCloudUrl(
        val kind: Kind,
        val canonicalUrl: String,
        val secret: String? = null,
    )

    internal fun isResolvedUrl(url: String): Boolean {
        val host = parseHost(url) ?: return false
        return host in RESOLVED_HOSTS
    }

    internal fun parseUrl(raw: String): ParsedSoundCloudUrl? {
        val trimmed = raw.trim().substringBefore('#')
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val uri = runCatching { URI(withScheme) }.getOrNull()
        val host = (uri?.host ?: Regex("""^https?://([^/?#]+)""", RegexOption.IGNORE_CASE).find(withScheme)?.groupValues?.get(1))
            ?.lowercase()
            ?.trimEnd('.')
            ?: return null
        if (host !in ACCEPTED_HOSTS) return null

        val rawPath = uri?.rawPath ?: withScheme.substringAfter(host).substringBefore('?')
        val rawQuery = uri?.rawQuery ?: withScheme.substringAfter('?', "")
        val querySecret = SECRET_QUERY_REGEX.find(rawQuery)?.groupValues?.get(1)
        val segments = rawPath.split('/').filter { it.isNotBlank() }.map { decodeSegment(it) }
        if (segments.isEmpty()) return null

        val first = segments[0]
        val firstLower = first.lowercase()
        val second = segments.getOrNull(1)
        val secondLower = second?.lowercase()
        val third = segments.getOrNull(2)
        val fourth = segments.getOrNull(3)

        if (firstLower == "playlists" && second != null && NUMERIC_ID_REGEX.matches(second)) {
            val secret = third?.takeIf { SECRET_SEGMENT_REGEX.matches(it) } ?: querySecret
            val canonical = buildString {
                append("https://api-v2.soundcloud.com/playlists/$second")
                if (secret != null) append("?secret_token=$secret")
            }
            return ParsedSoundCloudUrl(Kind.PlaylistId(second, secret), canonical, secret)
        }
        if (firstLower == "tracks" && second != null && NUMERIC_ID_REGEX.matches(second)) {
            val secret = third?.takeIf { SECRET_SEGMENT_REGEX.matches(it) } ?: querySecret
            val canonical = buildString {
                append("https://api-v2.soundcloud.com/tracks/$second")
                if (secret != null) append("?secret_token=$secret")
            }
            return ParsedSoundCloudUrl(Kind.TrackId(second, secret), canonical, secret)
        }
        if (firstLower == "discover" && secondLower == "sets" && third != null) {
            val path = segments.joinToString("/")
            val canonical = "https://soundcloud.com/$path"
            return ParsedSoundCloudUrl(Kind.ResolveUrl(canonical, querySecret), canonical, querySecret)
        }
        if (firstLower in RESERVED_USER_SEGMENTS) return null

        if (secondLower == "sets" && third != null) {
            val secret = fourth?.takeIf { SECRET_SEGMENT_REGEX.matches(it) } ?: querySecret
            val canonical = buildString {
                append("https://soundcloud.com/$first/sets/$third")
                if (secret != null) append("/$secret")
            }
            return ParsedSoundCloudUrl(Kind.Playlist(first, third, secret), canonical, secret)
        }
        if (segments.size == 2) {
            val canonical = "https://soundcloud.com/$first/$second"
            return when (secondLower) {
                "sets" -> ParsedSoundCloudUrl(Kind.UserSets(first), canonical)
                "albums" -> ParsedSoundCloudUrl(Kind.UserAlbums(first), canonical)
                "likes" -> ParsedSoundCloudUrl(Kind.UserLikes(first), canonical)
                "tracks", "popular-tracks" -> ParsedSoundCloudUrl(Kind.UserTracks(first), canonical)
                "reposts" -> ParsedSoundCloudUrl(Kind.UserReposts(first), canonical)
                in RESERVED_TRACK_SEGMENTS -> null
                else -> ParsedSoundCloudUrl(Kind.Track(first, second!!, querySecret), withSecretPath(canonical, querySecret), querySecret)
            }
        }
        if (segments.size == 3 && second != null && third != null && SECRET_SEGMENT_REGEX.matches(third) && secondLower !in RESERVED_TRACK_SEGMENTS) {
            val canonical = "https://soundcloud.com/$first/$second/$third"
            return ParsedSoundCloudUrl(Kind.Track(first, second, third), canonical, third)
        }
        if (segments.size == 1) {
            return ParsedSoundCloudUrl(Kind.UserProfile(first), "https://soundcloud.com/$first")
        }
        return null
    }

    suspend fun fetch(url: String): ParsedImport {
        val parsed = parseUrl(url) ?: throw LinkImportException(
            scString(R.string.s3_link_paste_soundcloud, "Paste a SoundCloud playlist or album link."),
        )
        return when (val kind = parsed.kind) {
            is Kind.Playlist -> fetchPlaylistOrTrack(parsed.canonicalUrl, kind.secret)
            is Kind.PlaylistId -> fetchPlaylistById(kind.id, kind.secret)
            is Kind.ResolveUrl -> fetchPlaylistOrTrack(kind.canonicalUrl, kind.secret)
            is Kind.Track -> fetchSingleTrack(parsed.canonicalUrl, kind.secret)
            is Kind.TrackId -> fetchTrackById(kind.id, kind.secret)
            is Kind.UserLikes -> fetchUserLikes(kind.user)
            is Kind.UserTracks -> fetchUserTracks(kind.user)
            is Kind.UserReposts -> fetchUserReposts(kind.user)
            is Kind.UserSets -> fetchUserCollections(kind.user, albumsOnly = false)
            is Kind.UserAlbums -> fetchUserCollections(kind.user, albumsOnly = true)
            is Kind.UserProfile -> fetchUserProfile(kind.user)
        }
    }

    private suspend fun fetchPlaylistOrTrack(pageUrl: String, secret: String?): ParsedImport {
        val resolved = resolveWithHydrationFallback(pageUrl, secret)
        if (resolved.string("kind") == "track") {
            return buildSingleTrackImport(resolved, pageUrl, secret)
        }
        return buildPlaylistImport(resolved, pageUrl, secret)
    }

    private suspend fun fetchPlaylistById(id: String, secret: String?): ParsedImport {
        val endpoint = buildString {
            append("$API/playlists/$id?representation=full")
            if (secret != null) append("&secret_token=${encode(secret)}")
        }
        val playlist = api(endpoint) as? JsonObject
            ?: throw LinkImportException(scString(R.string.s3_link_soundcloud_unreadable, "SoundCloud sent something we couldn't read."))
        val fallbackUrl = withSecretPath(playlist.string("permalink_url") ?: "https://soundcloud.com/", secret ?: playlist.string("secret_token"))
        return buildPlaylistImport(playlist, fallbackUrl, secret)
    }

    private suspend fun fetchSingleTrack(pageUrl: String, secret: String?): ParsedImport {
        val resolved = resolveWithHydrationFallback(pageUrl, secret)
        if (resolved.string("kind") == "playlist") {
            return buildPlaylistImport(resolved, pageUrl, secret)
        }
        return buildSingleTrackImport(resolved, pageUrl, secret)
    }

    private suspend fun fetchTrackById(id: String, secret: String?): ParsedImport {
        val endpoint = buildString {
            append("$API/tracks/$id")
            if (secret != null) append("?secret_token=${encode(secret)}")
        }
        val obj = api(endpoint) as? JsonObject
            ?: throw LinkImportException(scString(R.string.s3_link_soundcloud_unreadable, "SoundCloud sent something we couldn't read."))
        return buildSingleTrackImport(obj, obj.string("permalink_url") ?: "https://soundcloud.com/", secret)
    }

    private suspend fun resolveWithHydrationFallback(pageUrl: String, secret: String?): JsonObject {
        val encoded = encode(pageUrl)
        val resolveUrl = buildString {
            append("$API/resolve?url=$encoded")
            if (secret != null && !pageUrl.contains("/$secret")) {
                append("&secret_token=${encode(secret)}")
            }
        }
        return try {
            api(resolveUrl) as? JsonObject
                ?: throw LinkImportException(scString(R.string.s3_link_soundcloud_unreadable, "SoundCloud sent something we couldn't read."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkImportException) {
            val fromHydration = runCatching { fetchFromHydration(pageUrl) }.getOrNull()
            fromHydration ?: throw e
        }
    }

    private suspend fun fetchFromHydration(pageUrl: String): JsonObject? {
        val html = LinkImporter.getOk(pageUrl, "SoundCloud")
        val hydration = extractHydrationJson(html) ?: return null
        extractClientIdFromHydration(hydration)?.let { if (clientId == null) clientId = it }
        return hydration.firstNotNullOfOrNull { element ->
            val obj = element.obj() ?: return@firstNotNullOfOrNull null
            when (obj.string("hydratable")) {
                "playlist", "sound" -> obj["data"].obj()
                else -> null
            }
        }
    }

    private suspend fun buildPlaylistImport(initialPlaylist: JsonObject, fallbackUrl: String, secret: String?): ParsedImport {
        var playlist = initialPlaylist
        val playlistId = playlist.idString("id")
        val effectiveSecret = secret ?: playlist.string("secret_token")
        var entries = playlist["tracks"].array()
        val declaredCount = playlist.long("track_count") ?: 0L
        if (entries.isEmpty() && declaredCount > 0L && playlistId != null) {
            val fullUrl = buildString {
                append("$API/playlists/$playlistId?representation=full")
                if (effectiveSecret != null) append("&secret_token=${encode(effectiveSecret)}")
            }
            val fullPlaylist = runCatching { api(fullUrl) as? JsonObject }.getOrNull()
            if (fullPlaylist != null) {
                playlist = fullPlaylist
                entries = playlist["tracks"].array()
            }
        }
        val name = playlist.string("title")?.let(::normalizeFancyUnicode)?.trim()?.takeIf { it.isNotEmpty() }
            ?: scString(R.string.s3_link_soundcloud_playlist_name, "SoundCloud playlist")
        val isAlbum = (playlist["is_album"] as? JsonPrimitive)?.booleanOrNull == true
        val tracks = readTracks(
            entries = entries,
            album = if (isAlbum) name else null,
            playlistId = playlistId,
            secretToken = effectiveSecret,
        )
        if (tracks.isEmpty()) {
            throw LinkImportException(scString(R.string.s3_link_soundcloud_no_songs, "That SoundCloud playlist has no songs we can read."))
        }
        val cover = (playlist.string("artwork_url") ?: entries.firstNotNullOfOrNull { it.obj()?.string("artwork_url") })
            ?.replace("-large.", "-t500x500.")
        val baseRemoteUrl = playlist.string("permalink_url") ?: fallbackUrl
        val origin = PlaylistOrigin(
            remoteId = playlistId,
            remoteUrl = withSecretPath(baseRemoteUrl, effectiveSecret),
            author = playlist["user"].obj()?.toAuthor(),
        )
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = mapOf(name to tracks),
            provider = ImportSource.SOUNDCLOUD,
            playlistCovers = if (cover != null) mapOf(name to cover) else emptyMap(),
            playlistOrigins = mapOf(name to origin),
        )
    }

    private fun buildSingleTrackImport(obj: JsonObject, fallbackUrl: String, secret: String?): ParsedImport {
        val track = parseTrack(obj, album = null)
            ?: throw LinkImportException(scString(R.string.s3_link_soundcloud_no_songs, "That SoundCloud playlist has no songs we can read."))
        val baseUrl = obj.string("permalink_url") ?: fallbackUrl
        val origin = PlaylistOrigin(
            remoteId = obj.idString("id"),
            remoteUrl = withSecretPath(baseUrl, secret ?: obj.string("secret_token")),
            author = obj["user"].obj()?.toAuthor(),
        )
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = mapOf(track.title to listOf(track)),
            provider = ImportSource.SOUNDCLOUD,
            playlistCovers = track.thumbnailUrl?.let { mapOf(track.title to it) }.orEmpty(),
            playlistOrigins = mapOf(track.title to origin),
        )
    }

    private suspend fun resolveUser(userSlug: String): JsonObject {
        val userUrl = "https://soundcloud.com/$userSlug"
        val resolved = api("$API/resolve?url=${encode(userUrl)}") as? JsonObject
            ?: throw LinkImportException(scString(R.string.s3_link_soundcloud_unreadable, "SoundCloud sent something we couldn't read."))
        if (resolved.idString("id") == null) {
            throw LinkImportException(scString(R.string.s3_link_soundcloud_private, "That SoundCloud playlist is private or doesn't exist."))
        }
        return resolved
    }

    private suspend fun fetchUserLikes(userSlug: String): ParsedImport {
        val user = resolveUser(userSlug)
        val userId = user.idString("id")!!
        val username = user.string("username")?.let(::normalizeFancyUnicode)?.trim().orEmpty().ifEmpty { userSlug }
        val tracks = paginateTracks("$API/users/$userId/track_likes?limit=200&linked_partitioning=1") { item ->
            val trackObj = item["track"].obj() ?: return@paginateTracks null
            parseTrack(trackObj, album = null, addedAtMs = dateMs(item.string("created_at")))
        }
        if (tracks.isEmpty()) {
            throw LinkImportException(scString(R.string.s3_link_soundcloud_no_songs, "That SoundCloud playlist has no songs we can read."))
        }
        val name = scString(R.string.s3_link_soundcloud_likes_name, "%1\$s · Likes", username)
        return buildUserTrackImport(name, tracks, user, "https://soundcloud.com/$userSlug/likes")
    }

    private suspend fun fetchUserTracks(userSlug: String): ParsedImport {
        val user = resolveUser(userSlug)
        val userId = user.idString("id")!!
        val username = user.string("username")?.let(::normalizeFancyUnicode)?.trim().orEmpty().ifEmpty { userSlug }
        val tracks = paginateTracks("$API/users/$userId/tracks?limit=200&linked_partitioning=1") { item ->
            parseTrack(item, album = null, addedAtMs = dateMs(item.string("created_at")))
        }
        if (tracks.isEmpty()) {
            throw LinkImportException(scString(R.string.s3_link_soundcloud_no_songs, "That SoundCloud playlist has no songs we can read."))
        }
        val name = scString(R.string.s3_link_soundcloud_tracks_name, "%1\$s · Tracks", username)
        return buildUserTrackImport(name, tracks, user, "https://soundcloud.com/$userSlug/tracks")
    }

    private suspend fun fetchUserReposts(userSlug: String): ParsedImport {
        val user = resolveUser(userSlug)
        val userId = user.idString("id")!!
        val username = user.string("username")?.let(::normalizeFancyUnicode)?.trim().orEmpty().ifEmpty { userSlug }
        val tracks = paginateTracks("$API/stream/users/$userId/reposts?limit=200&linked_partitioning=1") { item ->
            val trackObj = item["track"].obj() ?: return@paginateTracks null
            parseTrack(trackObj, album = null, addedAtMs = dateMs(item.string("created_at")))
        }
        if (tracks.isEmpty()) {
            throw LinkImportException(scString(R.string.s3_link_soundcloud_no_songs, "That SoundCloud playlist has no songs we can read."))
        }
        val name = scString(R.string.s3_link_soundcloud_reposts_name, "%1\$s · Reposts", username)
        return buildUserTrackImport(name, tracks, user, "https://soundcloud.com/$userSlug/reposts")
    }

    private suspend fun fetchUserCollections(userSlug: String, albumsOnly: Boolean): ParsedImport {
        val user = resolveUser(userSlug)
        val userId = user.idString("id")!!
        val author = user.toAuthor()
        val endpoint = if (albumsOnly) {
            "$API/users/$userId/albums?limit=50&linked_partitioning=1"
        } else {
            "$API/users/$userId/playlists?limit=50&linked_partitioning=1"
        }
        val rawPlaylists = paginateObjects(endpoint, maxItems = MAX_USER_PLAYLISTS)
        val playlists = linkedMapOf<String, List<ImportedTrack>>()
        val covers = mutableMapOf<String, String>()
        val origins = mutableMapOf<String, PlaylistOrigin>()
        for (pl in rawPlaylists) {
            val id = pl.idString("id")
            val secret = pl.string("secret_token")
            var entries = pl["tracks"].array()
            if (entries.isEmpty() && (pl.long("track_count") ?: 0L) > 0L && id != null) {
                val full = runCatching {
                    val url = buildString {
                        append("$API/playlists/$id?representation=full")
                        if (secret != null) append("&secret_token=${encode(secret)}")
                    }
                    api(url) as? JsonObject
                }.getOrNull()
                if (full != null) entries = full["tracks"].array()
            }
            val rawName = pl.string("title")?.let(::normalizeFancyUnicode)?.trim()?.takeIf { it.isNotEmpty() }
                ?: scString(R.string.s3_link_soundcloud_playlist_name, "SoundCloud playlist")
            val isAlbum = albumsOnly || (pl["is_album"] as? JsonPrimitive)?.booleanOrNull == true
            val tracks = readTracks(entries, album = if (isAlbum) rawName else null, playlistId = id, secretToken = secret)
            if (tracks.isEmpty()) continue
            val name = uniqueName(rawName, playlists.keys)
            playlists[name] = tracks
            val cover = (pl.string("artwork_url") ?: entries.firstNotNullOfOrNull { it.obj()?.string("artwork_url") })
                ?.replace("-large.", "-t500x500.")
            if (cover != null) covers[name] = cover
            origins[name] = PlaylistOrigin(
                remoteId = id,
                remoteUrl = withSecretPath(pl.string("permalink_url") ?: "https://soundcloud.com/$userSlug/sets", secret),
                author = pl["user"].obj()?.toAuthor() ?: author,
            )
        }
        if (playlists.isEmpty()) {
            throw LinkImportException(scString(R.string.s3_link_soundcloud_no_songs, "That SoundCloud playlist has no songs we can read."))
        }
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = playlists,
            provider = ImportSource.SOUNDCLOUD,
            playlistCovers = covers,
            playlistOrigins = origins,
        )
    }

    private suspend fun fetchUserProfile(userSlug: String): ParsedImport {
        val tracks = runCatching { fetchUserTracks(userSlug) }.getOrNull()
        if (tracks != null && tracks.totalSongs > 0) return tracks
        val likes = runCatching { fetchUserLikes(userSlug) }.getOrNull()
        if (likes != null && likes.totalSongs > 0) return likes
        return fetchUserCollections(userSlug, albumsOnly = false)
    }

    private fun buildUserTrackImport(name: String, tracks: List<ImportedTrack>, user: JsonObject, fallbackUrl: String): ParsedImport {
        val cover = (tracks.firstNotNullOfOrNull { it.thumbnailUrl } ?: user.string("avatar_url"))
            ?.replace("-large.", "-t500x500.")
        val origin = PlaylistOrigin(
            remoteId = user.idString("id"),
            remoteUrl = fallbackUrl,
            author = user.toAuthor(),
        )
        return ParsedImport(
            likedSongs = emptyList(),
            playlists = mapOf(name to tracks),
            provider = ImportSource.SOUNDCLOUD,
            playlistCovers = if (cover != null) mapOf(name to cover) else emptyMap(),
            playlistOrigins = mapOf(name to origin),
        )
    }

    private suspend fun paginateTracks(startUrl: String, map: (JsonObject) -> ImportedTrack?): List<ImportedTrack> {
        val result = mutableListOf<ImportedTrack>()
        for (obj in paginateObjects(startUrl, maxItems = MAX_PAGES * 200)) {
            map(obj)?.let { result += it }
        }
        return result
    }

    private suspend fun paginateObjects(startUrl: String, maxItems: Int): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        var nextUrl: String? = startUrl
        var pages = 0
        while (nextUrl != null && pages++ < MAX_PAGES && out.size < maxItems) {
            val page = api(nextUrl) as? JsonObject ?: break
            page["collection"].array().forEach { element ->
                if (out.size < maxItems) element.obj()?.let { out += it }
            }
            nextUrl = page.string("next_href")?.takeIf { it.startsWith("$API/") }
        }
        return out
    }

    /** the songs in playlist order, looking up the ones soundcloud only sent as ids */
    internal suspend fun readTracks(
        entries: List<JsonElement>,
        album: String?,
        playlistId: String? = null,
        secretToken: String? = null,
        authHeaders: Map<String, String> = emptyMap(),
    ): List<ImportedTrack> {
        val full = HashMap<String, JsonObject>()
        val missing = LinkedHashSet<String>()
        entries.forEach { element ->
            val obj = element.obj() ?: return@forEach
            val id = obj.idString("id") ?: return@forEach
            if (obj.string("title") != null) full[id] = obj else missing += id
        }
        val extraParams = buildString {
            if (!playlistId.isNullOrBlank()) append("&playlistId=${encode(playlistId)}")
            if (!secretToken.isNullOrBlank()) append("&playlistSecretToken=${encode(secretToken)}")
        }
        missing.toList().chunked(TRACK_BATCH).forEach { ids ->
            fetchTrackBatch(ids, extraParams, authHeaders, full)
        }
        // a removed or blocked song never comes back from the lookup, so it's just left out
        return entries.mapNotNull { element ->
            element.obj()?.idString("id")?.let(full::get)?.let { parseTrack(it, album = album) }
        }
    }

    private suspend fun fetchTrackBatch(
        ids: List<String>,
        extraParams: String,
        authHeaders: Map<String, String>,
        out: MutableMap<String, JsonObject>,
    ) {
        if (ids.isEmpty()) return
        try {
            (api("$API/tracks?ids=${ids.joinToString(",")}$extraParams", authHeaders) as? JsonArray)
                .orEmpty()
                .forEach { element ->
                    val obj = element.obj() ?: return@forEach
                    obj.idString("id")?.let { out[it] = obj }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (ids.size <= TRACK_MINI_BATCH) return
            // split failing chunks so a single deleted or corrupt track id never drops the whole playlist
            ids.chunked(TRACK_MINI_BATCH).forEach { mini ->
                try {
                    (api("$API/tracks?ids=${mini.joinToString(",")}$extraParams", authHeaders) as? JsonArray)
                        .orEmpty()
                        .forEach { element ->
                            val obj = element.obj() ?: return@forEach
                            obj.idString("id")?.let { out[it] = obj }
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // leave this mini-batch out and continue reading the rest
                }
            }
        }
    }

    internal fun parseTrack(obj: JsonObject, album: String? = null, addedAtMs: Long? = null): ImportedTrack? {
        val rawTitle = obj.string("title")?.let(::normalizeFancyUnicode)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val pubMeta = obj["publisher_metadata"].obj()
        val pubArtist = pubMeta?.string("artist")?.let(::normalizeFancyUnicode)?.trim()?.takeIf { it.isNotBlank() }
        val uploader = obj["user"].obj()?.string("username")?.let(::normalizeFancyUnicode)?.trim()?.takeIf { it.isNotBlank() }
        // the label's credit is the real artist when there is one, the uploader is often a fan channel
        val artist = pubArtist ?: uploader.orEmpty()
        val title = stripRedundantArtist(rawTitle, artist)
        val durationMs = obj.long("full_duration")?.takeIf { it > 0 } ?: obj.long("duration")?.takeIf { it > 0 }
        val artwork = (obj.string("artwork_url") ?: obj["user"].obj()?.string("avatar_url"))
            ?.replace("-large.", "-t500x500.")
        val sourceId = obj.idString("id")?.let { id ->
            val secret = obj.string("secret_token")?.takeIf { it.isNotBlank() }
            if (secret != null) "soundcloud:track:$id:$secret" else "soundcloud:track:$id"
        }
        val isrc = pubMeta?.string("isrc")
        return ImportedTrack(
            title = title,
            artist = artist,
            album = album,
            durationMs = durationMs,
            thumbnailUrl = artwork,
            addedAtMs = addedAtMs,
            sourceId = sourceId,
            isrc = isrc,
        )
    }

    /** normalizes mathematical alphanumeric symbols (e.g. 𝙈𝙮 𝙇𝙤𝙫𝙚) and fullwidth ASCII while preserving Vietnamese diacritics */
    internal fun normalizeFancyUnicode(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (cp in 0x1D400..0x1D7FF || cp in 0xFF01..0xFF5E) {
                val chunk = String(Character.toChars(cp))
                out.append(Normalizer.normalize(chunk, Normalizer.Form.NFKD))
            } else {
                out.append(text, i, i + charCount)
            }
            i += charCount
        }
        return out.toString()
    }

    private fun stripRedundantArtist(title: String, artist: String): String {
        if (artist.isBlank()) return title
        val normArtist = TrackMatcher.normalizeText(artist)
        if (normArtist.isEmpty()) return title
        for (sep in ARTIST_TITLE_SEPARATORS) {
            val idx = title.indexOf(sep)
            if (idx > 0) {
                val left = title.substring(0, idx).trim()
                val right = title.substring(idx + sep.length).trim()
                if (TrackMatcher.normalizeText(left) == normArtist && right.length >= 2) return right
            }
            val lastIdx = title.lastIndexOf(sep)
            if (lastIdx > 0) {
                val left = title.substring(0, lastIdx).trim()
                val right = title.substring(lastIdx + sep.length).trim()
                if (TrackMatcher.normalizeText(right) == normArtist && left.length >= 2) return left
            }
        }
        return title
    }

    internal fun extractHydrationJson(html: String): JsonArray? {
        val raw = HYDRATION_REGEX.find(html)?.groupValues?.get(1) ?: return null
        return runCatching { LinkImporter.json.parseToJsonElement(raw) as? JsonArray }.getOrNull()
    }

    internal fun extractClientIdFromHydration(hydration: JsonArray): String? {
        return hydration.firstNotNullOfOrNull { element ->
            val obj = element.obj() ?: return@firstNotNullOfOrNull null
            if (obj.string("hydratable") == "apiClient") {
                obj["data"].obj()?.string("id")?.takeIf { it.length in 20..40 }
            } else {
                null
            }
        }
    }

    internal suspend fun resolveClientId(forceRefresh: Boolean = false): String {
        if (!forceRefresh) clientId?.let { return it }
        return clientIdMutex.withLock {
            if (!forceRefresh) clientId?.let { return@withLock it }
            nextClientId(emptySet())?.also { clientId = it }
        } ?: throw LinkImportException(
            scString(R.string.s3_link_soundcloud_page_changed, "SoundCloud changed its page, so we can't read links from it right now."),
        )
    }

    internal fun invalidateClientId(badId: String) {
        if (clientId == badId) clientId = null
    }

    /** a call to soundcloud's api, retrying transient errors and rotating client ids on 401/403 */
    internal suspend fun api(url: String, extraHeaders: Map<String, String> = emptyMap()): JsonElement {
        val hasCustomAuth = extraHeaders.keys.any { it.equals("authorization", ignoreCase = true) }
        val rejected = LinkedHashSet<String>()
        var idAttempts = 0
        while (idAttempts < MAX_CLIENT_ID_CANDIDATES) {
            val id = clientId?.takeIf { it !in rejected } ?: clientIdMutex.withLock {
                clientId?.takeIf { it !in rejected }
                    ?: nextClientId(rejected)?.also { clientId = it }
            } ?: throw LinkImportException(
                scString(R.string.s3_link_soundcloud_page_changed, "SoundCloud changed its page, so we can't read links from it right now."),
            )
            val cleanUrl = url.replace(Regex("""([?&])client_id=[^&]*&?"""), "$1").trimEnd('&', '?')
            val separator = if ('?' in cleanUrl) '&' else '?'
            val fullUrl = "$cleanUrl${separator}client_id=$id"
            var shouldRotate = false
            var lastStatus = 0
            for (attempt in 0 until 3) {
                val response = LinkImporter.get(fullUrl, extraHeaders)
                lastStatus = response.status.value
                when (lastStatus) {
                    in 200..299 -> return LinkImporter.json.parseToJsonElement(response.bodyAsText())
                    401, 403 -> {
                        if (hasCustomAuth) {
                            throw LinkImportException(scString(R.string.s3_link_soundcloud_denied, "SoundCloud didn't let us in. Try again in a bit."))
                        }
                        rejected += id
                        invalidateClientId(id)
                        shouldRotate = true
                        break
                    }
                    404 -> throw LinkImportException(scString(R.string.s3_link_soundcloud_private, "That SoundCloud playlist is private or doesn't exist."))
                    429, 502, 503, 504 -> {
                        val waitMs = (response.headers["Retry-After"]?.trim()?.toLongOrNull()?.coerceIn(1, 10) ?: (1L shl attempt)) * 1000L
                        if (attempt < 2) delay(waitMs)
                    }
                    else -> throw LinkImportException(scString(R.string.s3_link_soundcloud_error, "SoundCloud answered with an error (%1\$d).", lastStatus))
                }
            }
            if (!shouldRotate) {
                if (lastStatus == 429) {
                    throw LinkImportException(scString(R.string.s3_link_soundcloud_rate_limited, "SoundCloud is rate-limiting us. Try again in a minute."))
                }
                throw LinkImportException(scString(R.string.s3_link_soundcloud_error, "SoundCloud answered with an error (%1\$d).", lastStatus))
            }
            idAttempts++
        }
        throw LinkImportException(scString(R.string.s3_link_soundcloud_denied, "SoundCloud didn't let us in. Try again in a bit."))
    }

    private suspend fun nextClientId(exclude: Set<String>): String? {
        val home = LinkImporter.getOk("https://soundcloud.com/", "SoundCloud")
        extractHydrationJson(home)?.let(::extractClientIdFromHydration)
            ?.takeIf { it !in exclude }
            ?.let { return it }
        CLIENT_ID_REGEX.findAll(home)
            .map { it.groupValues[1] }
            .firstOrNull { it !in exclude }
            ?.let { return it }
        // SoundCloud regularly moves client_id out of inline HTML into external asset bundles
        val scripts = ASSET_SCRIPT_REGEX.findAll(home).map { it.value }.distinct().toList()
        for (scriptUrl in scripts.asReversed()) {
            val js = runCatching { LinkImporter.getOk(scriptUrl, "SoundCloud") }.getOrNull() ?: continue
            CLIENT_ID_REGEX.findAll(js)
                .map { it.groupValues[1] }
                .firstOrNull { it !in exclude }
                ?.let { return it }
        }
        return null
    }

    private fun JsonObject.toAuthor(): PlaylistAuthor? {
        val name = string("username")?.let(::normalizeFancyUnicode)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return PlaylistAuthor(
            name = name,
            avatarUrl = string("avatar_url")?.replace("-large.", "-t300x300."),
            profileUrl = string("permalink_url"),
        )
    }

    private fun withSecretPath(url: String, secret: String?): String {
        if (secret.isNullOrBlank()) return url
        val clean = url.substringBefore('?').trimEnd('/')
        return if (clean.endsWith("/$secret")) clean else "$clean/$secret"
    }

    private fun uniqueName(name: String, taken: Set<String>): String {
        if (name !in taken) return name
        var n = 2
        while ("$name ($n)" in taken) n++
        return "$name ($n)"
    }

    private fun parseHost(url: String): String? =
        runCatching { URI(url.trim()).host?.lowercase()?.trimEnd('.') }.getOrNull()

    private fun decodeSegment(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun scString(@StringRes id: Int, fallback: String, vararg args: Any): String =
        runCatching { App.string(id, *args) }.getOrElse {
            if (args.isEmpty()) fallback else runCatching { String.format(fallback, *args) }.getOrDefault(fallback)
        }
}
