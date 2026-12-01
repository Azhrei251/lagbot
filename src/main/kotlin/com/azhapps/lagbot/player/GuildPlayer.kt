package com.azhapps.lagbot.player

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.azhapps.lagbot.audio.AudioPipeline
import com.azhapps.lagbot.audio.OpusFrameSource
import com.azhapps.lagbot.audio.awaitPrebuffer
import com.azhapps.lagbot.config.PlayerConfig
import com.azhapps.lagbot.discord.MessageSender
import com.azhapps.lagbot.discord.VoiceConnector
import com.azhapps.lagbot.media.ResolvedAudio
import com.azhapps.lagbot.media.ToolUpdater
import com.azhapps.lagbot.media.TrackResolver
import com.azhapps.lagbot.model.Track
import com.azhapps.lagbot.util.Format

private val log = KotlinLogging.logger {}

sealed interface StartResult {
    data object Started : StartResult

    data object AlreadyPlaying : StartResult

    data object QueueEmpty : StartResult

    data class BusyElsewhere(val channelId: Long) : StartResult
}

data class PlayerSnapshot(
    val current: Track?,
    val upcoming: List<Track>,
    val loop: Boolean,
    val playing: Boolean,
)

/**
 * Queue and playback state for one guild. All state changes go through [mutex]; the playback loop runs in
 * its own coroutine and posts high-level status messages to the channel where a command was last used.
 */
class GuildPlayer(
    private val guildId: Long,
    private val scope: CoroutineScope,
    private val voice: VoiceConnector,
    private val messages: MessageSender,
    private val resolver: TrackResolver,
    private val audio: AudioPipeline,
    private val updater: ToolUpdater?,
    private val config: PlayerConfig,
) {
    private val mutex = Mutex()
    private val queue = ArrayDeque<Track>()
    private var current: Track? = null
    private var loop = false
    private var playing = false
    private var playbackJob: Job? = null
    private var idleJob: Job? = null

    @Volatile
    private var skipRequested = false

    @Volatile
    private var requeueCurrent = true

    /** Where status messages go: the channel of the most recent command. */
    @Volatile
    var announceChannelId: Long? = null

    /** Adds a track. Returns how many tracks are ahead of it, or null if the queue is full. */
    suspend fun enqueue(track: Track, playPosition: PlayPosition): Int? = mutex.withLock {
        if (queue.size >= config.maxQueueSize) return@withLock null
        val numAhead = when (playPosition) {
            PlayPosition.NEXT -> {
                queue.addFirst(track)
                if (current == null) 0 else 1
            }

            PlayPosition.LAST -> {
                queue.addLast(track)
                queue.size - 1 + (if (current != null) 1 else 0)
            }
        }
        if (queue.size <= config.prefetchDepth) resolver.prefetch(track)
        numAhead
    }

    suspend fun start(voiceChannelId: Long): StartResult = mutex.withLock {
        idleJob?.cancel()
        val connected = voice.connectedChannelId(guildId)
        if (playing) {
            return@withLock if (connected == null || connected == voiceChannelId) {
                StartResult.AlreadyPlaying
            } else {
                StartResult.BusyElsewhere(connected)
            }
        }
        if (queue.isEmpty()) return@withLock StartResult.QueueEmpty
        if (connected != voiceChannelId) voice.connect(guildId, voiceChannelId)
        playing = true
        playbackJob = scope.launch { runLoop() }
        StartResult.Started
    }

    /** Stops playback and leaves voice. The interrupted track goes back to the front of the queue. */
    suspend fun stop(): Boolean {
        idleJob?.cancel()
        val job = mutex.withLock { if (playing) playbackJob else null }
        job?.cancelAndJoin()
        voice.disconnect(guildId)
        return job != null
    }

    suspend fun skip(): Track? = mutex.withLock {
        if (!playing) return@withLock null
        skipRequested = true
        current
    }

    /** Clears upcoming tracks. The current track finishes but is not re-queued by loop mode. */
    suspend fun clear(): Int = mutex.withLock {
        val removed = queue.size
        queue.clear()
        requeueCurrent = false
        removed
    }

    suspend fun setLoop(enabled: Boolean?): Boolean = mutex.withLock {
        loop = enabled ?: !loop
        loop
    }

    suspend fun snapshot(): PlayerSnapshot = mutex.withLock {
        PlayerSnapshot(current, queue.toList(), loop, playing)
    }

    /** The bot was removed from its voice channel (kicked, channel deleted, …). */
    fun onVoiceLost() {
        scope.launch {
            val job = mutex.withLock { if (playing) playbackJob else null } ?: return@launch
            job.cancelAndJoin()
            announce("🔌 I was disconnected from voice, so playback stopped. The queue is kept — use `/start` to resume.")
        }
    }

    suspend fun shutdown() {
        idleJob?.cancel()
        val job = mutex.withLock { playbackJob }
        job?.cancelAndJoin()
    }

    private suspend fun runLoop() {
        try {
            while (true) {
                val track = mutex.withLock {
                    val next = queue.removeFirstOrNull()
                    if (next == null) {
                        playing = false
                        current = null
                    } else {
                        current = next
                        requeueCurrent = true
                        skipRequested = false
                    }
                    next
                } ?: break

                mutex.withLock { queue.take(config.prefetchDepth) }.forEach(resolver::prefetch)

                try {
                    playTrack(track)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(e) { "Playback of '${track.title}' failed" }
                    announce("⚠️ Couldn't play ${Format.track(track)}: ${e.message ?: e.javaClass.simpleName}")
                }

                mutex.withLock {
                    if (loop && requeueCurrent) queue.addLast(track)
                    current = null
                }
            }
            onQueueFinished()
        } catch (e: CancellationException) {
            restoreAfterInterrupt()
            throw e
        } catch (e: Exception) {
            log.error(e) { "Playback loop crashed" }
            restoreAfterInterrupt()
        }
    }

    private suspend fun restoreAfterInterrupt() = withContext(NonCancellable) {
        mutex.withLock {
            current?.let { queue.addFirst(it) }
            current = null
            playing = false
        }
    }

    private suspend fun playTrack(track: Track) {
        var forceStream = false
        var updateTried = false
        while (true) {
            val resolved = if (forceStream) {
                ResolvedAudio.Stream("the local file couldn't be played")
            } else {
                resolver.resolve(track) { announce(it) }
            }

            val source = open(resolved, track)
            val ready = try {
                source.awaitPrebuffer(timeoutMs = config.prebufferTimeout.inWholeMilliseconds)
            } catch (e: Throwable) {
                source.close()
                throw e
            }

            if (!ready) {
                source.close()
                when {
                    resolved is ResolvedAudio.Local -> {
                        forceStream = true
                        announce("⚠️ The local file for ${Format.track(track)} wouldn't play — using YouTube instead.")
                        continue
                    }

                    !updateTried && updater != null -> {
                        updateTried = true
                        announce("🔄 YouTube playback failed — checking for a yt-dlp update…")
                        if (updater.updateNow("playback failed")) {
                            announce("✅ yt-dlp updated — retrying ${Format.track(track)}.")
                            continue
                        }
                        announce("❌ Couldn't stream ${Format.track(track)} and yt-dlp is already current — skipping it.")
                        return
                    }

                    else -> {
                        announce("❌ Couldn't stream ${Format.track(track)} — skipping it.")
                        return
                    }
                }
            }

            announce(nowPlayingText(track, resolved))
            voice.setSource(guildId, source)
            try {
                monitor(source)
            } finally {
                voice.setSource(guildId, null)
                source.close()
            }
            return
        }
    }

    private suspend fun monitor(source: OpusFrameSource) {
        val startedAt = System.nanoTime()
        while (!source.isFinished && !skipRequested) {
            if (source.framesDelivered == 0L && System.nanoTime() - startedAt > NO_AUDIO_TIMEOUT_NANOS) {
                error("audio never started flowing to the voice channel (check my Connect/Speak permissions)")
            }
            delay(200)
        }
        if (source.isFinished) delay(400) // let the last frames drain
    }

    private fun open(resolved: ResolvedAudio, track: Track): OpusFrameSource = when (resolved) {
        is ResolvedAudio.Local -> audio.openFile(resolved.path)
        is ResolvedAudio.Stream -> audio.openStream(track)
    }

    private fun nowPlayingText(track: Track, resolved: ResolvedAudio): String {
        val origin = when (resolved) {
            is ResolvedAudio.Local ->
                if (resolved.fromLibrary) "📚 local library" else "📥 downloaded via Soulseek just now"

            is ResolvedAudio.Stream ->
                "🌐 YouTube stream" + (resolved.note?.let { " (fallback: $it)" } ?: "")
        }
        return "🎶 Now playing ${Format.track(track)} — requested by ${Format.safe(track.requestedBy)}\nSource: $origin"
    }

    private suspend fun onQueueFinished() {
        announce(
            "⏹️ The queue is finished. I'll leave the voice channel in ${
                config.idleDisconnect.inWholeMinutes.coerceAtLeast(
                    1
                )
            } min unless something new is queued."
        )
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(config.idleDisconnect)
            mutex.withLock {
                if (!playing && queue.isEmpty()) voice.disconnect(guildId)
            }
        }
    }

    private suspend fun announce(text: String) {
        announceChannelId?.let { messages.send(it, text) }
    }

    private companion object {
        const val NO_AUDIO_TIMEOUT_NANOS = 20_000_000_000L
    }
}
