package com.azhapps.lagbot

import com.azhapps.lagbot.media.slskd.CandidateRanker
import com.azhapps.lagbot.media.slskd.MatchRules
import com.azhapps.lagbot.media.slskd.SearchTerms
import com.azhapps.lagbot.media.slskd.SoulseekFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CandidateRankerTest {

    private val rules = MatchRules(
        allowedExtensions = setOf("flac", "mp3"),
        minBitrate = 192,
        maxPeerQueue = 100,
        durationToleranceSeconds = 10,
        minScore = 0.6,
    )
    private val ranker = CandidateRanker(rules)
    private val terms = SearchTerms("Daft Punk", "Get Lucky", "Daft Punk - Get Lucky (Official Video)")

    private fun file(
        name: String,
        ext: String = "mp3",
        bitRate: Int? = 320,
        length: Int? = 248,
        freeSlot: Boolean = true,
        queue: Long = 0,
        user: String = "peer",
    ) = SoulseekFile(
        username = user,
        filename = "@@music\\Daft Punk\\Random Access Memories\\$name.$ext",
        size = 9_000_000,
        bitRate = bitRate,
        lengthSeconds = length,
        extension = ext,
        isLocked = false,
        hasFreeUploadSlot = freeSlot,
        queueLength = queue,
        uploadSpeed = 2_000_000,
    )

    @Test
    fun `accepts a clean match`() {
        val ranked = ranker.rank(listOf(file("08 - Get Lucky")), terms, 250)
        assertEquals(1, ranked.size)
        assertTrue(ranked.single().score >= 0.9)
    }

    @Test
    fun `rejects wrong duration low bitrate and other extensions`() {
        val files = listOf(
            file("Get Lucky", length = 400),
            file("Get Lucky", bitRate = 128),
            file("Get Lucky", ext = "wma"),
        )
        assertTrue(ranker.rank(files, terms, 250).isEmpty())
    }

    @Test
    fun `penalises remixes unless the source title asked for one`() {
        val remix = file("Get Lucky (Club Remix)")
        assertTrue(ranker.rank(listOf(remix), terms, 250).isEmpty())

        val remixTerms = SearchTerms("Daft Punk", "Get Lucky", "Daft Punk - Get Lucky (Club Remix)")
        assertEquals(1, ranker.rank(listOf(remix), remixTerms, 250).size)
    }

    @Test
    fun `prefers lossless with a free slot over a busy peer`() {
        val busyMp3 = file("Get Lucky", freeSlot = false, queue = 40, user = "busy")
        val freeFlac = file("Get Lucky", ext = "flac", bitRate = null, user = "free")
        val ranked = ranker.rank(listOf(busyMp3, freeFlac), terms, 250)
        assertEquals("free", ranked.first().file.username)
    }

    @Test
    fun `ignores files that do not contain the title`() {
        assertTrue(ranker.rank(listOf(file("Instant Crush")), terms, 250).isEmpty())
    }
}
