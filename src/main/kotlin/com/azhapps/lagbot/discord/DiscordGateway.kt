package com.azhapps.lagbot.discord

import com.azhapps.lagbot.audio.OpusFrameSource

/*
 * Everything the rest of the bot needs from "Discord". The JDA implementation lives in com.azhapps.lagbot.discord.jda;
 * swapping libraries means writing another implementation of these interfaces and changing Main.
 */

enum class OptionKind { STRING, BOOLEAN }

data class OptionSpec(
    val name: String,
    val description: String,
    val kind: OptionKind,
    val required: Boolean = false,
)

data class CommandSpec(
    val name: String,
    val description: String,
    val options: List<OptionSpec> = emptyList(),
)

/** One invocation of a slash command. */
interface CommandInvocation {
    val commandName: String
    val guildId: Long?
    val channelId: Long
    val userDisplayName: String

    /** The voice channel the invoking user is currently in, if any. */
    val userVoiceChannelId: Long?

    fun string(name: String): String?

    fun boolean(name: String): Boolean?

    /** Acknowledge the command ("thinking…") so slow work does not hit Discord's 3 second limit. */
    suspend fun defer()

    /** Reply to the command. The first call responds; later calls edit that same message. */
    suspend fun reply(text: String)
}

fun interface CommandHandler {
    suspend fun handle(invocation: CommandInvocation)
}

interface MessageSender {
    suspend fun send(channelId: Long, text: String)
}

interface VoiceConnector {
    fun connect(guildId: Long, channelId: Long)

    fun disconnect(guildId: Long)

    fun connectedChannelId(guildId: Long): Long?

    /** Sets (or clears, with null) the audio that is sent to the guild's voice connection. */
    fun setSource(guildId: Long, source: OpusFrameSource?)

    /** Called when the bot is no longer in a voice channel (kicked, channel deleted, or after [disconnect]). */
    fun onDisconnected(listener: (guildId: Long) -> Unit)
}

interface DiscordGateway : MessageSender, VoiceConnector {
    suspend fun start(commands: List<CommandSpec>, handler: CommandHandler)

    fun shutdown()
}
