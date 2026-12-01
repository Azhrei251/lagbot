package com.azhapps.lagbot.audio

import com.azhapps.lagbot.config.FfmpegConfig
import com.azhapps.lagbot.http.FileDownloader
import com.azhapps.lagbot.util.ProcessRunner
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger {}

class FfmpegUnavailableException(message: String) : RuntimeException(message)

/**
 * Makes sure an ffmpeg executable is available, downloading one on first run if necessary.
 *
 * Resolution order:
 *  1. `FFMPEG_PATH`, if set (never overridden: if it does not work, startup fails)
 *  2. `ffmpeg` on the PATH
 *  3. a copy previously downloaded into [binDir]
 *  4. download a static build into [binDir] (unless `FFMPEG_AUTO_DOWNLOAD=false`)
 */
class FfmpegManager(
    private val config: FfmpegConfig,
    private val binDir: Path,
    private val downloader: FileDownloader,
) {
    /** The executable to run. Only meaningful after [ensureAvailable] has succeeded. */
    @Volatile
    var path: String = config.path ?: "ffmpeg"
        private set

    suspend fun ensureAvailable(): String {
        config.path?.let { explicit ->
            if (works(explicit)) return use(explicit)
            throw FfmpegUnavailableException(
                "FFMPEG_PATH is set to '$explicit' but running it failed. Fix the path, or unset FFMPEG_PATH so " +
                    "lagbot can use ffmpeg from the PATH or download its own.",
            )
        }

        if (works("ffmpeg")) return use("ffmpeg")

        val managed = binDir.resolve(executableName())
        if (Files.isRegularFile(managed) && works(managed.toString())) return use(managed.toString())

        if (!config.autoDownload) {
            throw FfmpegUnavailableException(
                "ffmpeg was not found on the PATH and FFMPEG_AUTO_DOWNLOAD is off. Install ffmpeg or set FFMPEG_PATH.",
            )
        }

        download(managed)
        if (!works(managed.toString())) {
            throw FfmpegUnavailableException(
                "Downloaded ffmpeg to $managed but it would not run. Install ffmpeg yourself or set FFMPEG_PATH.",
            )
        }
        return use(managed.toString())
    }

    private fun use(executable: String): String {
        path = executable
        return executable
    }

    private suspend fun works(command: String): Boolean = try {
        val result = ProcessRunner.run(listOf(command, "-version"), 20.seconds)
        if (result.exitCode == 0) {
            log.info { "ffmpeg: ${result.stdout.lineSequence().firstOrNull()?.take(100)} ($command)" }
            true
        } else {
            false
        }
    } catch (e: Exception) {
        log.debug { "ffmpeg check failed for '$command': ${e.message}" }
        false
    }

    private suspend fun download(target: Path) {
        val url = config.downloadUrl ?: defaultDownloadUrl()
            ?: throw FfmpegUnavailableException(
                "ffmpeg was not found and there is no automatic download for this platform " +
                    "(${System.getProperty("os.name")}/${System.getProperty("os.arch")}). " +
                    "Install it (e.g. `brew install ffmpeg`) or set FFMPEG_PATH.",
            )
        log.info { "ffmpeg not found; downloading $url (one-time, roughly 100-200 MB)…" }

        Files.createDirectories(binDir)
        val archive = binDir.resolve("ffmpeg-download.part")
        try {
            downloader.download(url, archive)
            withContext(Dispatchers.IO) {
                when {
                    url.endsWith(".zip") -> extractZip(archive, target)
                    url.endsWith(".tar.xz") || url.endsWith(".tar.gz") || url.endsWith(".tgz") -> extractTar(archive, target)
                    else -> Files.move(archive, target, StandardCopyOption.REPLACE_EXISTING) // a bare binary
                }
            }
            target.toFile().setExecutable(true)
            log.info { "ffmpeg installed at $target" }
        } catch (e: FfmpegUnavailableException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw FfmpegUnavailableException(
                "Could not download ffmpeg from $url: ${e.message}. Install ffmpeg yourself or set FFMPEG_PATH.",
            )
        } finally {
            Files.deleteIfExists(archive)
        }
    }

    private fun extractZip(archive: Path, target: Path) {
        val exe = executableName()
        ZipInputStream(Files.newInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory && (entry.name == exe || entry.name.endsWith("/bin/$exe"))) {
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
                    return
                }
            }
        }
        throw FfmpegUnavailableException("The downloaded archive did not contain bin/$exe")
    }

    private suspend fun extractTar(archive: Path, target: Path) {
        val scratch = binDir.resolve("ffmpeg-extract")
        try {
            Files.createDirectories(scratch)
            val result = ProcessRunner.run(listOf("tar", "-xf", archive.toString(), "-C", scratch.toString()), 180.seconds)
            if (result.exitCode != 0) {
                throw FfmpegUnavailableException("Extracting ffmpeg failed: ${result.stderr.trim().take(300)}")
            }
            val found = Files.walk(scratch).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString() == "ffmpeg" }.findFirst().orElse(null)
            } ?: throw FfmpegUnavailableException("The downloaded archive did not contain an ffmpeg binary")
            Files.move(found, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (Files.exists(scratch)) {
                Files.walk(scratch).use { stream -> stream.sorted(Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) } }
            }
        }
    }

    private fun executableName(): String = if (isWindows()) "ffmpeg.exe" else "ffmpeg"

    private fun isWindows(): Boolean = System.getProperty("os.name").lowercase().contains("win")

    /** Static GPL builds published by the yt-dlp project (BtbN's FFmpeg-Builds). There is no macOS build. */
    private fun defaultDownloadUrl(): String? {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val arm = arch == "aarch64" || arch == "arm64"
        val asset = when {
            "win" in os -> if (arm) "ffmpeg-master-latest-winarm64-gpl.zip" else "ffmpeg-master-latest-win64-gpl.zip"
            "linux" in os -> if (arm) "ffmpeg-master-latest-linuxarm64-gpl.tar.xz" else "ffmpeg-master-latest-linux64-gpl.tar.xz"
            else -> return null
        }
        return "https://github.com/yt-dlp/FFmpeg-Builds/releases/latest/download/$asset"
    }
}
