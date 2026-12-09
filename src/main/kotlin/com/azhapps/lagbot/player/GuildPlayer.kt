package com.azhapps.lagbot.player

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
import kotlin.time.TimeSource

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
 * its own coroutine. Instead of posting messages, the player keeps a single live "player panel" embed up to date
 * (see [PanelPublisher]) in the channel where a command was last used.
 *
 * The optional `by` arguments are the display name of whoever ran the command; when given, they show up in the
 * panel's activity feed ("Alice skipped …").
 */
class GuildPlayer(
    private val guildId: Long,
    private val scope: CoroutineScope,
    private val voice: VoiceConnector,
    messages: MessageSender,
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

    // What the panel shows. Guarded by [mutex], except [currentSource] which is only a volatile reference.
    private var phase = PanelPhase.IDLE
    private var status: String? = null
    private var sourceLabel: String? = null
    private var note: String? = null
    private val activity = ArrayDeque<String>()

    @Volatile
    private var currentSource: OpusFrameSource? = null

    @Volatile
    private var skipRequested = false

    @Volatile
    private var requeueCurrent = true

    /** Where the player panel lives: the channel of the most recent command. */
    @Volatile
    var announceChannelId: Long? = null

    private val panel = PanelPublisher(
        scope = scope,
        messages = messages,
        channelId = { announceChannelId },
        state = { panelState() },
        bump = BumpPolicy(config.panelBumpAfterMessages, config.panelBumpInterval),
    )

    /** Adds a track. Returns how many tracks are ahead of it, or null if the queue is full. */
    suspend fun enqueue(track: Track, playPosition: PlayPosition): Int? {
        val ahead = mutex.withLock {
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
            addActivity("➕ ${Format.safe(track.requestedBy)} queued ${bold(track)} ${playPosition.name.lowercase()}")
            numAhead
        }
        panel.request()
        return ahead
    }

    suspend fun start(voiceChannelId: Long): StartResult {
        val result: StartResult = mutex.withLock {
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
            note = null
            playbackJob = scope.launch { runLoop() }
            StartResult.Started
        }
        panel.request()
        return result
    }

    /** Stops playback and leaves voice. The interrupted track goes back to the front of the queue. */
    suspend fun stop(by: String? = null): Boolean {
        idleJob?.cancel()
        val job = mutex.withLock { if (playing) playbackJob else null }
        job?.cancelAndJoin()
        voice.disconnect(guildId)
        if (job != null) {
            mutex.withLock {
                note = "⏹️ Stopped — `/start` resumes the queue."
                addActivity("⏹️ ${by?.let { "${Format.safe(it)} stopped" } ?: "Stopped"} playback")
            }
        }
        panel.request()
        return job != null
    }

    suspend fun skip(by: String? = null): Track? {
        val skipped = mutex.withLock {
            if (!playing) return@withLock null
            skipRequested = true
            current?.also {
                addActivity("⏭️ ${by?.let { name -> "${Format.safe(name)} skipped" } ?: "Skipped"} ${bold(it)}")
            }
        }
        if (skipped != null) panel.request()
        return skipped
    }

    /** Clears upcoming tracks. The current track finishes but is not re-queued by loop mode. */
    suspend fun clear(by: String? = null): Int {
        val removed = mutex.withLock {
            val count = queue.size
            queue.clear()
            requeueCurrent = false
            if (count > 0) {
                addActivity("🧹 ${by?.let { "${Format.safe(it)} cleared" } ?: "Cleared"} $count upcoming track(s)")
            }
            count
        }
        panel.request()
        return removed
    }

    suspend fun setLoop(enabled: Boolean?, by: String? = null): Boolean {
        val value = mutex.withLock {
            loop = enabled ?: !loop
            addActivity("🔁 Loop turned ${if (loop) "on" else "off"}" + (by?.let { " by ${Format.safe(it)}" } ?: ""))
            loop
        }
        panel.request()
        return value
    }

    suspend fun snapshot(): PlayerSnapshot = mutex.withLock {
        PlayerSnapshot(current, queue.toList(), loop, playing)
    }

    /** The bot was removed from its voice channel (kicked, channel deleted, …). */
    fun onVoiceLost() {
        scope.launch {
            val job = mutex.withLock { if (playing) playbackJob else null } ?: return@launch
            job.cancelAndJoin()
            mutex.withLock {
                note = "🔌 Disconnected from voice — `/start` resumes the queue."
                addActivity("🔌 I was disconnected from the voice channel")
            }
            panel.request()
        }
    }

    suspend fun shutdown() {
        idleJob?.cancel()
        val job = mutex.withLock { playbackJob }
        job?.cancelAndJoin()
        panel.close()
    }

    // ---- playback loop -------------------------------------------------------------------------------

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
                        phase = PanelPhase.PREPARING
                        status = "🔎 Looking up the audio…"
                        sourceLabel = null
                        note = null
                    }
                    next
                } ?: break
                panel.request()

                mutex.withLock { queue.take(config.prefetchDepth) }.forEach(resolver::prefetch)

                try {
                    playTrack(track)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(e) { "Playback of '${track.title}' failed" }
                    logActivity("⚠️ Couldn't play ${bold(track)}: ${Format.safe(e.message ?: e.javaClass.simpleName)}")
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
            phase = PanelPhase.IDLE
            status = null
            sourceLabel = null
        }
        panel.request()
    }

    private suspend fun playTrack(track: Track) {
        var forceStream = false
        var updateTried = false
        while (true) {
            val resolved = if (forceStream) {
                ResolvedAudio.Stream("the local file couldn't be played")
            } else {
                resolver.resolve(track) { setStatus(it) }
            }

            setStatus("🎧 Opening the audio…")
            log.info { "Opening audio for '${track.title}' (${describe(resolved)})" }
            val openedAt = TimeSource.Monotonic.markNow()
            val source = open(resolved, track)
            val ready = try {
                source.awaitPrebuffer(timeoutMs = config.prebufferTimeout.inWholeMilliseconds)
            } catch (e: Throwable) {
                source.close()
                throw e
            }

            if (!ready) {
                delay(300) // let the stderr readers catch up with the failed process
                val reason = source.lastError?.replace('`', '\'')?.take(200)?.let { " (`$it`)" } ?: ""
                source.close()
                when {
                    resolved is ResolvedAudio.Local -> {
                        log.warn { "No audio produced from local file ${resolved.path}; falling back to YouTube" }
                        forceStream = true
                        logActivity("⚠️ The local file wouldn't play — using YouTube instead")
                        continue
                    }
                    !updateTried && updater != null -> {
                        updateTried = true
                        setStatus("🔄 YouTube playback failed$reason — checking for a yt-dlp update…")
                        if (updater.updateNow("playback failed")) {
                            logActivity("✅ yt-dlp updated — retrying ${bold(track)}")
                            continue
                        }
                        logActivity("❌ Couldn't stream ${bold(track)}$reason and yt-dlp is already current — skipped")
                        return
                    }
                    else -> {
                        logActivity("❌ Couldn't stream ${bold(track)}$reason — skipped")
                        return
                    }
                }
            }

            log.info { "Audio ready for '${track.title}': ${source.buffered} frames buffered after ${openedAt.elapsedNow().inWholeMilliseconds} ms" }
            try {
                mutex.withLock {
                    phase = PanelPhase.PLAYING
                    status = null
                    sourceLabel = sourceText(resolved)
                }
                currentSource = source
                panel.request()
                voice.setSource(guildId, source)
                monitor(source)
            } finally {
                voice.setSource(guildId, null)
                currentSource = null
                source.close()
            }
            return
        }
    }

    private fun describe(resolved: ResolvedAudio): String = when (resolved) {
        is ResolvedAudio.Local -> "local file ${resolved.path.fileName}"
        is ResolvedAudio.Stream -> "yt-dlp stream"
    }

    private suspend fun monitor(source: OpusFrameSource) {
        val startedAt = System.nanoTime()
        var lastPanelRefresh = startedAt
        var loggedFirstFrame = false
        while (!source.isFinished && !skipRequested) {
            val now = System.nanoTime()
            if (!loggedFirstFrame && source.framesDelivered > 0) {
                loggedFirstFrame = true
                log.info { "Discord started pulling audio ${(now - startedAt) / 1_000_000} ms after it was handed over" }
            }
            if (source.framesDelivered == 0L && now - startedAt > NO_AUDIO_TIMEOUT_NANOS) {
                error("audio never started flowing to the voice channel (check my Connect/Speak permissions)")
            }
            if (now - lastPanelRefresh > PANEL_REFRESH_NANOS) {
                lastPanelRefresh = now
                panel.request() // keeps the progress bar moving
            }
            delay(200)
        }
        if (source.isFinished) delay(400) // let the last frames drain
    }

    private fun open(resolved: ResolvedAudio, track: Track): OpusFrameSource = when (resolved) {
        is ResolvedAudio.Local -> audio.openFile(resolved.path)
        is ResolvedAudio.Stream -> audio.openStream(track)
    }

    private fun sourceText(resolved: ResolvedAudio): String = when (resolved) {
        is ResolvedAudio.Local ->
            if (resolved.fromLibrary) "📚 Local library" else "📥 Soulseek (downloaded just now)"
        is ResolvedAudio.Stream ->
            "🌐 YouTube" + (resolved.note?.let { "\nFallback: $it" } ?: "")
    }

    private suspend fun onQueueFinished() {
        val minutes = config.idleDisconnect.inWholeMinutes.coerceAtLeast(1)
        mutex.withLock {
            phase = PanelPhase.IDLE
            status = null
            sourceLabel = null
            note = "⏹️ The queue is finished — I'll leave the voice channel in $minutes min unless something is queued."
            addActivity("⏹️ Queue finished")
        }
        panel.request()

        idleJob?.cancel()
        idleJob = scope.launch {
            delay(config.idleDisconnect)
            mutex.withLock {
                if (!playing && queue.isEmpty()) {
                    voice.disconnect(guildId)
                    note = "👋 Left the voice channel after being idle. Use `/play` to start again."
                }
            }
            panel.request()
        }
    }

    // ---- panel state ---------------------------------------------------------------------------------

    private suspend fun panelState(): PanelState = mutex.withLock {
        val elapsedSeconds = if (phase == PanelPhase.PLAYING) currentSource?.let { it.framesDelivered * FRAME_MS / 1000 } else null
        PanelState(phase, current, sourceLabel, status, elapsedSeconds, queue.toList(), loop, activity.toList(), note)
    }

    private suspend fun setStatus(text: String) {
        mutex.withLock { status = text }
        panel.request()
    }

    private suspend fun logActivity(text: String) {
        mutex.withLock { addActivity(text) }
        panel.request()
    }

    /** Callers must hold [mutex]. Entries get a relative timestamp that Discord keeps current ("2 minutes ago"). */
    private fun addActivity(text: String) {
        activity.addLast("<t:${System.currentTimeMillis() / 1000}:R> $text")
        while (activity.size > MAX_ACTIVITY) activity.removeFirst()
    }

    private fun bold(track: Track) = "**${Format.safe(track.title.take(60))}**"

    private companion object {
        const val NO_AUDIO_TIMEOUT_NANOS = 20_000_000_000L
        const val PANEL_REFRESH_NANOS = 15_000_000_000L
        const val MAX_ACTIVITY = 4
        const val FRAME_MS = 20L
    }
}
