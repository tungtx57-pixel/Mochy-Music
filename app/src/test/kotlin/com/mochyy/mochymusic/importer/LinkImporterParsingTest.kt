package com.mochyy.mochymusic.importer

import com.mochyy.mochymusic.importer.account.CapturedCredentials
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class LinkImporterParsingTest {

    @Test
    fun detectsAllSupportedServicesIncludingShortLinksAndTidal() {
        assertEquals(LinkSource.SPOTIFY, LinkImporter.detect("https://open.spotify.com/intl-id/playlist/37i9dQZF1DXcBWIGoYBM5M"))
        assertEquals(LinkSource.SPOTIFY, LinkImporter.detect("https://spoti.fi/3abcXYZ"))
        assertEquals(LinkSource.APPLE_MUSIC, LinkImporter.detect("https://music.apple.com/playlist/pl.u-abc"))
        assertEquals(LinkSource.APPLE_MUSIC, LinkImporter.detect("https://geo.music.apple.com/jp/album/test/123?i=456"))
        assertEquals(LinkSource.APPLE_MUSIC, LinkImporter.detect("https://apple.co/3xyz"))
        assertEquals(LinkSource.TIDAL, LinkImporter.detect("https://tidal.com/browse/playlist/12345678-1234-1234-1234-1234567890ab"))
        assertEquals(LinkSource.TIDAL, LinkImporter.detect("https://link.tidal.com/abcde"))
        assertEquals(LinkSource.DEEZER, LinkImporter.detect("https://dzr.page.link/abc123"))
        assertEquals(LinkSource.YOUTUBE, LinkImporter.detect("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals(LinkSource.SOUNDCLOUD, LinkImporter.detect("https://soundcloud.com/artist/sets/mix/s-secret123"))
        assertEquals(LinkSource.SOUNDCLOUD, LinkImporter.detect("https://on.soundcloud.com/abc123"))
        assertEquals(LinkSource.SOUNDCLOUD, LinkImporter.detect("https://m.soundcloud.com/artist/sets/mix"))
        assertEquals(LinkSource.SOUNDCLOUD, LinkImporter.detect("https://soundcloud.app.goo.gl/xyz789"))
        assertEquals(LinkSource.SOUNDCLOUD, LinkImporter.detect("https://snd.sc/abc12"))
        assertEquals(LinkSource.SOUNDCLOUD, LinkImporter.detect("soundcloud.com/user/sets/mix"))
        assertEquals(LinkSource.SOUNDCLOUD, LinkImporter.detect("Listen to X\nhttps://on.soundcloud.com/abc"))
        assertNull(LinkImporter.detect("https://example.com/not-a-music-link"))
    }

    @Test
    fun parsesSoundCloudUrlsAcrossAllKinds() {
        val publicSet = SoundCloudLink.parseUrl("https://soundcloud.com/artist/sets/chill-mix")
        assertNotNull(publicSet)
        assertEquals(SoundCloudLink.Kind.Playlist("artist", "chill-mix", null), publicSet!!.kind)
        assertEquals("https://soundcloud.com/artist/sets/chill-mix", publicSet.canonicalUrl)

        val secretPath = SoundCloudLink.parseUrl("https://soundcloud.com/artist/sets/mix/s-AbCd123")
        assertEquals(SoundCloudLink.Kind.Playlist("artist", "mix", "s-AbCd123"), secretPath?.kind)
        assertEquals("https://soundcloud.com/artist/sets/mix/s-AbCd123", secretPath?.canonicalUrl)

        val secretQuery = SoundCloudLink.parseUrl("https://soundcloud.com/artist/sets/mix?secret_token=s-AbCd123&si=xyz")
        assertEquals(SoundCloudLink.Kind.Playlist("artist", "mix", "s-AbCd123"), secretQuery?.kind)
        assertEquals("https://soundcloud.com/artist/sets/mix/s-AbCd123", secretQuery?.canonicalUrl)

        val mobileSet = SoundCloudLink.parseUrl("https://m.soundcloud.com/user/sets/mix?ref=clipboard")
        assertEquals(SoundCloudLink.Kind.Playlist("user", "mix", null), mobileSet?.kind)
        assertEquals("https://soundcloud.com/user/sets/mix", mobileSet?.canonicalUrl)

        val singleTrack = SoundCloudLink.parseUrl("https://soundcloud.com/user/track-name")
        assertEquals(SoundCloudLink.Kind.Track("user", "track-name", null), singleTrack?.kind)

        assertEquals(SoundCloudLink.Kind.UserLikes("user"), SoundCloudLink.parseUrl("https://soundcloud.com/user/likes")?.kind)
        assertEquals(SoundCloudLink.Kind.UserTracks("user"), SoundCloudLink.parseUrl("https://soundcloud.com/user/tracks")?.kind)
        assertEquals(SoundCloudLink.Kind.UserSets("user"), SoundCloudLink.parseUrl("https://soundcloud.com/user/sets")?.kind)
        assertEquals(SoundCloudLink.Kind.UserReposts("user"), SoundCloudLink.parseUrl("https://soundcloud.com/user/reposts")?.kind)
        assertEquals(SoundCloudLink.Kind.UserProfile("user"), SoundCloudLink.parseUrl("https://soundcloud.com/user")?.kind)
        assertEquals(SoundCloudLink.Kind.PlaylistId("12345", null), SoundCloudLink.parseUrl("https://api-v2.soundcloud.com/playlists/12345")?.kind)
        assertNull(SoundCloudLink.parseUrl("https://soundcloud.com/discover"))
    }

    @Test
    fun parsesSoundCloudHydrationAndTracks() {
        val html = """
            <html><head></head><body>
            <script>window.__sc_hydration = [{"hydratable":"apiClient","data":{"id":"QhVEWrrJKvW4uSU5u5EoI0FTXYUGzy5k","isExpiring":true}},{"hydratable":"playlist","data":{"id":123,"title":"Chill"}}];</script>
            </body></html>
        """.trimIndent()
        val hydration = SoundCloudLink.extractHydrationJson(html)
        assertNotNull(hydration)
        assertEquals("QhVEWrrJKvW4uSU5u5EoI0FTXYUGzy5k", SoundCloudLink.extractClientIdFromHydration(hydration!!))

        val goPlusTrackJson = LinkImporter.json.parseToJsonElement(
            """
            {
              "id": 999,
              "title": "𝙈𝙮 𝙇𝙤𝙫𝙚",
              "duration": 30000,
              "full_duration": 215000,
              "artwork_url": "https://i1.sndcdn.com/artworks-abc-large.jpg",
              "user": {"username": "FanChannel"},
              "publisher_metadata": {"artist": "Real Artist", "isrc": "QM42K2179505"}
            }
            """.trimIndent(),
        ) as JsonObject
        val goPlusTrack = SoundCloudLink.parseTrack(goPlusTrackJson)
        assertNotNull(goPlusTrack)
        assertEquals("My Love", goPlusTrack!!.title)
        assertEquals("Real Artist", goPlusTrack.artist)
        assertEquals(215_000L, goPlusTrack.durationMs)
        assertEquals("QM42K2179505", goPlusTrack.isrc)
        assertEquals("soundcloud:track:999", goPlusTrack.sourceId)
        assertEquals("https://i1.sndcdn.com/artworks-abc-t500x500.jpg", goPlusTrack.thumbnailUrl)

        val viJson = LinkImporter.json.parseToJsonElement(
            """
            {
              "id": 1000,
              "title": "Kẻ Điên Tin Vào Tình Yêu",
              "duration": 225000,
              "user": {"username": "Lil Zpoet"}
            }
            """.trimIndent(),
        ) as JsonObject
        val viTrack = SoundCloudLink.parseTrack(viJson)
        assertEquals("Kẻ Điên Tin Vào Tình Yêu", viTrack?.title)

        val suffixArtistJson = LinkImporter.json.parseToJsonElement(
            """
            {
              "id": 1001,
              "title": "1 Phút - Andiez",
              "duration": 376000,
              "user": {"username": "Andiez"},
              "publisher_metadata": {"artist": "Andiez"}
            }
            """.trimIndent(),
        ) as JsonObject
        assertEquals("1 Phút", SoundCloudLink.parseTrack(suffixArtistJson)?.title)

        val prefixArtistJson = LinkImporter.json.parseToJsonElement(
            """
            {
              "id": 1002,
              "title": "Đen - một triệu like",
              "duration": 262000,
              "user": {"username": "denvau"},
              "publisher_metadata": {"artist": "Đen"}
            }
            """.trimIndent(),
        ) as JsonObject
        assertEquals("một triệu like", SoundCloudLink.parseTrack(prefixArtistJson)?.title)
    }

    @Test
    fun capturedCredentialsSeparatesOAuthTokensFromBearers() {
        val creds = CapturedCredentials()
        creds.addHeader("Authorization", "OAuth 2-123456-789012345-abcdef123456", "https://api-v2.soundcloud.com/me")
        assertEquals(listOf("2-123456-789012345-abcdef123456"), creds.untriedOAuthTokens("soundcloud.com"))
        assertTrue(creds.untriedBearers("spotify.com").isEmpty())
        assertTrue(creds.untriedOAuthTokens("spotify.com").isEmpty())
    }

    @Test
    fun parsesSpotifyEmbedNextDataAndBase64InitialStateAndSingleTrack() {
        val nextHtml = """
            <html><body><script id="__NEXT_DATA__" type="application/json">
            {"props":{"pageProps":{"state":{"data":{"entity":{
              "name":"Late Night",
              "subtitle":"Curator\u00A0Name",
              "coverArt":{"sources":[{"url":"https://i.scdn.co/sm.jpg","width":300},{"url":"https://i.scdn.co/lg.jpg","width":640}]},
              "trackList":[{"title":"Nightcall","subtitle":"Kavinsky","duration":258000,"uri":"spotify:track:0U0ldCRmgCqhVvD6ksG63j"}]
            }}}}}}
            </script></body></html>
        """.trimIndent()
        val parsedNext = LinkImporter.parseSpotifyEmbed(nextHtml, "playlist")
        assertEquals(ImportSource.SPOTIFY, parsedNext.provider)
        assertEquals(1, parsedNext.playlists["Late Night"]?.size)
        assertEquals("Kavinsky", parsedNext.playlists["Late Night"]?.first()?.artist)
        assertEquals("https://i.scdn.co/lg.jpg", parsedNext.playlistCovers["Late Night"])

        // base64 initial-state fallback
        val b64Payload = Base64.getEncoder().encodeToString(
            """{"data":{"entity":{"name":"Solo Track","artists":[{"name":"Daft Punk"}],"duration":200000,"uri":"spotify:track:1111111111111111111111"}}}""".toByteArray(),
        )
        val b64Html = """<html><body><script id="initial-state" type="text/plain">$b64Payload</script></body></html>"""
        val parsedTrack = LinkImporter.parseSpotifyEmbed(b64Html, "track")
        assertEquals(1, parsedTrack.playlists["Solo Track"]?.size)
        assertEquals("Daft Punk", parsedTrack.playlists["Solo Track"]?.first()?.artist)
    }

    @Test
    fun parsesTidalJsonLdHtmlFallback() {
        val html = """
            <html><head>
            <meta property="og:image" content="https://resources.tidal.com/images/cover.jpg"/>
            <script type="application/ld+json">
            {
              "@type": "MusicPlaylist",
              "name": "Hi-Res Essentials",
              "track": [
                {"name": "Bohemian Rhapsody", "byArtist": {"name": "Queen"}, "inAlbum": {"name": "A Night at the Opera"}, "isrcCode": "GBUM71029604"}
              ]
            }
            </script>
            </head></html>
        """.trimIndent()
        val parsed = LinkImporter.parseTidalHtml(
            html = html,
            type = "playlist",
            id = "12345678-1234-1234-1234-1234567890ab",
            pageUrl = "https://tidal.com/browse/playlist/12345678-1234-1234-1234-1234567890ab",
        )
        assertNotNull(parsed)
        assertEquals(ImportSource.TIDAL, parsed!!.provider)
        val tracks = parsed.playlists["Hi-Res Essentials"]
        assertNotNull(tracks)
        assertEquals(1, tracks!!.size)
        assertEquals("Bohemian Rhapsody", tracks[0].title)
        assertEquals("Queen", tracks[0].artist)
        assertEquals("GBUM71029604", tracks[0].isrc)
    }
}
