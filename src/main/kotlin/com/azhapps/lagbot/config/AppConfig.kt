package com.azhapps.lagbot.config

import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

enum class ImportMode { MOVE, COPY }

data class DiscordConfig(
    val token: String,
    /** When set, slash commands are registered to this guild only (instant updates; handy while developing). */
    val devGuildId: Long?,
)

data class PathsConfig(
    val dataDir: Path,
    /** The local library. Downloaded tracks are imported here; share this folder in slskd to give back. */
    val musicDir: Path,
)

data class YtDlpConfig(
    val path: Path,
    val downloadUrl: String?,
    val autoUpdate: Boolean,
    val updateInterval: Duration,
    val updateChannel: String,
    /** Minimum gap between failure-triggered updates, so a broken video cannot cause an update loop. */
    val minUpdateGap: Duration,
    val cookiesFile: Path?,
    val extraArgs: List<String>,
)

data class FfmpegConfig(
    /** Explicit executable. When null, ffmpeg is taken from the PATH or downloaded into the data directory. */
    val path: String?,
    val autoDownload: Boolean,
    val downloadUrl: String?,
    val bitrateKbps: Int,
)

data class SlskdConfig(
    val url: String,
    val apiKey: String?,
    /** Where slskd's completed downloads appear, as seen by this process. */
    val downloadsDir: Path,
    val importMode: ImportMode,
    val searchTimeout: Duration,
    /**
     * How long playback waits for Soulseek before falling back to YouTube. A download that is already
     * transferring is waited for beyond this, up to [attemptTimeout].
     */
    val playWait: Duration,
    /** How long a background fetch may keep running in total. */
    val backgroundTimeout: Duration,
    val attemptTimeout: Duration,
    val maxAttempts: Int,
    val maxConcurrentFetches: Int,
    val failureCooldown: Duration,
    val minBitrate: Int,
    val allowedExtensions: List<String>,
    val durationTolerance: Duration,
    val maxPeerQueue: Int,
    val minMatchScore: Double,
)

data class PlayerConfig(
    val idleDisconnect: Duration,
    val maxQueueSize: Int,
    val prefetchDepth: Int,
    val prebufferTimeout: Duration,
    /** Repost the player panel once this many messages sit below it while the bot is active. 0 disables. */
    val panelBumpAfterMessages: Int = 10,
    /** Never repost the panel more often than this. */
    val panelBumpInterval: Duration = 10.minutes,
)

data class SpotifyConfig(
    val clientId: String?,
    val clientSecret: String?,
) {
    val isValid = clientId != null || clientSecret != null
}

data class AppConfig(
    val discord: DiscordConfig,
    val paths: PathsConfig,
    val ytdlp: YtDlpConfig,
    val ffmpeg: FfmpegConfig,
    /** Null when slskd is not configured; the bot then plays everything from YouTube. */
    val slskd: SlskdConfig?,
    val player: PlayerConfig,
    val spotify: SpotifyConfig,
) {
    companion object {
        /** Environment variables win over values from a local `.env` file. */
        fun load(
            environment: Map<String, String> = System.getenv(),
            envFile: Path = Path.of(".env"),
        ): AppConfig = from(Env(DotEnv.load(envFile) + environment))

        fun from(env: Env): AppConfig {
            val dataDir = env.path("DATA_DIR") ?: Path.of("data")
            val musicDir = env.path("MUSIC_DIR") ?: dataDir.resolve("music")
            val windows = System.getProperty("os.name").lowercase().contains("win")
            val ytdlpDefault = dataDir.resolve("bin").resolve(if (windows) "yt-dlp.exe" else "yt-dlp")

            val slskdUrl = env.string("SLSKD_URL")
            val slskd = if (slskdUrl != null && env.bool("SLSKD_ENABLED", true)) {
                SlskdConfig(
                    url = slskdUrl,
                    apiKey = env.string("SLSKD_API_KEY"),
                    downloadsDir = env.path("SLSKD_DOWNLOADS_DIR")
                        ?: throw ConfigException("SLSKD_DOWNLOADS_DIR is required when SLSKD_URL is set"),
                    importMode = when (env.string("SLSKD_IMPORT_MODE", "move").lowercase()) {
                        "move" -> ImportMode.MOVE
                        "copy" -> ImportMode.COPY
                        else -> throw ConfigException("SLSKD_IMPORT_MODE must be 'move' or 'copy'")
                    },
                    searchTimeout = env.seconds("SLSKD_SEARCH_TIMEOUT_SECONDS", 12),
                    playWait = env.seconds("SLSKD_PLAY_WAIT_SECONDS", 30),
                    backgroundTimeout = env.seconds("SLSKD_BACKGROUND_TIMEOUT_SECONDS", 300),
                    attemptTimeout = env.seconds("SLSKD_ATTEMPT_TIMEOUT_SECONDS", 90),
                    maxAttempts = env.int("SLSKD_MAX_ATTEMPTS", 3),
                    maxConcurrentFetches = env.int("SLSKD_MAX_CONCURRENT_FETCHES", 2),
                    failureCooldown = env.int("SLSKD_FAILURE_COOLDOWN_MINUTES", 30).minutes,
                    minBitrate = env.int("SLSKD_MIN_BITRATE", 192),
                    allowedExtensions = env.list("SLSKD_ALLOWED_EXTENSIONS", listOf("flac", "mp3", "ogg", "opus", "m4a")),
                    durationTolerance = env.seconds("SLSKD_DURATION_TOLERANCE_SECONDS", 10),
                    maxPeerQueue = env.int("SLSKD_MAX_PEER_QUEUE", 100),
                    minMatchScore = env.double("SLSKD_MIN_MATCH_SCORE", 0.6),
                )
            } else {
                null
            }

            return AppConfig(
                discord = DiscordConfig(
                    token = env.require("DISCORD_TOKEN"),
                    devGuildId = env.long("DISCORD_GUILD_ID"),
                ),
                paths = PathsConfig(dataDir, musicDir),
                ytdlp = YtDlpConfig(
                    path = env.path("YTDLP_PATH") ?: ytdlpDefault,
                    downloadUrl = env.string("YTDLP_DOWNLOAD_URL"),
                    autoUpdate = env.bool("YTDLP_AUTO_UPDATE", true),
                    updateInterval = env.int("YTDLP_UPDATE_INTERVAL_HOURS", 12).hours,
                    updateChannel = env.string("YTDLP_UPDATE_CHANNEL", "stable"),
                    minUpdateGap = env.int("YTDLP_MIN_UPDATE_GAP_MINUTES", 15).minutes,
                    cookiesFile = env.path("YTDLP_COOKIES_FILE"),
                    extraArgs = env.string("YTDLP_EXTRA_ARGS")?.split(Regex("\\s+"))?.filter { it.isNotBlank() }.orEmpty(),
                ),
                ffmpeg = FfmpegConfig(
                    path = env.string("FFMPEG_PATH"),
                    autoDownload = env.bool("FFMPEG_AUTO_DOWNLOAD", true),
                    downloadUrl = env.string("FFMPEG_DOWNLOAD_URL"),
                    bitrateKbps = env.int("OPUS_BITRATE_KBPS", 128),
                ),
                slskd = slskd,
                player = PlayerConfig(
                    idleDisconnect = env.seconds("IDLE_DISCONNECT_SECONDS", 300),
                    maxQueueSize = env.int("MAX_QUEUE_SIZE", 200),
                    prefetchDepth = env.int("PREFETCH_DEPTH", 3),
                    prebufferTimeout = env.seconds("PREBUFFER_TIMEOUT_SECONDS", 30),
                    panelBumpAfterMessages = env.int("PANEL_BUMP_AFTER_MESSAGES", 10),
                    panelBumpInterval = env.int("PANEL_BUMP_MIN_INTERVAL_MINUTES", 10).minutes,
                ),
                spotify = SpotifyConfig(
                    clientId = env.string("SPOTIFY_CLIENT_ID"),
                    clientSecret = env.string("SPOTIFY_CLIENT_SECRET"),
                )
            )
        }
    }
}
