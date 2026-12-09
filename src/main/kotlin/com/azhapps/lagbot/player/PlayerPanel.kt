package com.azhapps.lagbot.player

import com.azhapps.lagbot.discord.EmbedField
import com.azhapps.lagbot.discord.EmbedSpec
import com.azhapps.lagbot.discord.MessageSender
import com.azhapps.lagbot.model.Track
import com.azhapps.lagbot.util.Format
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val log = KotlinLogging.logger {}

enum class PanelPhase { IDLE, PREPARING, PLAYING }

/** Everything the player panel shows. Built from the player's state, rendered by [PanelRenderer]. */
data class PanelState(
    val phase: PanelPhase,
    val current: Track?,
    /** Where the audio comes from, shown while playing. */
    val source: String?,
    /** What is happening right now, shown while preparing ("Downloading … 45%"). */
    val status: String?,
    val elapsedSeconds: Long?,
    val upcoming: List<Track>,
    val loop: Boolean,
    /** Most recent events, oldest first. */
    val activity: List<String>,
    /** A line of explanation for the idle state ("Stopped — /start resumes the queue"). */
    val note: String? = null,
)

/** Turns a [PanelState] into an embed. Pure, so it is easy to test. */
object PanelRenderer {
    const val UP_NEXT_SHOWN = 5

    private const val BAR_WIDTH = 14
    private const val FIELD_LIMIT = 1024
    private const val DESCRIPTION_LIMIT = 4000

    private const val GREEN = 0x57F287
    private const val BLURPLE = 0x5865F2
    private const val GREY = 0x99AAB5

    fun render(state: PanelState): EmbedSpec {
        val current = state.current

        val lines = mutableListOf<String>()
        if (current != null) {
            lines += "**${link(current)}**"
            lines += byline(current)
            if (state.phase == PanelPhase.PLAYING && state.elapsedSeconds != null) {
                lines += progressLine(state.elapsedSeconds, current.durationSeconds)
            }
        } else {
            lines += "Use `/play <link or words>` to queue something."
        }
        state.note?.let { lines += it }

        val fields = mutableListOf<EmbedField>()
        if (state.phase == PanelPhase.PREPARING && state.status != null) fields += field("Status", state.status)
        if (state.phase == PanelPhase.PLAYING && state.source != null) fields += field("Source", state.source)
        if (state.upcoming.isNotEmpty()) fields += field("Up next (${state.upcoming.size})", upNext(state.upcoming))
        if (state.activity.isNotEmpty()) fields += field("Activity", state.activity.joinToString("\n"))

        return EmbedSpec(
            title = when (state.phase) {
                PanelPhase.PLAYING -> "🎶 Now playing"
                PanelPhase.PREPARING -> "⏳ Getting ready"
                PanelPhase.IDLE -> "💤 Nothing playing"
            },
            description = Format.truncate(lines.joinToString("\n"), DESCRIPTION_LIMIT),
            color = when (state.phase) {
                PanelPhase.PLAYING -> GREEN
                PanelPhase.PREPARING -> BLURPLE
                PanelPhase.IDLE -> GREY
            },
            fields = fields,
            thumbnailUrl = current?.thumbnailUrl,
            footer = footer(state),
        )
    }

    private fun field(name: String, value: String) = EmbedField(name, Format.truncate(value, FIELD_LIMIT))

    /** The title as a link to the source when it has a usable URL. Parentheses would end the markdown link early. */
    private fun link(track: Track): String {
        val title = Format.safe(track.title.take(200))
        val url = track.url.takeIf { it.startsWith("http") }?.replace("(", "%28")?.replace(")", "%29")
        return if (url != null) "[$title]($url)" else title
    }

    private fun byline(track: Track): String {
        val parts = mutableListOf<String>()
        (track.artist ?: track.uploader)?.let { parts += "by ${Format.safe(it)}" }
        track.durationSeconds?.let { parts += Format.duration(it) }
        parts += "requested by ${Format.safe(track.requestedBy)}"
        return parts.joinToString(" · ")
    }

    private fun progressLine(elapsed: Long, total: Long?): String {
        if (total == null || total <= 0) return "▶️ ${Format.duration(elapsed)}"
        val shown = elapsed.coerceIn(0, total)
        val filled = ((shown.toDouble() / total) * BAR_WIDTH).toInt().coerceIn(0, BAR_WIDTH)
        return "${"▰".repeat(filled)}${"▱".repeat(BAR_WIDTH - filled)}  ${Format.duration(shown)} / ${Format.duration(total)}"
    }

    private fun upNext(upcoming: List<Track>): String {
        val lines = upcoming.take(UP_NEXT_SHOWN).mapIndexed { index, track ->
            val duration = track.durationSeconds?.let { " (${Format.duration(it)})" }.orEmpty()
            "${index + 1}. ${Format.safe(track.title.take(60))}$duration — ${Format.safe(track.requestedBy)}"
        }
        val more = upcoming.size - UP_NEXT_SHOWN
        return (if (more > 0) lines + "…and $more more" else lines).joinToString("\n")
    }

    private fun footer(state: PanelState): String {
        val parts = mutableListOf("Loop: ${if (state.loop) "on" else "off"}")
        if (state.upcoming.isNotEmpty()) {
            parts += "${state.upcoming.size} queued"
            val durations = state.upcoming.map { it.durationSeconds }
            if (durations.all { it != null }) parts += "${Format.duration(durations.sumOf { it ?: 0L })} of music"
        }
        return parts.joinToString(" · ")
    }
}

/** When and how to repost a panel that chat has pushed out of view. */
data class BumpPolicy(
    /** Repost once at least this many messages have been posted after the panel. 0 disables bumping. */
    val afterMessages: Int,
    /** Never repost more often than this. */
    val minInterval: Duration,
    /** How often to check whether the panel is buried. Checks are skipped (no network) while the bot is idle. */
    val checkInterval: Duration = 60.seconds,
) {
    val enabled: Boolean get() = afterMessages > 0

    companion object {
        val DISABLED = BumpPolicy(afterMessages = 0, minInterval = Duration.ZERO)
    }
}

/**
 * Keeps one embed message per server up to date. Requests are coalesced: any number of [request] calls while an
 * update is in flight (or waiting out [editInterval]) result in a single edit that shows the latest state, so
 * rapid changes such as download progress never flood Discord with edits.
 *
 * If the channel changes the old panel is deleted and a new one is posted; if the message was deleted by a user
 * it is posted again.
 *
 * With a [BumpPolicy], and only while the bot is active, the panel is also deleted and reposted when enough chat
 * has accumulated below it that it has probably scrolled out of view. Whether it is buried is decided by counting
 * the messages posted after it; their content is never read.
 */
class PanelPublisher(
    scope: CoroutineScope,
    private val messages: MessageSender,
    private val channelId: () -> Long?,
    private val state: suspend () -> PanelState,
    private val bump: BumpPolicy = BumpPolicy.DISABLED,
    private val editInterval: Duration = 1500.milliseconds,
) {
    private val requests = Channel<Unit>(Channel.CONFLATED)

    /** Serialises every change to the posted message (edits, reposts and bumps). */
    private val lock = Mutex()

    // Guarded by [lock].
    private var messageId: Long? = null
    private var messageChannelId: Long? = null
    private var postedAt: TimeMark = TimeSource.Monotonic.markNow()
    private var warnedAboutHistory = false

    private val worker: Job = scope.launch {
        for (request in requests) {
            try {
                lock.withLock { publish() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn(e) { "Could not update the player panel" }
            }
            delay(editInterval)
        }
    }

    private val bumper: Job? = if (bump.enabled) {
        scope.launch {
            while (true) {
                delay(bump.checkInterval)
                try {
                    lock.withLock { bumpIfBuried() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(e) { "Could not check whether the player panel is buried" }
                }
            }
        }
    } else {
        null
    }

    /** Asks for the panel to be refreshed. Never blocks. */
    fun request() {
        requests.trySend(Unit)
    }

    fun close() {
        requests.close()
        worker.cancel()
        bumper?.cancel()
    }

    private suspend fun publish() {
        val channel = channelId() ?: return
        val embed = PanelRenderer.render(state())

        val existingId = messageId
        if (existingId != null && messageChannelId == channel && messages.editEmbed(channel, existingId, embed)) return
        repost(channel, embed)
    }

    /** Deletes the current panel message, if any, and posts [embed] as a new one. Callers hold [lock]. */
    private suspend fun repost(channel: Long, embed: EmbedSpec) {
        val oldId = messageId
        val oldChannel = messageChannelId
        if (oldId != null && oldChannel != null) messages.deleteMessage(oldChannel, oldId)

        messageId = messages.sendEmbed(channel, embed)
        messageChannelId = if (messageId != null) channel else null
        postedAt = TimeSource.Monotonic.markNow()
    }

    /** Callers hold [lock]. */
    private suspend fun bumpIfBuried() {
        val channel = messageChannelId ?: return
        val id = messageId ?: return
        if (postedAt.elapsedNow() < bump.minInterval) return

        val current = state()
        if (current.phase == PanelPhase.IDLE) return // only bump while the bot is actually in use

        val newer = messages.countMessagesAfter(channel, id, bump.afterMessages)
        if (newer == null) {
            if (!warnedAboutHistory) {
                warnedAboutHistory = true
                log.warn { "Can't check whether the panel in channel $channel is buried: the bot needs Read Message History there" }
            }
            return
        }
        if (newer >= bump.afterMessages) {
            log.info { "Player panel in channel $channel is buried under $newer+ messages; reposting it" }
            repost(channel, PanelRenderer.render(current))
        }
    }
}
