package com.mochyy.mochymusic.importer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundCloudStreamTest {

    @Test
    fun parsesAndBuildsPublicAndPrivateIds() {
        assertEquals("sc:2274875582", SoundCloudStream.mediaId("2274875582"))
        assertEquals("sc:2274875582:s-abc_123", SoundCloudStream.mediaId("2274875582", "s-abc_123"))

        assertTrue(SoundCloudStream.isSoundCloudId("sc:2274875582"))
        assertTrue(SoundCloudStream.isSoundCloudId("sc:2274875582:s-abc_123"))
        assertEquals(SoundCloudStream.TrackRef("2274875582", null), SoundCloudStream.parseMediaId("sc:2274875582"))
        assertEquals(SoundCloudStream.TrackRef("2274875582", "s-abc_123"), SoundCloudStream.parseMediaId("sc:2274875582:s-abc_123"))

        assertFalse(SoundCloudStream.isSoundCloudId(null))
        assertFalse(SoundCloudStream.isSoundCloudId("dQw4w9WgXcQ"))
        assertFalse(SoundCloudStream.isSoundCloudId("LOCAL_12345"))
        assertFalse(SoundCloudStream.isSoundCloudId("sc:notdigits"))
        assertFalse(SoundCloudStream.isSoundCloudId("sc:"))
        assertNull(SoundCloudStream.parseMediaId("sc:abc:s-token"))

        assertEquals(
            SoundCloudStream.TrackRef("12345", null),
            SoundCloudStream.fromSourceId("soundcloud:track:12345"),
        )
        assertEquals(
            SoundCloudStream.TrackRef("12345", "s-secret-9"),
            SoundCloudStream.fromSourceId("soundcloud:track:12345:s-secret-9"),
        )
        assertNull(SoundCloudStream.fromSourceId("spotify:track:12345"))
        assertNull(SoundCloudStream.fromSourceId("soundcloud:track:abc"))
        assertNull(SoundCloudStream.fromSourceId(null))
    }

    @Test
    fun buildsFallbackSongItemWithMetadata() {
        val track = ImportedTrack(
            title = "Midnight Mix",
            artist = "Artist A & Artist B",
            album = null,
            durationMs = 245_800L,
            thumbnailUrl = "https://i1.sndcdn.com/artworks-1-t500x500.jpg",
            sourceId = "soundcloud:track:998877:s-priv",
        )
        val item = SoundCloudStream.toFallbackSongItem(track)!!
        assertEquals("sc:998877:s-priv", item.id)
        assertEquals("Midnight Mix", item.title)
        assertEquals(listOf("Artist A", "Artist B"), item.artists.map { it.name })
        assertEquals(245, item.duration)
        assertEquals("https://i1.sndcdn.com/artworks-1-t500x500.jpg", item.thumbnail)

        val nonSc = track.copy(sourceId = "spotify:track:xyz")
        assertNull(SoundCloudStream.toFallbackSongItem(nonSc))
    }

    @Test
    fun ranksTranscodingsSafelyAndFiltersEncryptedOrHls() {
        val json = """
            {
              "media": {
                "transcodings": [
                  {
                    "url": "https://api-v2.soundcloud.com/media/1/encrypted",
                    "quality": "hq",
                    "snipped": false,
                    "format": { "protocol": "ctr-encrypted-hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"" }
                  },
                  {
                    "url": "https://api-v2.soundcloud.com/media/1/snipped-prog",
                    "quality": "sq",
                    "snipped": true,
                    "format": { "protocol": "progressive", "mime_type": "audio/mpeg" }
                  },
                  {
                    "url": "https://api-v2.soundcloud.com/media/1/legacy-mpegurl",
                    "quality": "sq",
                    "snipped": false,
                    "format": { "protocol": "hls", "mime_type": "audio/mpegurl" }
                  },
                  {
                    "url": "https://api-v2.soundcloud.com/media/1/hls-mp4-lq",
                    "quality": "lq",
                    "snipped": false,
                    "format": { "protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"" }
                  },
                  {
                    "url": "https://api-v2.soundcloud.com/media/1/hls-mp4-sq",
                    "quality": "sq",
                    "snipped": false,
                    "format": { "protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"" }
                  },
                  {
                    "url": "https://api-v2.soundcloud.com/media/1/prog-sq",
                    "quality": "sq",
                    "snipped": false,
                    "format": { "protocol": "progressive", "mime_type": "audio/mpeg" }
                  }
                ]
              }
            }
        """.trimIndent()
        val trackObj = Json.parseToJsonElement(json) as JsonObject

        val allRanked = SoundCloudStream.selectTranscodings(trackObj, allowHls = true).map { it.url.substringAfterLast('/') }
        assertEquals(
            listOf("prog-sq", "hls-mp4-sq", "hls-mp4-lq", "legacy-mpegurl", "snipped-prog"),
            allRanked,
        )

        val progressiveOnly = SoundCloudStream.selectTranscodings(trackObj, allowHls = false).map { it.url.substringAfterLast('/') }
        assertEquals(listOf("prog-sq", "snipped-prog"), progressiveOnly)
    }

    @Test
    fun invalidateDoesNotThrow() {
        SoundCloudStream.invalidate("sc:12345")
        SoundCloudStream.invalidate("sc:12345:s-secret")
    }
}
