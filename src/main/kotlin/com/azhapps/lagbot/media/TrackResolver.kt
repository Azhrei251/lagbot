package com.azhapps.lagbot.media

import com.azhapps.lagbot.model.Track
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.TimeSource

private val log = KotlinLogging.logger {}

sealed interface ResolvedAudio {
    /** A file on local disk. [fromLibrary] is false when it was fetched just now. */
    data class Local(val path: Path, val fromLibrary: Boolean) : ResolvedAudio

    /** Stream from the remote source (YouTube via yt-dlp). [note] explains why we fell back, if we did. */
    data class Stream(val note: String?) : ResolvedAudio
}

data class ResolverSettings(
    /** How long to wait for a fetch to finish before giving up on it for this play. */
    val playWait: Duration,
    /** Extra time allowed past [playWait], but only while a peer is actively sending the file. */
    val transferGrace: Duration,
    val backgroundTimeout: Duration,
    val failureCooldown: Duration,
    val maxConcurrentFetches: Int,
)

/**
 * Decides where a track's audio comes from: local library first, then a (time-boxed) Soulseek fetch,
 * and finally a direct YouTube stream. A fetch that misses the time box keeps running in the
 * background, so the next play of that track is local.
 *
 * The time box is progress-aware: if the search found a peer and the file is already being transferred when
 * [ResolverSettings.playWait] runs out, we keep waiting (up to [ResolverSettings.transferGrace]) instead of
 * abandoning a download that is about to finish.
 */
class TrackResolver(
    private val library: LocalLibrary,
    private val fetcher: TrackFetcher?,
    private val scope: CoroutineScope,
    private val settings: ResolverSettings,
) {
    private class Fetch(val job: Deferred<Path?>, val progress: FetchProgress)

    private val inflight = ConcurrentHashMap<String, Fetch>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val permits = Semaphore(maxOf(1, settings.maxConcurrentFetches))

    /** Starts a background fetch for a track that will be played soon. Cheap to call repeatedly. */
    fun prefetch(track: Track) {
        if (fetcher == null || library.find(track) != null || recentlyFailed(track)) return
        startFetch(track)
    }

    suspend fun resolve(track: Track, progress: suspend (String) -> Unit): ResolvedAudio {
        library.find(track)?.let { return ResolvedAudio.Local(it, fromLibrary = true) }
        if (fetcher == null) return ResolvedAudio.Stream(null)
        if (recentlyFailed(track)) {
            log.info { "Skipping Soulseek for '${track.title}': it failed recently" }
            return ResolvedAudio.Stream("it wasn't found on Soulseek recently")
        }

        progress(
            "🔎 Not in the local library — checking Soulseek " +
                "(up to ${settings.playWait.inWholeSeconds}s, longer if a download is already in progress)…",
        )
        val path = awaitFetch(startFetch(track), progress)
        return if (path != null) {
            ResolvedAudio.Local(path, fromLibrary = false)
        } else {
            log.info { "Falling back to YouTube for '${track.title}': Soulseek did not deliver in time" }
            ResolvedAudio.Stream("Soulseek didn't deliver in time — it keeps trying in the background, so next time it should be local")
        }
    }

    private suspend fun awaitFetch(fetch: Fetch, report: suspend (String) -> Unit): Path? {
        val started = TimeSource.Monotonic.markNow()
        var lastStatus: String? = null
        while (true) {
            fetch.progress.status?.let { status ->
                if (status != lastStatus) {
                    lastStatus = status
                    report(status)
                }
            }
            if (fetch.job.isCompleted) return fetch.job.await()
            val elapsed = started.elapsedNow()
            if (elapsed >= settings.playWait + settings.transferGrace) return null
            if (elapsed >= settings.playWait && !fetch.progress.transferring) return null
            delay(250)
        }
    }

    private fun recentlyFailed(track: Track): Boolean {
        val at = failedAt[track.id] ?: return false
        if (System.currentTimeMillis() - at < settings.failureCooldown.inWholeMilliseconds) return true
        failedAt.remove(track.id)
        return false
    }

    private fun startFetch(track: Track): Fetch =
        inflight.computeIfAbsent(track.id) {
            val progress = FetchProgress()
            val job = scope.async {
                try {
                    val result = permits.withPermit {
                        withTimeoutOrNull(settings.backgroundTimeout) { fetcher!!.fetch(track, progress) }
                    }
                    if (result == null) failedAt[track.id] = System.currentTimeMillis()
                    result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(e) { "Fetch failed for '${track.title}'" }
                    failedAt[track.id] = System.currentTimeMillis()
                    null
                } finally {
                    inflight.remove(track.id)
                }
            }
            Fetch(job, progress)
        }
}
