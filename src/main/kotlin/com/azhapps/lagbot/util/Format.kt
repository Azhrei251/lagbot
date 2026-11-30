package com.azhapps.lagbot.util

import com.azhapps.lagbot.model.Track

object Format {
    /** Escapes markdown and defuses @mentions so user-controlled text cannot ping anyone. */
    fun safe(text: String): String =
        text.replace(Regex("""([\\*_`~|>])"""), "\\\\$1").replace("@", "@\u200B")

    fun duration(seconds: Long?): String {
        if (seconds == null || seconds < 0) return "?:??"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    fun track(track: Track): String = "**${safe(track.title)}** (${duration(track.durationSeconds)})"

    fun truncate(text: String, max: Int = 1900): String =
        if (text.length <= max) text else text.take(max - 1) + "…"
}
