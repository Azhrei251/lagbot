package com.azhapps.lagbot.audio

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedDeque

private val log = KotlinLogging.logger {}

/**
 * Drains a child process's stderr on a daemon thread, logging every line and remembering the most recent ones,
 * so a failed stream can be explained ("Sign in to confirm you're not a bot", "ffmpeg: Invalid data", …).
 */
class StderrTail(process: Process, private val tag: String) {
    private val lines = ConcurrentLinkedDeque<String>()

    init {
        Thread({
            try {
                process.errorStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) {
                        log.warn { "[$tag] $line" }
                        lines.addLast(line)
                        while (lines.size > MAX_LINES) lines.pollFirst()
                    }
                }
            } catch (_: IOException) {
                // process was destroyed
            }
        }, "stderr-$tag").apply {
            isDaemon = true
            start()
        }
    }

    /** The latest line mentioning an error, or just the latest line. */
    fun lastMeaningful(): String? =
        lines.lastOrNull { it.contains("error", ignoreCase = true) } ?: lines.lastOrNull()

    private companion object {
        const val MAX_LINES = 20
    }
}
