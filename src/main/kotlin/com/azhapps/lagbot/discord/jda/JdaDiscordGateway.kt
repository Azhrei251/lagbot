package com.azhapps.lagbot.discord.jda

import club.minnced.discord.jdave.interop.JDaveSessionFactory
import dev.minn.jda.ktx.coroutines.await
import dev.minn.jda.ktx.events.listener
import dev.minn.jda.ktx.jdabuilder.light
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.azhapps.lagbot.audio.OpusFrameSource
import com.azhapps.lagbot.discord.CommandHandler
import com.azhapps.lagbot.discord.CommandInvocation
import com.azhapps.lagbot.discord.CommandSpec
import com.azhapps.lagbot.discord.DiscordGateway
import com.azhapps.lagbot.discord.EmbedSpec
import com.azhapps.lagbot.discord.OptionKind
import net.dv8tion.jda.api.EmbedBuilder
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.audio.AudioModuleConfig
import net.dv8tion.jda.api.audio.AudioSendHandler
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.exceptions.ErrorResponseException
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.Commands
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.MemberCachePolicy
import net.dv8tion.jda.api.utils.cache.CacheFlag
import java.nio.ByteBuffer
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

private val log = KotlinLogging.logger {}

/** Discord error codes for an interaction that expired (3 s to acknowledge) or was already acknowledged. */
private const val ERROR_UNKNOWN_INTERACTION = 10062
private const val ERROR_INTERACTION_ALREADY_ACKNOWLEDGED = 40060

/** An event older than this on arrival leaves little of Discord's 3 second acknowledgement window. */
private const val SLOW_DELIVERY_MS = 1_500L

/** Acknowledging a command should take a fraction of a second; warn when it doesn't. */
private const val SLOW_ACK_MS = 1_000L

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
        val restPing = runCatching { jda.restPing.await() }.getOrNull()
        log.info {
            "Connected to Discord as ${jda.selfUser.name} (gateway ping ${jda.gatewayPing} ms, REST ping ${restPing ?: "?"} ms)"
        }

        registerCommands(commands)

        jda.listener<SlashCommandInteractionEvent> { event ->
            // How long Discord's 3 second acknowledgement window had already been running when we got the event.
            val ageMs = event.timeCreated.until(OffsetDateTime.now(), ChronoUnit.MILLIS)
            if (ageMs > SLOW_DELIVERY_MS) {
                log.warn { "/${event.name} reached the bot $ageMs ms after Discord created it (gateway ping ${jda.gatewayPing} ms)" }
            } else {
                log.debug { "/${event.name} reached the bot $ageMs ms after Discord created it" }
            }

            val invocation = JdaInvocation(event)
            try {
                handler.handle(invocation)
            } catch (e: ErrorResponseException) {
                if (e.errorCode == ERROR_UNKNOWN_INTERACTION || e.errorCode == ERROR_INTERACTION_ALREADY_ACKNOWLEDGED) {
                    // Nothing can be sent for this interaction any more, so don't try to reply.
                    log.warn {
                        "/${event.name} was not acknowledged in time (Discord error ${e.errorCode}). It reached the bot $ageMs ms " +
                            "after Discord created it. If that is small, another process using the same bot token probably " +
                            "answered first; if it is close to 3000, this bot is receiving events too slowly."
                    }
                } else {
                    log.error(e) { "Command /${event.name} failed" }
                    runCatching { invocation.reply("❌ Something went wrong: ${e.message ?: e.javaClass.simpleName}") }
                }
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

    override suspend fun sendEmbed(channelId: Long, embed: EmbedSpec): Long? {
        val channel = jda.getChannelById(MessageChannel::class.java, channelId)
        if (channel == null) {
            log.warn { "Cannot send embed: channel $channelId not found" }
            return null
        }
        return try {
            channel.sendMessageEmbeds(embed.toJda()).await().idLong
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Most often a missing Send Messages / Embed Links permission.
            log.warn { "Could not send embed to channel $channelId: ${e.message}" }
            null
        }
    }

    override suspend fun editEmbed(channelId: Long, messageId: Long, embed: EmbedSpec): Boolean {
        val channel = jda.getChannelById(MessageChannel::class.java, channelId) ?: return false
        return try {
            channel.editMessageEmbedsById(messageId, embed.toJda()).await()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.debug { "Could not edit message $messageId in channel $channelId: ${e.message}" }
            false
        }
    }

    override suspend fun deleteMessage(channelId: Long, messageId: Long) {
        val channel = jda.getChannelById(MessageChannel::class.java, channelId) ?: return
        try {
            channel.deleteMessageById(messageId).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.debug { "Could not delete message $messageId in channel $channelId: ${e.message}" }
        }
    }

    override suspend fun countMessagesAfter(channelId: Long, messageId: Long, limit: Int): Int? {
        val channel = jda.getChannelById(MessageChannel::class.java, channelId) ?: return null
        return try {
            channel.getHistoryAfter(messageId, limit.coerceIn(1, 100)).await().size()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Typically InsufficientPermissionException: the bot lacks Read Message History here.
            log.debug { "Could not read history of channel $channelId: ${e.message}" }
            null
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

private fun EmbedSpec.toJda(): MessageEmbed = EmbedBuilder().apply {
    setTitle(title)
    setDescription(description)
    color?.let { setColor(it) }
    fields.forEach { addField(it.name ?: "", it.value ?: "", it.isInline) }
    thumbnailUrl?.let { setThumbnail(it) }
    footer?.let { setFooter(it) }
}.build()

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
        val started = TimeSource.Monotonic.markNow()
        event.deferReply(true).await() // ephemeral: shared state lives in the player panel, not in channel replies
        warnIfSlow(started)
    }

    private fun warnIfSlow(started: kotlin.time.TimeMark) {
        val tookMs = started.elapsedNow().inWholeMilliseconds
        if (tookMs > SLOW_ACK_MS) log.warn { "Acknowledging /${event.name} took $tookMs ms" }
    }

    override suspend fun reply(text: String) {
        if (!acknowledged) {
            acknowledged = true
            val started = TimeSource.Monotonic.markNow()
            event.reply(text).setEphemeral(true).await()
            warnIfSlow(started)
        } else {
            event.hook.editOriginal(text).await()
        }
    }
}
