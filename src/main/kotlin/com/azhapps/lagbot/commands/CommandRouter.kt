package com.azhapps.lagbot.commands

import com.azhapps.lagbot.discord.CommandHandler
import com.azhapps.lagbot.discord.CommandInvocation
import com.azhapps.lagbot.discord.CommandSpec
import com.azhapps.lagbot.discord.OptionKind
import com.azhapps.lagbot.discord.OptionSpec
import com.azhapps.lagbot.media.LookupException
import com.azhapps.lagbot.media.SpotifyClient
import com.azhapps.lagbot.media.YoutubeClient
import com.azhapps.lagbot.player.PlayPosition
import com.azhapps.lagbot.player.PlayerManager
import com.azhapps.lagbot.player.StartResult
import com.azhapps.lagbot.util.Format
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import kotlin.math.min

/** Maps slash commands onto the player. Contains no Discord-library types. */
class CommandRouter(
    private val players: PlayerManager,
    private val youtube: YoutubeClient,
    private val spotify: SpotifyClient?,
    private val soulseekEnabled: Boolean,
) : CommandHandler {

    companion object {
        val specs: List<CommandSpec> = listOf(
            CommandSpec(
                "play", "Queue a YouTube link or search words (starts playing if idle)",
                listOf(
                    OptionSpec("query", "YouTube link, or words to search for", OptionKind.STRING, required = true),
                    OptionSpec(
                        "position",
                        "When to play the song in the queue (Next or Last)",
                        OptionKind.STRING,
                        required = false
                    )
                ),
            ),
            CommandSpec("start", "Start or resume playing the queue in your voice channel"),
            CommandSpec("stop", "Stop playback and leave the voice channel (the queue is kept)"),
            CommandSpec("skip", "Skip the current track"),
            CommandSpec("queue", "Show the current track and what's coming up"),
            CommandSpec("clear", "Remove all upcoming tracks from the queue"),
            CommandSpec(
                "loop", "Repeat the whole queue",
                listOf(OptionSpec("enabled", "Turn looping on or off (omit to toggle)", OptionKind.BOOLEAN)),
            ),
            CommandSpec("help", "How to use this bot"),
        )
    }

    override suspend fun handle(invocation: CommandInvocation) {
        when (invocation.commandName) {
            "play" -> play(invocation)
            "start" -> start(invocation)
            "stop" -> stop(invocation)
            "skip" -> skip(invocation)
            "queue" -> showQueue(invocation)
            "clear" -> clear(invocation)
            "loop" -> loop(invocation)
            "help" -> invocation.reply(helpText())
            else -> invocation.reply("I don't know that command.")
        }
    }

    private suspend fun play(inv: CommandInvocation) {
        val guildId = inv.guildId ?: return inv.reply("This only works in a server.")
        val voiceChannel = inv.userVoiceChannelId
            ?: return inv.reply("🔊 Join a voice channel first, then use `/play` again.")
        val query = inv.string("query")?.trim().orEmpty()
        if (query.isEmpty()) return inv.reply("Give me a link or some search words.")
        val playPosition = inv.string("position")?.let {
            try {
                PlayPosition.parse(it)
            } catch (_: Throwable) {
                inv.reply("Invalid queue position - defaulting to last")
                null
            }
        } ?: PlayPosition.LAST

        inv.defer()
        inv.reply("🔎 Looking up **${Format.safe(query.take(100))}**…")


        if (spotify != null && query.contains("open.spotify.com")) {
            spotify.parseSpotifyLink(query).run {
                subList(0, min(lastIndex, 20)).forEach {
                    playTrack(inv, it, playPosition, guildId, voiceChannel)
                }
            }
        } else {
            playTrack(inv, query, playPosition, guildId, voiceChannel)
        }
    }

    private suspend fun playTrack(
        inv: CommandInvocation,
        query: String,
        playPosition: PlayPosition,
        guildId: Long,
        voiceChannel: Long
    ) {
        val track = try {
            youtube.lookup(query, inv.userDisplayName)
        } catch (e: LookupException) {
            return inv.reply("❌ I couldn't use that: ${e.message}.")
        }

        val player = players.get(guildId)
        player.announceChannelId = inv.channelId
        val ahead = player.enqueue(track, playPosition) ?: return inv.reply("❌ The queue is full.")

        when (val result = player.start(voiceChannel)) {
            StartResult.Started ->
                inv.reply("✅ Queued ${Format.track(track)} — joining your voice channel and starting playback.")

            StartResult.AlreadyPlaying ->
                inv.reply("➕ Queued ${Format.track(track)} — ${positionText(ahead)}.")

            StartResult.QueueEmpty ->
                inv.reply("✅ Queued ${Format.track(track)}.")

            is StartResult.BusyElsewhere ->
                inv.reply("➕ Queued ${Format.track(track)}, but I'm already playing in another voice channel (<#${result.channelId}>). Join it to listen.")
        }
    }

    private suspend fun start(inv: CommandInvocation) {
        val guildId = inv.guildId ?: return inv.reply("This only works in a server.")
        val voiceChannel = inv.userVoiceChannelId ?: return inv.reply("🔊 Join a voice channel first.")
        val player = players.get(guildId)
        player.announceChannelId = inv.channelId
        when (val result = player.start(voiceChannel)) {
            StartResult.Started -> inv.reply("▶️ Starting the queue in your voice channel.")
            StartResult.AlreadyPlaying -> inv.reply("I'm already playing.")
            StartResult.QueueEmpty -> inv.reply("The queue is empty — add something with `/play`.")
            is StartResult.BusyElsewhere ->
                inv.reply("I'm already playing in another voice channel (<#${result.channelId}>).")
        }
    }

    private suspend fun stop(inv: CommandInvocation) {
        val guildId = inv.guildId ?: return inv.reply("This only works in a server.")
        inv.defer()
        val player = players.get(guildId)
        player.announceChannelId = inv.channelId
        val wasPlaying = player.stop()
        val remaining = player.snapshot().upcoming.size
        inv.reply(
            if (wasPlaying) "⏹️ Stopped and left the voice channel. $remaining track(s) are still queued — `/start` resumes."
            else "Nothing was playing; I've left the voice channel.",
        )
    }

    private suspend fun skip(inv: CommandInvocation) {
        val guildId = inv.guildId ?: return inv.reply("This only works in a server.")
        val player = players.get(guildId)
        player.announceChannelId = inv.channelId
        val skipped = player.skip()
        inv.reply(if (skipped != null) "⏭️ Skipping ${Format.track(skipped)}." else "Nothing is playing.")
    }

    private suspend fun showQueue(inv: CommandInvocation) {
        val guildId = inv.guildId ?: return inv.reply("This only works in a server.")
        val snapshot = players.get(guildId).snapshot()
        if (snapshot.current == null && snapshot.upcoming.isEmpty()) {
            return inv.reply("The queue is empty. Add something with `/play`.")
        }
        val text = buildString {
            snapshot.current?.let { appendLine("🎶 **Now playing:** ${Format.track(it)}") }
            if (snapshot.upcoming.isNotEmpty()) {
                appendLine("📜 **Up next** (${snapshot.upcoming.size}):")
                snapshot.upcoming.take(15).forEachIndexed { i, t -> appendLine("${i + 1}. ${Format.track(t)}") }
                if (snapshot.upcoming.size > 15) appendLine("…and ${snapshot.upcoming.size - 15} more")
            }
            if (!snapshot.playing) appendLine("⏸️ Not playing right now — use `/start`.")
            append("🔁 Loop: ${if (snapshot.loop) "on" else "off"}")
        }
        inv.reply(Format.truncate(text))
    }

    private suspend fun clear(inv: CommandInvocation) {
        val guildId = inv.guildId ?: return inv.reply("This only works in a server.")
        val removed = players.get(guildId).clear()
        inv.reply("🧹 Cleared $removed upcoming track(s). The current track will finish.")
    }

    private suspend fun loop(inv: CommandInvocation) {
        val guildId = inv.guildId ?: return inv.reply("This only works in a server.")
        val enabled = players.get(guildId).setLoop(inv.boolean("enabled"))
        inv.reply(if (enabled) "🔁 Loop is **on** — the queue will repeat." else "➡️ Loop is **off**.")
    }

    private fun positionText(ahead: Int): String = when (ahead) {
        0 -> "it's next"
        1 -> "1 track ahead of it"
        else -> "$ahead tracks ahead of it"
    }

    private fun helpText(): String = buildString {
        appendLine("**🎵 Music bot help**")
        appendLine("I only respond to slash commands — I never read chat messages.")
        appendLine()
        appendLine("`/play <link or words>` — add a YouTube link or search to the queue (starts playing if idle). Join a voice channel first.")
        appendLine("`/start` — start or resume the queue in your voice channel")
        appendLine("`/stop` — stop and leave the voice channel (the queue is kept)")
        appendLine("`/skip` — skip the current track")
        appendLine("`/queue` — show what's playing and what's next")
        appendLine("`/clear` — remove all upcoming tracks")
        appendLine("`/loop [enabled]` — repeat the whole queue (toggles if you don't choose)")
        appendLine()
        append("**Where audio comes from:** my local library")
        if (soulseekEnabled) append(", then Soulseek (via slskd)")
        append(", and YouTube as a fallback. I post short status updates in the channel where you last used a command.")
    }
}
