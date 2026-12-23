package com.mochyy.mochymusic.importer

import com.mochyy.mochymusic.module.catalog.CatalogArtistRef
import com.mochyy.mochymusic.module.catalog.SongItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMatcherTest {

    @Test
    fun titleNoiseIsStripped() {
        assertEquals("yesterday", TrackMatcher.normalizeTitle("Yesterday - Remastered 2009"))
        assertEquals("solar eclipse", TrackMatcher.normalizeTitle("Solar Eclipse (feat. Don Toliver)"))
        assertEquals("song", TrackMatcher.normalizeTitle("Song [Official Music Video]"))
        assertEquals("song", TrackMatcher.normalizeTitle("Song feat. Someone"))
        // a remix is a different song, so it must survive cleaning
        assertEquals("song remix", TrackMatcher.normalizeTitle("Song (Remix)"))
        assertEquals("cafe", TrackMatcher.normalizeText("Café"))
    }

    @Test
    fun artistsSplitOnCommonSeparators() {
        assertEquals(listOf("Pitbull", "Sensato"), TrackMatcher.splitArtists("Pitbull, Sensato"))
        assertEquals(listOf("Drake", "Don Toliver"), TrackMatcher.splitArtists("Drake & Don Toliver"))
        assertEquals(listOf("A", "B", "C"), TrackMatcher.splitArtists("A feat. B, C"))
    }

    @Test
    fun similarityHandlesScriptsWithoutSpaces() {
        assertEquals(1.0, TrackMatcher.similarity("夜に駆ける", "夜に駆ける"), 0.0)
        assertTrue(TrackMatcher.similarity("夜に駆ける", "夜に駆けるyoasobi") >= 0.8)
        assertTrue(TrackMatcher.similarity("blinding lights", "lights blinding") >= 0.99)
        assertTrue(TrackMatcher.similarity("blinding lights", "save your tears") < 0.4)
    }

    @Test
    fun rejectsSameTitleFromDifferentArtist() {
        val target = ImportedTrack(
            title = "Lost Umbrella",
            artist = "INABAKUMORI",
            album = null,
            durationMs = 200_000L,
        )
        val wrongArtist = SongItem(
            id = "wrong1",
            title = "Lost Umbrella",
            artists = listOf(CatalogArtistRef(name = "hrstnk", id = null)),
            album = null,
            duration = 200,
            thumbnail = "",
            explicit = false,
        )
        val rightArtist = SongItem(
            id = "right1",
            title = "Lost Umbrella",
            artists = listOf(CatalogArtistRef(name = "INABAKUMORI", id = null)),
            album = null,
            duration = 200,
            thumbnail = "",
            explicit = false,
        )

        val matcher = TrackMatcher()
        val wrongScore = matcher.score(target, wrongArtist)
        val rightScore = matcher.score(target, rightArtist)
        assertTrue("Expected wrongScore < 0.5 but was $wrongScore", wrongScore < 0.5)
        assertTrue("Expected rightScore >= 0.8 but was $rightScore", rightScore >= 0.8)
        assertNull(matcher.pick(target, listOf(wrongArtist to wrongScore)))
        assertEquals(rightArtist, matcher.pick(target, listOf(wrongArtist to wrongScore, rightArtist to rightScore)))
    }

    @Test
    fun matchesSoundCloudEmbeddedArtistFromFanUploader() {
        val target = ImportedTrack(
            title = "Thì Thôi - Reddy",
            artist = "ngoc huyen",
            album = null,
            durationMs = 356_000L,
        )
        val candidate = SongItem(
            id = "sc1",
            title = "Thì Thôi",
            artists = listOf(CatalogArtistRef(name = "Reddy", id = null)),
            album = null,
            duration = 356,
            thumbnail = "",
            explicit = false,
        )
        val matcher = TrackMatcher(source = ImportSource.SOUNDCLOUD)
        val score = matcher.score(target, candidate)
        assertTrue("Expected score >= 0.8 but was $score", score >= 0.8)
        assertEquals(candidate, matcher.pick(target, listOf(candidate to score)))
    }

    @Test
    fun matchesSoundCloudFanReuploadWithExactTitleAndDuration() {
        val target = ImportedTrack(
            title = "Kẻ Điên Tin Vào Tình Yêu (Lofi Ver.) - Lil Zpoet x Freak D",
            artist = "#Hwungg 🥀",
            album = null,
            durationMs = 225_500L,
        )
        val candidate = SongItem(
            id = "sc2",
            title = "Kẻ Điên Tin Vào Tình Yêu (Lofi Ver.) - Lil Zpoet x Freak D",
            artists = listOf(CatalogArtistRef(name = "Freak D Music", id = null)),
            album = null,
            duration = 226,
            thumbnail = "",
            explicit = false,
        )
        val matcher = TrackMatcher(source = ImportSource.SOUNDCLOUD)
        val score = matcher.score(target, candidate)
        assertTrue("Expected score >= 0.8 but was $score", score >= 0.8)
        assertEquals(candidate, matcher.pick(target, listOf(candidate to score)))
    }

    @Test
    fun fallsBackToSoundCloudIdWhenCatalogUnavailable() = kotlinx.coroutines.runBlocking {
        val scTrack = ImportedTrack(
            title = "SoundCloud Exclusive Remix",
            artist = "DJ Test",
            album = null,
            durationMs = 215_000L,
            thumbnailUrl = "https://i1.sndcdn.com/artworks-test-t500x500.jpg",
            sourceId = "soundcloud:track:2274875582",
        )
        val otherTrack = ImportedTrack(
            title = "Other Track",
            artist = "Some Artist",
            album = null,
            durationMs = 180_000L,
        )
        val scMatched = TrackMatcher(source = ImportSource.SOUNDCLOUD).match(scTrack)
        assertEquals("sc:2274875582", scMatched?.id)
        assertEquals("SoundCloud Exclusive Remix", scMatched?.title)
        assertEquals(215, scMatched?.duration)
        assertNull(TrackMatcher(source = ImportSource.SPOTIFY).match(otherTrack))
    }
}
