package com.azhapps.lagbot.media.slskd

import com.azhapps.lagbot.model.Track
import java.text.Normalizer

/** What we search Soulseek for, derived from a (messy) YouTube title. */
data class SearchTerms(
    val artist: String?,
    val title: String,
    /** The untouched source title, used to tell whether words like "live" or "remix" were intended. */
    val original: String,
) {
    val query: String get() = TitleParser.normalize(listOfNotNull(artist, title).joinToString(" "))

    val titleQuery: String get() = TitleParser.normalize(title)
}

object TitleParser {
    private const val NOISE =
        "official|video|audio|lyrics?|lyric video|visuali[sz]er|hd|hq|4k|8k|mv|m/v|remaster(?:ed)?(?: \\d{4})?|" +
            "explicit|music video|full album|clip officiel|color coded"

    private val noiseGroup =
        Regex("""[(\[{][^)\]}]*\b(?:$NOISE)\b[^)\]}]*[)\]}]""", RegexOption.IGNORE_CASE)

    private val featuring =
        Regex("""\s*[(\[]?\s*\b(?:feat|ft|featuring)\b\.?[^)\]]*[)\]]?""", RegexOption.IGNORE_CASE)

    private val separator = Regex("""\s+[-–—|]\s+""")

    fun parse(track: Track): SearchTerms {
        val original = track.title

        // Structured metadata (present on auto-generated "Topic" uploads) beats guessing from the title.
        if (!track.trackName.isNullOrBlank()) {
            return SearchTerms(track.artist?.takeIf { it.isNotBlank() }, stripFeaturing(clean(track.trackName)), original)
        }

        val cleaned = clean(original)
        val parts = cleaned.split(separator, limit = 2)
        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            return SearchTerms(stripFeaturing(parts[0]), stripFeaturing(parts[1]), original)
        }
        return SearchTerms(cleanUploader(track.uploader), stripFeaturing(cleaned), original)
    }

    private fun clean(text: String): String =
        text.replace(noiseGroup, " ").replace(Regex("""\s+"""), " ").trim().trim('-', '–', '—', '|', ' ')

    private fun stripFeaturing(text: String): String = text.replace(featuring, "").trim()

    private fun cleanUploader(uploader: String?): String? =
        uploader?.replace(Regex("""(?i)\s*-\s*topic$|vevo$|\s+official$"""), "")?.trim()?.takeIf { it.isNotBlank() }

    /** Lowercase, strip accents and punctuation, collapse whitespace. */
    fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    fun tokens(text: String): List<String> = normalize(text).split(' ').filter { it.isNotEmpty() }
}
