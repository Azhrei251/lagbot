package com.azhapps.lagbot

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import com.azhapps.lagbot.audio.FfmpegAudioPipeline
import com.azhapps.lagbot.audio.FfmpegManager
import com.azhapps.lagbot.audio.FfmpegUnavailableException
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
import com.azhapps.lagbot.media.spotify.SPOTIFY_API_BASE_URL
import com.azhapps.lagbot.media.spotify.SPOTIFY_AUTH_BASE_URL
import com.azhapps.lagbot.media.spotify.SpotifyApiClient
import com.azhapps.lagbot.media.ytdlp.YtDlpClient
import com.azhapps.lagbot.media.ytdlp.YtDlpManager
import com.azhapps.lagbot.player.GuildPlayer
import com.azhapps.lagbot.player.PlayerManager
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

    val downloader = KtorFileDownloader()

    // ffmpeg: from FFMPEG_PATH, the PATH, or downloaded into the data directory on first run.
    val ffmpeg = FfmpegManager(config.ffmpeg, config.paths.dataDir.resolve("bin"), downloader)
    try {
        ffmpeg.ensureAvailable()
    } catch (e: FfmpegUnavailableException) {
        log.error { e.message }
        exitProcess(1)
    }

    // yt-dlp: installed on first run and kept up to date in the background.
    val ytdlp = YtDlpManager(config.ytdlp, downloader)
    ytdlp.start(scope)
    ytdlp.checkJavaScriptRuntime()
    val youtube = YtDlpClient(ytdlp, config.ytdlp)

    // Local library + optional Soulseek (slskd) fetching.
    val library = DirectoryLibrary(config.paths.musicDir, config.slskd?.importMode ?: ImportMode.MOVE)
    val fetcher = config.slskd?.let { slskd ->
        SoulseekTrackFetcher(SlskdClient(createJsonClient(slskd.url, slskd.apiKey)), library, slskd)
    }
    if (fetcher == null) log.info { "slskd is not configured; all tracks will stream from YouTube" }
    val resolver = TrackResolver(
        library = library,
        fetcher = fetcher,
        scope = scope,
        settings = ResolverSettings(
            playWait = config.slskd?.playWait ?: 0.seconds,
            transferGrace = config.slskd?.attemptTimeout ?: 0.seconds,
            backgroundTimeout = config.slskd?.backgroundTimeout ?: 0.seconds,
            failureCooldown = config.slskd?.failureCooldown ?: 0.seconds,
            maxConcurrentFetches = config.slskd?.maxConcurrentFetches ?: 1,
        ),
    )

    val audio = FfmpegAudioPipeline(config.ffmpeg.bitrateKbps, ffmpeg::path, youtube::streamCommand)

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

    val spotify = if (config.spotify.isValid) {
        SpotifyApiClient(
            http = createJsonClient(SPOTIFY_API_BASE_URL),
            authHttp = createJsonClient(SPOTIFY_AUTH_BASE_URL),
            spotifyConfig = config.spotify,
        )
    } else {
        log.info { "spotify is not configured, spotify lookup will not work" }
        null
    }

    discord.start(CommandRouter.specs, CommandRouter(players, youtube, spotify, soulseekEnabled = fetcher != null))
    log.info { "Ready." }
    awaitCancellation()
}

