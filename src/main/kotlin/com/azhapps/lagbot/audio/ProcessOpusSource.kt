package com.azhapps.lagbot.audio

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

private val log = KotlinLogging.logger {}

/**
 * Reads Ogg/Opus from the stdout of the last process in [processes] (typically ffmpeg) on a
 * background thread. The bounded queue provides back-pressure: when it is full the reader blocks,
 * the pipe fills up and ffmpeg (and yt-dlp upstream of it) simply pause.
 */
class ProcessOpusSource(
    private val processes: List<Process>,
    label: String,
    /** Stderr collectors, most important first (the downloader before ffmpeg). */
    private val errors: List<StderrTail> = emptyList(),
) : OpusFrameSource {

    private val queue = ArrayBlockingQueue<ByteArray>(CAPACITY)
    private val delivered = AtomicLong(0)

    @Volatile
    private var ended = false

    private val reader = Thread({ readLoop() }, "opus-reader-$label").apply {
        isDaemon = true
        start()
    }

    private fun readLoop() {
        try {
            val ogg = OggOpusReader(processes.last().inputStream)
            while (true) {
                val packet = ogg.nextPacket() ?: break
                queue.put(packet)
            }
        } catch (_: InterruptedException) {
            // closed
        } catch (e: IOException) {
            log.debug { "Opus reader stopped: ${e.message}" }
        } finally {
            ended = true
        }
    }

    override fun poll(): ByteArray? = queue.poll()?.also { delivered.incrementAndGet() }

    override val buffered: Int get() = queue.size

    override val producerEnded: Boolean get() = ended

    override val framesDelivered: Long get() = delivered.get()

    override val lastError: String? get() = errors.firstNotNullOfOrNull { it.lastMeaningful() }

    override fun close() {
        reader.interrupt()
        processes.forEach { p ->
            p.descendants().forEach { it.destroy() }
            p.destroy()
        }
        // Make sure nothing lingers if a process ignores SIGTERM.
        Thread({
            Thread.sleep(3_000)
            processes.forEach { p ->
                if (p.isAlive) {
                    p.descendants().forEach { it.destroyForcibly() }
                    p.destroyForcibly()
                }
            }
        }, "opus-reaper").apply {
            isDaemon = true
            start()
        }
    }

    private companion object {
        /** 250 frames = 5 seconds of audio. */
        const val CAPACITY = 250
    }
}
