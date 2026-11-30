package com.azhapps.lagbot

import com.azhapps.lagbot.media.slskd.TitleParser
import com.azhapps.lagbot.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TitleParserTest {

    private fun track(
        title: String,
        uploader: String? = null,
        artist: String? = null,
        trackName: String? = null,
    ) = Track("id", title, uploader, artist, trackName, 200, "https://example.test", "tester")

    @Test
    fun `splits artist and title and removes video noise`() {
        val terms = TitleParser.parse(track("Daft Punk - Get Lucky (Official Video) [HD]"))
        assertEquals("Daft Punk", terms.artist)
        assertEquals("Get Lucky", terms.title)
        assertEquals("daft punk get lucky", terms.query)
    }

    @Test
    fun `drops featuring credits`() {
        val terms = TitleParser.parse(track("Artist - Song (feat. Someone Else)"))
        assertEquals("Song", terms.title)
    }

    @Test
    fun `keeps meaningful brackets such as live or remix`() {
        val terms = TitleParser.parse(track("Artist - Song (Live at Wembley)"))
        assertEquals("Song (Live at Wembley)", terms.title)
    }

    @Test
    fun `prefers structured metadata when present`() {
        val terms = TitleParser.parse(track("whatever", uploader = "Artist - Topic", artist = "Real Artist", trackName = "Real Title"))
        assertEquals("Real Artist", terms.artist)
        assertEquals("Real Title", terms.title)
    }

    @Test
    fun `falls back to the uploader when the title has no separator`() {
        val terms = TitleParser.parse(track("Just A Song", uploader = "Some Band - Topic"))
        assertEquals("Some Band", terms.artist)
        assertEquals("Just A Song", terms.title)
    }

    @Test
    fun `no artist when nothing identifies one`() {
        assertNull(TitleParser.parse(track("Just A Song")).artist)
    }

    @Test
    fun `normalize strips accents and punctuation`() {
        assertEquals("beyonce halo", TitleParser.normalize("Beyoncé — Halo!"))
    }
}
