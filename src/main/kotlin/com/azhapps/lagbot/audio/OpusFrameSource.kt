package com.azhapps.lagbot.audio

import kotlinx.coroutines.delay

/**
 * A stream of 20 ms Opus frames, ready to be handed to a Discord voice connection.
 * Implementations decode/transcode in the background; [poll] must never block.
 */
interface OpusFrameSource : AutoCloseable {
    /** The next frame, or null if none is ready right now. */
    fun poll(): ByteArray?

    /** Frames currently buffered and ready to be polled. */
    val buffered: Int

    /** True once the producer has stopped (end of track, error or closed). Buffered frames may remain. */
    val producerEnded: Boolean

    /** Total frames handed out so far. */
    val framesDelivered: Long

    /** True when the producer has ended and every frame has been consumed. */
    val isFinished: Boolean get() = producerEnded && buffered == 0

    /** The most recent error output from whatever produces the audio (yt-dlp, ffmpeg), if any. */
    val lastError: String? get() = null
}

/**
 * Waits until enough audio is buffered to start without stuttering.
 * Returns false if the source ended or timed out without producing any audio at all.
 */
suspend fun OpusFrameSource.awaitPrebuffer(minFrames: Int = 25, timeoutMs: Long): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (buffered >= minFrames) return true
        if (producerEnded) return buffered > 0
        delay(50)
    }
    return buffered > 0
}
