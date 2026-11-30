package com.azhapps.lagbot

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import com.azhapps.lagbot.audio.FfmpegAudioPipeline
import com.azhapps.lagbot.commands.CommandRouter
import com.azhapps.lagbot.config.AppConfig
import com.azhapps.lagbot.config.ConfigException
import com.azhapps.lagbot.config.ImportMode
import com.azhapps.lagbot.discord.jda.JdaDiscordGateway
import com.azhapps.lagbot.http.KtorFileDownloader
import com.azhapps.lagbot.http.createJsonClient
import com.azhapps.lagbot.media.DirectoryLibrary
import com.azhapps.lagbot.media.ResolverSettings
import com.azhapps.lagbot.media.TrackResolver
import com.azhapps.lagbot.media.slskd.SlskdClient
import com.azhapps.lagbot.media.slskd.SoulseekTrackFetcher
import com.azhapps.lagbot.media.ytdlp.YtDlpClient
import com.azhapps.lagbot.media.ytdlp.YtDlpManager
import com.azhapps.lagbot.player.GuildPlayer
import com.azhapps.lagbot.player.PlayerManager
import com.azhapps.lagbot.util.ProcessRunner
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger {}

fun main() {
    val config = try {
        AppConfig.load()
    } catch (e: ConfigException) {
        System.err.println("Configuration error: ${e.message}")
        exitProcess(2)
    }
    runBlocking { runBot(config) }
}

/** Composition root: the only place that knows which concrete implementations are used. */
private suspend fun runBot(config: AppConfig) {
    log.info { "lagbot ${BuildInfo.version} starting" }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // yt-dlp: installed on first run and kept up to date in the background.
    val ytdlp = YtDlpManager(config.ytdlp, KtorFileDownloader())
    ytdlp.start(scope)
    val youtube = YtDlpClient(ytdlp, config.ytdlp)
    checkFfmpeg(config.ffmpeg.path)

    // Local library + optional Soulseek (slskd) fetching.
    val library = DirectoryLibrary(config.paths.musicDir, config.slskd?.importMode ?: ImportMode.MOVE)
    val fetcher = config.slskd?.let { slskd ->
        SoulseekTrackFetcher(SlskdClient(createJsonClient(slskd.url, slskd.apiKey), slskd.maxPeerQueue), library, slskd)
    }
    if (fetcher == null) log.info { "slskd is not configured; all tracks will stream from YouTube" }
    val resolver = TrackResolver(
        library = library,
        fetcher = fetcher,
        scope = scope,
        settings = ResolverSettings(
            playWait = config.slskd?.playWait ?: 0.seconds,
            backgroundTimeout = config.slskd?.backgroundTimeout ?: 0.seconds,
            failureCooldown = config.slskd?.failureCooldown ?: 0.seconds,
            maxConcurrentFetches = config.slskd?.maxConcurrentFetches ?: 1,
        ),
    )

    val audio = FfmpegAudioPipeline(config.ffmpeg, youtube::streamCommand)

    // Discord (JDA). Swap this line (and the gateway implementation) to change libraries.
    val discord = JdaDiscordGateway(config.discord.token, config.discord.devGuildId)
    val players = PlayerManager { guildId ->
        GuildPlayer(guildId, scope, discord, discord, resolver, audio, ytdlp, config.player)
    }
    discord.onDisconnected { guildId -> players.find(guildId)?.onVoiceLost() }

    Runtime.getRuntime().addShutdownHook(
        Thread {
            runBlocking { players.shutdown() }
            discord.shutdown()
        },
    )

    discord.start(CommandRouter.specs, CommandRouter(players, youtube, soulseekEnabled = fetcher != null))
    log.info { "Ready." }
    awaitCancellation()
}

private suspend fun checkFfmpeg(path: String) {
    try {
        val result = ProcessRunner.run(listOf(path, "-version"), 15.seconds)
        if (result.exitCode != 0) log.error { "ffmpeg at '$path' returned exit code ${result.exitCode}" }
        else log.info { result.stdout.lineSequence().first() }
    } catch (e: Exception) {
        log.error { "ffmpeg not usable at '$path' (${e.message}); playback will fail until it is installed" }
    }
}
