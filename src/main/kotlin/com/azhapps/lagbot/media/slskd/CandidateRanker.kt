package com.azhapps.lagbot.media.slskd

import com.azhapps.lagbot.config.SlskdConfig
import kotlin.math.abs

data class MatchRules(
    val allowedExtensions: Set<String>,
    val minBitrate: Int,
    val maxPeerQueue: Long,
    val durationToleranceSeconds: Long,
    val minScore: Double,
)

fun SlskdConfig.matchRules() = MatchRules(
    allowedExtensions = allowedExtensions.toSet(),
    minBitrate = minBitrate,
    maxPeerQueue = maxPeerQueue.toLong(),
    durationToleranceSeconds = durationTolerance.inWholeSeconds,
    minScore = minMatchScore,
)

data class ScoredFile(val file: SoulseekFile, val score: Double, val rank: Double)

/** Counts why candidate files were rejected, so "found files but none acceptable" can be explained in the logs. */
class RankStats {
    private val counts = linkedMapOf<String, Int>()

    fun reject(reason: String) {
        counts.merge(reason, 1, Int::plus)
    }

    override fun toString(): String =
        if (counts.isEmpty()) "none" else counts.entries.joinToString(", ") { "${it.key}=${it.value}" }
}

/**
 * Filters Soulseek results down to files that are plausibly the requested track, then orders them by
 * how likely the download is to be fast and good. A wrong file is worse than a slow one, so the match
 * score is strict and the peer/quality bonuses only break ties between acceptable matches.
 */
class CandidateRanker(private val rules: MatchRules) {

    private fun reject(stats: RankStats?, reason: String): ScoredFile? {
        stats?.reject(reason)
        return null
    }

    private val lossless = setOf("flac", "wav", "ape", "alac", "wv")

    // Variants that are almost never what someone wants unless the YouTube title asked for them.
    private val unwanted = setOf(
        "live", "remix", "cover", "karaoke", "instrumental", "acoustic", "demo",
        "slowed", "sped", "nightcore", "reverb", "bootleg", "mashup",
    )

    fun rank(
        files: List<SoulseekFile>,
        terms: SearchTerms,
        durationSeconds: Long?,
        stats: RankStats? = null,
    ): List<ScoredFile> {
        val titleTokens = TitleParser.tokens(terms.title)
        if (titleTokens.isEmpty()) return emptyList()
        val artistTokens = terms.artist?.let(TitleParser::tokens).orEmpty()
        val wanted = (TitleParser.tokens(terms.original) + titleTokens + artistTokens).toSet()

        return files.asSequence()
            .mapNotNull { score(it, titleTokens, artistTokens, wanted, durationSeconds, stats) }
            .filter {
                val ok = it.score >= rules.minScore
                if (!ok) stats?.reject("name mismatch")
                ok
            }
            .sortedByDescending { it.rank }
            .toList()
    }

    private fun score(
        file: SoulseekFile,
        titleTokens: List<String>,
        artistTokens: List<String>,
        wanted: Set<String>,
        durationSeconds: Long?,
        stats: RankStats?,
    ): ScoredFile? {
        if (file.isLocked) return reject(stats, "locked")
        if (file.extension !in rules.allowedExtensions) return reject(stats, "extension")
        if (file.queueLength > rules.maxPeerQueue) return reject(stats, "peer queue too long")

        val isLossless = file.extension in lossless
        if (!isLossless) {
            val bitrate = file.bitRate
            if (bitrate != null && bitrate > 0 && bitrate < rules.minBitrate) return reject(stats, "bitrate")
        }

        val length = file.lengthSeconds?.takeIf { it > 0 }
        if (length != null && durationSeconds != null && abs(length - durationSeconds) > rules.durationToleranceSeconds) {
            return reject(stats, "duration")
        }

        val baseTokens = TitleParser.tokens(file.baseName.substringBeforeLast('.')).toSet()
        val pathTokens = TitleParser.tokens(
            file.filename.replace('\\', '/').split('/').takeLast(3).joinToString(" "),
        ).toSet()

        val titleHit = titleTokens.count { it in baseTokens }.toDouble() / titleTokens.size
        val artistHit =
            if (artistTokens.isEmpty()) 1.0 else artistTokens.count { it in pathTokens }.toDouble() / artistTokens.size

        var score = if (artistTokens.isEmpty()) titleHit else titleHit * 0.75 + artistHit * 0.25
        if (unwanted.any { it in baseTokens && it !in wanted }) score *= 0.5
        if (length == null) score *= 0.9

        val quality = when {
            isLossless -> 3.0
            (file.bitRate ?: 0) >= 320 -> 2.0
            else -> 0.0
        }
        val rank = score * 100 +
            (if (file.hasFreeUploadSlot) 10 else 0) -
            minOf(file.queueLength, 50L) * 0.1 +
            minOf(file.uploadSpeed / 1_000_000.0, 5.0) +
            quality
        return ScoredFile(file, score, rank)
    }
}
