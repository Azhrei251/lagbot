package com.azhapps.lagbot.media.slskd

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.azhapps.lagbot.config.ImportMode
import com.azhapps.lagbot.config.SlskdConfig
import com.azhapps.lagbot.media.FetchProgress
import com.azhapps.lagbot.media.LocalLibrary
import com.azhapps.lagbot.media.TrackFetcher
import com.azhapps.lagbot.model.Track
import com.azhapps.lagbot.util.Format
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

private val log = KotlinLogging.logger {}

/** Finds a track on Soulseek via [SoulseekClient], downloads it and imports it into the library. */
class SoulseekTrackFetcher(
    private val client: SoulseekClient,
    private val library: LocalLibrary,
    private val config: SlskdConfig,
) : TrackFetcher {

    private val ranker = CandidateRanker(config.matchRules())

    override suspend fun fetch(track: Track, progress: FetchProgress): Path? {
        val terms = TitleParser.parse(track)
        val queries = listOf(terms.query, terms.titleQuery).filter { it.isNotBlank() }.distinct()

        for (query in queries) {
            log.info { "Soulseek: searching '$query' for '${track.title}'" }
            progress.status = "🔎 Searching Soulseek for “${Format.safe(query)}”…"
            val found = client.search(query, config.searchTimeout) { partial ->
                ranker.rank(partial, terms, track.durationSeconds)
                    .any { it.score >= GOOD_ENOUGH && it.file.hasFreeUploadSlot }
            }
            val stats = RankStats()
            val ranked = ranker.rank(found, terms, track.durationSeconds, stats)
            log.info { "Soulseek: ${found.size} files found, ${ranked.size} acceptable (rejected: $stats)" }
            val peers = found.map { it.username }.distinct().size
            progress.status = if (ranked.isEmpty()) {
                "📋 Soulseek: ${found.size} files from $peers peers, none looked right"
            } else {
                "📋 Soulseek: found ${ranked.size} matching file(s) — trying the best one"
            }
            if (ranked.isEmpty() && found.isNotEmpty()) {
                log.info {
                    "Soulseek: e.g. " + found.take(3).joinToString("; ") {
                        "'${it.baseName}' [${it.extension}, ${it.bitRate ?: "?"} kbps, ${it.lengthSeconds ?: "?"}s]"
                    } + " — wanted '${terms.title}' by '${terms.artist ?: "?"}' (${track.durationSeconds ?: "?"}s)"
                }
            }

            for (candidate in ranked.take(config.maxAttempts)) {
                download(track, candidate.file, progress)?.let { return it }
            }
        }
        return null
    }

    private suspend fun download(track: Track, file: SoulseekFile, progress: FetchProgress): Path? {
        log.info { "Soulseek: requesting '${file.baseName}' from ${file.username}" }
        progress.status = "⬇️ Requesting “${Format.safe(file.baseName.take(60))}” from ${Format.safe(file.username)}…"
        val handle = try {
            client.enqueue(file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn { "Soulseek: could not queue download from ${file.username}: ${e.message}" }
            return null
        }

        val outcome = try {
            client.awaitDownload(handle, file, config.attemptTimeout) { update ->
                progress.transferring = update.state.contains("InProgress", ignoreCase = true) ||
                    update.state.contains("Initializing", ignoreCase = true)
                progress.status = describe(file, update)
            }
        } finally {
            progress.transferring = false
        }

        when (outcome) {
            DownloadOutcome.Succeeded -> Unit
            is DownloadOutcome.Failed -> {
                log.info { "Soulseek: download from ${file.username} failed (${outcome.reason})" }
                return null
            }
            is DownloadOutcome.TimedOut -> {
                log.info { "Soulseek: download from ${file.username} timed out (${outcome.lastState})" }
                return null
            }
        }

        progress.status = "📦 Adding it to the library…"
        val downloaded = locate(file, handle)
        if (downloaded == null) {
            log.warn { "Soulseek: download finished but '${file.baseName}' was not found under ${config.downloadsDir}" }
            return null
        }
        val imported = try {
            library.import(track, downloaded)
        } catch (e: IOException) {
            log.warn { "Soulseek: could not import ${downloaded.fileName}: ${e.message}" }
            null
        }
        if (imported != null && config.importMode == ImportMode.MOVE) {
            removeEmptyDirectories(config.downloadsDir.resolve(handle.destination))
        }
        return imported
    }

    private fun describe(file: SoulseekFile, update: DownloadProgress): String {
        val name = Format.safe(file.baseName.take(60))
        val peer = Format.safe(file.username)
        return when {
            update.state.contains("InProgress", ignoreCase = true) ->
                "⬇️ Downloading “$name” from $peer" + (update.percentComplete?.let { " — ${it.toInt()}%" } ?: "")
            update.state.contains("Queued", ignoreCase = true) ->
                "⏳ Waiting in $peer's queue" + (update.placeInQueue?.takeIf { it > 0 }?.let { " (position $it)" } ?: "")
            else -> "⬇️ Requesting “$name” from $peer…"
        }
    }

    /**
     * slskd decides the layout inside the destination folder we gave it, so look for the file by name and
     * size there first, then (in case slskd ignored the destination) anywhere in the downloads directory.
     */
    private suspend fun locate(file: SoulseekFile, handle: DownloadHandle): Path? {
        val destination = config.downloadsDir.resolve(handle.destination)
        repeat(10) {
            findDownloaded(file, destination)?.let { return it }
            findDownloaded(file, config.downloadsDir)?.let { return it }
            delay(500)
        }
        return null
    }

    private suspend fun findDownloaded(file: SoulseekFile, root: Path): Path? = withContext(Dispatchers.IO) {
        if (!Files.isDirectory(root)) return@withContext null
        Files.walk(root).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.fileName.toString() == file.baseName }
                .filter { file.size <= 0 || Files.size(it) == file.size }
                .max(Comparator.comparingLong<Path> { Files.getLastModifiedTime(it).toMillis() })
                .orElse(null)
        }
    }

    /** Removes the (now empty) per-download folder slskd created; never touches directories that still hold files. */
    private suspend fun removeEmptyDirectories(root: Path) = withContext(Dispatchers.IO) {
        if (!Files.isDirectory(root)) return@withContext
        try {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder<Path>()).forEach { path ->
                    if (Files.isDirectory(path)) {
                        val empty = Files.list(path).use { children -> !children.findAny().isPresent }
                        if (empty) Files.deleteIfExists(path)
                    }
                }
            }
        } catch (e: IOException) {
            log.debug { "Could not clean up ${root.fileName}: ${e.message}" }
        }
    }

    private companion object {
        /** A free-slot candidate at or above this score ends the search early. */
        const val GOOD_ENOUGH = 0.85
    }
}
