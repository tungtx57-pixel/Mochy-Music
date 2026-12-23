// SoundCloudAccount.kt

package com.mochyy.mochymusic.importer.account

import android.content.Context
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.importer.ImportedTrack
import com.mochyy.mochymusic.importer.SoundCloudLink
import com.mochyy.mochymusic.importer.array
import com.mochyy.mochymusic.importer.dateMs
import com.mochyy.mochymusic.importer.idString
import com.mochyy.mochymusic.importer.long
import com.mochyy.mochymusic.importer.obj
import com.mochyy.mochymusic.importer.string
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

private const val API = "https://api-v2.soundcloud.com"
private const val SERVICE = "SoundCloud"
private const val LIKED_ID = "soundcloud:likes"

/** connects to a signed-in soundcloud session using the oauth_token cookie or Authorization: OAuth header */
object SoundCloudConnector : AccountConnector {

    override suspend fun connect(credentials: CapturedCredentials, context: Context): AccountLibrary? {
        for (token in credentials.untriedOAuthTokens("soundcloud.com")) {
            val headers = authHeaders(token)
            var clientId = runCatching { SoundCloudLink.resolveClientId() }.getOrNull() ?: return null
            var response = AccountHttp.get("$API/me?client_id=$clientId", headers, SERVICE)
            if (response.status == 401) {
                SoundCloudLink.invalidateClientId(clientId)
                val refreshed = runCatching { SoundCloudLink.resolveClientId(forceRefresh = true) }.getOrNull()
                if (refreshed != null && refreshed != clientId) {
                    clientId = refreshed
                    response = AccountHttp.get("$API/me?client_id=$clientId", headers, SERVICE)
                }
            }
            when (response.status) {
                200 -> {
                    val me = AccountHttp.parse(response.body)
                    val userId = me?.idString("id")
                    if (userId != null) {
                        val name = me.string("username")?.let(SoundCloudLink::normalizeFancyUnicode)?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: me.string("full_name")?.takeIf { it.isNotBlank() }
                        val avatar = me.string("avatar_url")?.replace("-large.", "-t300x300.")
                        val likesCount = me.long("likes_count")?.toInt()
                        return SoundCloudLibrary(
                            headers = headers,
                            userId = userId,
                            likesCount = likesCount,
                            context = context,
                            accountName = name,
                            accountPhotoUrl = avatar,
                        )
                    }
                    credentials.markTried(token)
                }
                429 -> throw AccountRetryLater(response.retryAfterSeconds?.coerceIn(2, 30) ?: 5)
                else -> credentials.markTried(token)
            }
        }
        return null
    }

    internal fun authHeaders(token: String): Map<String, String> = mapOf(
        "Authorization" to "OAuth $token",
        "User-Agent" to DESKTOP_USER_AGENT,
        "Origin" to "https://soundcloud.com",
        "Referer" to "https://soundcloud.com/",
        "Accept" to "application/json",
    )
}

private class SoundCloudLibrary(
    private val headers: Map<String, String>,
    private val userId: String,
    private val likesCount: Int?,
    private val context: Context,
    override val accountName: String?,
    override val accountPhotoUrl: String?,
) : AccountLibrary {

    private val playlistSecrets = ConcurrentHashMap<String, String>()

    override suspend fun playlists(): List<RemotePlaylist> {
        val result = mutableListOf(
            RemotePlaylist(
                id = LIKED_ID,
                name = context.getString(R.string.s3_account_soundcloud_liked),
                trackCount = likesCount,
                subtitle = accountString(R.string.msg_imports_as_liked_songs, "Imports as Liked songs"),
                isLiked = true,
            ),
        )
        val seen = HashSet<String>()

        fun addPlaylist(obj: JsonObject) {
            val id = obj.idString("id") ?: return
            if (!seen.add(id)) return
            obj.string("secret_token")?.let { playlistSecrets[id] = it }
            val name = obj.string("title")?.let(SoundCloudLink::normalizeFancyUnicode)?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: context.getString(R.string.s3_link_soundcloud_playlist_name)
            val cover = (obj.string("artwork_url") ?: obj["tracks"].array().firstNotNullOfOrNull { it.obj()?.string("artwork_url") })
                ?.replace("-large.", "-t500x500.")
            val owner = obj["user"].obj()?.string("username")?.let(SoundCloudLink::normalizeFancyUnicode)?.trim()
                ?.takeIf { it.isNotEmpty() }
            result += RemotePlaylist(
                id = id,
                name = name,
                trackCount = obj.long("track_count")?.toInt(),
                subtitle = owner?.let { accountString(R.string.final_account_by_owner, "by $it", it) },
                coverUrl = cover,
            )
        }

        val combined = runCatching {
            paginateObjects("$API/users/$userId/playlists/liked_and_owned?limit=50&linked_partitioning=1")
        }.getOrDefault(emptyList())
        combined.forEach { entry ->
            val obj = entry["playlist"].obj() ?: entry
            addPlaylist(obj)
        }

        runCatching {
            paginateObjects("$API/users/$userId/playlists?limit=50&linked_partitioning=1")
        }.getOrDefault(emptyList()).forEach(::addPlaylist)

        runCatching {
            paginateObjects("$API/users/$userId/playlist_likes?limit=50&linked_partitioning=1")
        }.getOrDefault(emptyList()).forEach { entry ->
            (entry["playlist"].obj() ?: entry).let(::addPlaylist)
        }

        return result
    }

    override suspend fun tracks(playlist: RemotePlaylist): List<ImportedTrack> {
        if (playlist.isLiked) {
            val items = paginateObjects("$API/users/$userId/track_likes?limit=200&linked_partitioning=1")
            return items.mapNotNull { entry ->
                val trackObj = entry["track"].obj() ?: return@mapNotNull null
                SoundCloudLink.parseTrack(trackObj, album = null, addedAtMs = dateMs(entry.string("created_at")))
            }
        }

        val secret = playlistSecrets[playlist.id]
        val endpoint = buildString {
            append("$API/playlists/${playlist.id}?representation=full")
            if (!secret.isNullOrBlank()) append("&secret_token=${URLEncoder.encode(secret, "UTF-8")}")
        }
        val obj = getAuthedJson(endpoint, notFoundAsNull = true) ?: return emptyList()
        val effectiveSecret = obj.string("secret_token") ?: secret
        val isAlbum = (obj["is_album"] as? JsonPrimitive)?.booleanOrNull == true
        val name = obj.string("title")?.let(SoundCloudLink::normalizeFancyUnicode)?.trim()?.takeIf { it.isNotEmpty() }
            ?: playlist.name
        return SoundCloudLink.readTracks(
            entries = obj["tracks"].array(),
            album = if (isAlbum) name else null,
            playlistId = playlist.id,
            secretToken = effectiveSecret,
            authHeaders = headers,
        )
    }

    private suspend fun paginateObjects(startUrl: String): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        var nextUrl: String? = startUrl
        var pages = 0
        while (nextUrl != null && pages++ < MAX_PAGES) {
            val page = getAuthedJson(nextUrl, notFoundAsNull = true) ?: break
            page["collection"].array().forEach { element ->
                element.obj()?.let { out += it }
            }
            nextUrl = page.string("next_href")?.takeIf { it.startsWith("$API/") }
        }
        return out
    }

    private suspend fun getAuthedJson(url: String, notFoundAsNull: Boolean = false): JsonObject? {
        val clientId = SoundCloudLink.resolveClientId()
        val separator = if ('?' in url) '&' else '?'
        val fullUrl = if ("client_id=" in url) url else "$url${separator}client_id=$clientId"
        return AccountHttp.getJson(fullUrl, headers, SERVICE, notFoundAsNull = notFoundAsNull)
    }

    private companion object {
        const val MAX_PAGES = 100
    }
}
