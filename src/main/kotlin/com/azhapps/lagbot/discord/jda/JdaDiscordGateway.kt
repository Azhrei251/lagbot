package com.azhapps.lagbot.discord.jda

import club.minnced.discord.jdave.interop.JDaveSessionFactory
import dev.minn.jda.ktx.coroutines.await
import dev.minn.jda.ktx.events.listener
import dev.minn.jda.ktx.jdabuilder.light
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.azhapps.lagbot.audio.OpusFrameSource
import com.azhapps.lagbot.discord.CommandHandler
import com.azhapps.lagbot.discord.CommandInvocation
import com.azhapps.lagbot.discord.CommandSpec
import com.azhapps.lagbot.discord.DiscordGateway
import com.azhapps.lagbot.discord.OptionKind
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.audio.AudioModuleConfig
import net.dv8tion.jda.api.audio.AudioSendHandler
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.Commands
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.MemberCachePolicy
import net.dv8tion.jda.api.utils.cache.CacheFlag
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

private val log = KotlinLogging.logger {}

/** JDA + jda-ktx implementation of the bot's Discord abstractions (gateway, slash commands, voice). */
class JdaDiscordGateway(
    private val token: String,
    private val devGuildId: Long?,
) : DiscordGateway {

    private lateinit var jda: JDA
    private val sendHandlers = ConcurrentHashMap<Long, OpusSendHandler>()

    @Volatile
    private var disconnectListener: (Long) -> Unit = {}

    override suspend fun start(commands: List<CommandSpec>, handler: CommandHandler) {
        jda = light(token, enableCoroutines = true) {
            enableIntents(GatewayIntent.GUILD_VOICE_STATES)
            enableCache(CacheFlag.VOICE_STATE)
            setMemberCachePolicy(MemberCachePolicy.VOICE)
            // Discord requires DAVE (end-to-end encryption) for voice since March 2026.
            setAudioModuleConfig(AudioModuleConfig().withDaveSessionFactory(JDaveSessionFactory()))
        }
        withContext(Dispatchers.IO) { jda.awaitReady() }
        log.info { "Connected to Discord as ${jda.selfUser.name}" }

        registerCommands(commands)

        jda.listener<SlashCommandInteractionEvent> { event ->
            val invocation = JdaInvocation(event)
            try {
                handler.handle(invocation)
            } catch (e: Exception) {
                log.error(e) { "Command /${event.name} failed" }
                runCatching { invocation.reply("❌ Something went wrong: ${e.message ?: e.javaClass.simpleName}") }
            }
        }

        jda.listener<GuildVoiceUpdateEvent> { event ->
            if (event.member.idLong == jda.selfUser.idLong && event.channelJoined == null) {
                sendHandlers[event.guild.idLong]?.source = null
                disconnectListener(event.guild.idLong)
            }
        }
    }

    private suspend fun registerCommands(specs: List<CommandSpec>) {
        val data = specs.map { spec ->
            Commands.slash(spec.name, spec.description).also { cmd ->
                spec.options.forEach { opt ->
                    val type = when (opt.kind) {
                        OptionKind.STRING -> OptionType.STRING
                        OptionKind.BOOLEAN -> OptionType.BOOLEAN
                    }
                    cmd.addOption(type, opt.name, opt.description, opt.required)
                }
            }
        }
        val guild = devGuildId?.let { jda.getGuildById(it) }
        if (devGuildId != null && guild == null) {
            log.warn { "DISCORD_GUILD_ID $devGuildId is not a guild the bot is in; registering commands globally" }
        }
        val action = guild?.updateCommands() ?: jda.updateCommands()
        action.addCommands(data).await()
        log.info { "Registered ${data.size} slash commands ${if (guild != null) "in guild ${guild.name}" else "globally"}" }
    }

    override suspend fun send(channelId: Long, text: String) {
        val channel = jda.getChannelById(MessageChannel::class.java, channelId)
        if (channel == null) {
            log.warn { "Cannot send message: channel $channelId not found" }
            return
        }
        try {
            channel.sendMessage(text).await()
        } catch (e: Exception) {
            log.warn { "Could not send message to channel $channelId: ${e.message}" }
        }
    }

    override fun connect(guildId: Long, channelId: Long) {
        val guild = jda.getGuildById(guildId) ?: error("Guild $guildId not found")
        val channel = guild.getChannelById(AudioChannel::class.java, channelId)
            ?: error("Voice channel $channelId not found")
        val manager = guild.audioManager
        manager.sendingHandler = sendHandlers.getOrPut(guildId) { OpusSendHandler() }
        manager.openAudioConnection(channel)
    }

    override fun disconnect(guildId: Long) {
        sendHandlers[guildId]?.source = null
        jda.getGuildById(guildId)?.audioManager?.closeAudioConnection()
    }

    override fun connectedChannelId(guildId: Long): Long? {
        val manager = jda.getGuildById(guildId)?.audioManager ?: return null
        return if (manager.isConnected) manager.connectedChannel?.idLong else null
    }

    override fun setSource(guildId: Long, source: OpusFrameSource?) {
        sendHandlers.getOrPut(guildId) { OpusSendHandler() }.source = source
    }

    override fun onDisconnected(listener: (guildId: Long) -> Unit) {
        disconnectListener = listener
    }

    override fun shutdown() {
        if (this::jda.isInitialized) jda.shutdown()
    }
}

/** Feeds pre-encoded Opus frames to JDA. JDA calls these methods from its audio thread. */
private class OpusSendHandler : AudioSendHandler {
    @Volatile
    var source: OpusFrameSource? = null

    private var frame: ByteArray? = null

    override fun canProvide(): Boolean {
        frame = source?.poll()
        return frame != null
    }

    override fun provide20MsAudio(): ByteBuffer? {
        val current = frame ?: return null
        frame = null
        return ByteBuffer.wrap(current)
    }

    override fun isOpus(): Boolean = true
}

private class JdaInvocation(private val event: SlashCommandInteractionEvent) : CommandInvocation {
    private var acknowledged = false

    override val commandName: String get() = event.name
    override val guildId: Long? get() = event.guild?.idLong
    override val channelId: Long get() = event.channel.idLong
    override val userDisplayName: String get() = event.member?.effectiveName ?: event.user.effectiveName
    override val userVoiceChannelId: Long? get() = event.member?.voiceState?.channel?.idLong

    override fun string(name: String): String? = event.getOption(name)?.asString

    override fun boolean(name: String): Boolean? = event.getOption(name)?.asBoolean

    override suspend fun defer() {
        if (acknowledged) return
        acknowledged = true
        event.deferReply().await()
    }

    override suspend fun reply(text: String) {
        if (!acknowledged) {
            acknowledged = true
            event.reply(text).await()
        } else {
            event.hook.editOriginal(text).await()
        }
    }
}
