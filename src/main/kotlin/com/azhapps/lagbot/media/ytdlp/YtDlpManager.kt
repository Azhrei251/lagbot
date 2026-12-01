package com.azhapps.lagbot.media.ytdlp

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.azhapps.lagbot.config.YtDlpConfig
import com.azhapps.lagbot.http.FileDownloader
import com.azhapps.lagbot.media.ToolUpdater
import com.azhapps.lagbot.util.ProcessRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger {}

/**
 * Owns the yt-dlp binary: downloads it on first run and keeps it current without a redeploy.
 *
 * The standalone yt-dlp release binary can update itself in place (`yt-dlp -U`), so the binary lives in
 * a writable location (the /data volume in Docker). Every playback spawns a fresh process, so an
 * update takes effect on the very next track.
 */
class YtDlpManager(
    private val config: YtDlpConfig,
    private val downloader: FileDownloader,
) : ToolUpdater {

    private val updateMutex = Mutex()

    @Volatile
    private var lastUpdateAttempt = 0L

    val path: Path get() = config.path

    /** Installs the binary if missing, logs its version and starts the periodic update loop. */
    suspend fun start(scope: CoroutineScope) {
        val freshlyInstalled = ensureInstalled()
        val version = version()
        log.info { "yt-dlp ${version ?: "(version unknown)"} at ${config.path}" }
        if (!config.autoUpdate) {
            log.info { "yt-dlp auto-update is disabled" }
            return
        }
        scope.launch {
            if (!freshlyInstalled) updateNow("startup")
            while (isActive) {
                delay(config.updateInterval)
                updateNow("scheduled")
            }
        }
    }

    /**
     * Recent yt-dlp releases need a JavaScript runtime (deno by default) to solve YouTube's challenges.
     * Without one, many videos fail or only expose unusable formats, so say so loudly at start-up.
     */
    suspend fun checkJavaScriptRuntime() {
        val deno = runCatching { ProcessRunner.run(listOf("deno", "--version"), 15.seconds) }.getOrNull()
        if (deno != null && deno.exitCode == 0) {
            log.info { "JavaScript runtime for yt-dlp: ${deno.stdout.lineSequence().firstOrNull()}" }
        } else {
            log.warn {
                "deno was not found on the PATH. yt-dlp needs a JavaScript runtime to solve YouTube's challenges; without " +
                    "one many videos fail. Install deno (https://deno.com), or enable another runtime with " +
                    "YTDLP_EXTRA_ARGS (for example '--js-runtimes node')."
            }
        }
    }

    /** Returns true if the binary had to be downloaded. */
    private suspend fun ensureInstalled(): Boolean {
        if (Files.isRegularFile(config.path)) return false
        val url = config.downloadUrl ?: defaultDownloadUrl()
        log.info { "yt-dlp not found at ${config.path}; downloading $url" }
        downloader.download(url, config.path)
        config.path.toFile().setExecutable(true)
        return true
    }

    suspend fun version(): String? = runCatching {
        ProcessRunner.run(listOf(config.path.toString(), "--version"), 30.seconds).stdout.trim().ifEmpty { null }
    }.getOrNull()

    override suspend fun updateNow(reason: String): Boolean {
        if (!config.autoUpdate) return false
        return updateMutex.withLock {
            val now = System.currentTimeMillis()
            val sinceLast = now - lastUpdateAttempt
            if (lastUpdateAttempt != 0L && reason != "scheduled" && sinceLast < config.minUpdateGap.inWholeMilliseconds) {
                log.info { "Skipping yt-dlp update ($reason): last attempt was ${sinceLast / 1000}s ago" }
                return@withLock false
            }
            lastUpdateAttempt = now
            runUpdate(reason)
        }
    }

    private suspend fun runUpdate(reason: String): Boolean {
        val before = version()
        val args = if (config.updateChannel == "stable") listOf("-U") else listOf("--update-to", config.updateChannel)
        log.info { "Updating yt-dlp ($reason, channel=${config.updateChannel}, current=$before)…" }
        val result = try {
            ProcessRunner.run(listOf(config.path.toString()) + args, 120.seconds)
        } catch (e: Exception) {
            log.warn { "yt-dlp update failed to run: ${e.message}" }
            return false
        }
        if (result.exitCode != 0) {
            log.warn { "yt-dlp update exited with ${result.exitCode}: ${(result.stderr + result.stdout).trim().take(500)}" }
            return false
        }
        val after = version()
        val changed = after != null && after != before
        log.info { if (changed) "yt-dlp updated $before -> $after" else "yt-dlp already up to date ($after)" }
        return changed
    }

    private fun defaultDownloadUrl(): String {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val asset = when {
            "win" in os -> "yt-dlp.exe"
            "mac" in os || "darwin" in os -> "yt-dlp_macos"
            arch == "aarch64" || arch == "arm64" -> "yt-dlp_linux_aarch64"
            else -> "yt-dlp_linux"
        }
        return "https://github.com/yt-dlp/yt-dlp/releases/latest/download/$asset"
    }
}
