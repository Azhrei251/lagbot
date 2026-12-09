package com.azhapps.lagbot.media.ytdlp

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import com.azhapps.lagbot.config.YtDlpConfig
import com.azhapps.lagbot.http.appJson
import com.azhapps.lagbot.media.LookupException
import com.azhapps.lagbot.media.YoutubeClient
import com.azhapps.lagbot.model.Track
import com.azhapps.lagbot.util.ProcessRunner
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger {}

/** [YoutubeClient] backed by the yt-dlp command line tool. */
class YtDlpClient(
    private val manager: YtDlpManager,
    private val config: YtDlpConfig,
) : YoutubeClient {

    override suspend fun lookup(input: String, requestedBy: String): Track {
        val target = if (input.startsWith("http://") || input.startsWith("https://")) input else "ytsearch1:$input"
        var result = runLookup(target)
        if (result.exitCode != 0 && looksLikeStaleYtDlp(result.stderr) && manager.updateNow("lookup failed")) {
            result = runLookup(target)
        }
        if (result.exitCode != 0) {
            log.warn { "yt-dlp lookup failed: ${result.stderr.trim().take(500)}" }
            throw LookupException(friendlyError(result.stderr))
        }
        return parse(result.stdout, requestedBy)
    }

    override fun streamCommand(track: Track): List<String> =
        listOf(manager.path.toString()) + commonArgs() + listOf(
            "--no-playlist",
            "-f", "bestaudio/best",
            "-o", "-",
            "--quiet", "--no-warnings", "--no-progress",
            "--", track.url,
        )

    private suspend fun runLookup(target: String) = try {
        ProcessRunner.run(
            listOf(manager.path.toString()) + commonArgs() + listOf(
                "--no-playlist", "--dump-single-json", "--skip-download", "--no-warnings", "--", target,
            ),
            60.seconds,
        )
    } catch (e: TimeoutException) {
        throw LookupException("YouTube took too long to respond")
    }

    private fun commonArgs(): List<String> = buildList {
        config.cookiesFile?.let { addAll(listOf("--cookies", it.toString())) }
        addAll(config.extraArgs)
    }

    private fun looksLikeStaleYtDlp(stderr: String): Boolean {
        val text = stderr.lowercase()
        return listOf("unable to extract", "http error 403", "sign in to confirm", "nsig", "player response", "challenge")
            .any { it in text }
    }

    private fun friendlyError(stderr: String): String {
        val text = stderr.lowercase()
        return when {
            "video unavailable" in text || "private video" in text -> "that video is unavailable"
            "sign in to confirm" in text -> "YouTube asked for a sign-in (try setting YTDLP_COOKIES_FILE)"
            "unsupported url" in text -> "that link isn't supported"
            else -> "couldn't load that (${stderr.lines().lastOrNull { it.isNotBlank() }?.take(120) ?: "unknown error"})"
        }
    }

    private fun parse(stdout: String, requestedBy: String): Track {
        val root = appJson.parseToJsonElement(stdout).jsonObject
        val info: JsonObject = if (root.str("_type") == "playlist") {
            (root["entries"] as? JsonArray)?.firstOrNull()?.jsonObject
                ?: throw LookupException("no results found")
        } else {
            root
        }
        if ((info["is_live"] as? JsonPrimitive)?.booleanOrNull == true) {
            throw LookupException("live streams aren't supported")
        }
        val id = info.str("id") ?: throw LookupException("the result had no id")
        val safeId = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return Track(
            id = safeId,
            title = info.str("title") ?: "Unknown title",
            uploader = info.str("uploader") ?: info.str("channel"),
            artist = info.str("artist")?.split(",")?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            trackName = info.str("track"),
            durationSeconds = (info["duration"] as? JsonPrimitive)?.doubleOrNull?.toLong(),
            url = info.str("webpage_url") ?: "https://www.youtube.com/watch?v=$id",
            requestedBy = requestedBy,
            thumbnailUrl = info.str("thumbnail"),
        )
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
