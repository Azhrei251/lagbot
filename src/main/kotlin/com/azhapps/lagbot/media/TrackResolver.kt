package com.azhapps.lagbot.media

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import com.azhapps.lagbot.model.Track
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

private val log = KotlinLogging.logger {}

sealed interface ResolvedAudio {
    /** A file on local disk. [fromLibrary] is false when it was fetched just now. */
    data class Local(val path: Path, val fromLibrary: Boolean) : ResolvedAudio

    /** Stream from the remote source (YouTube via yt-dlp). [note] explains why we fell back, if we did. */
    data class Stream(val note: String?) : ResolvedAudio
}

data class ResolverSettings(
    val playWait: Duration,
    val backgroundTimeout: Duration,
    val failureCooldown: Duration,
    val maxConcurrentFetches: Int,
)

/**
 * Decides where a track's audio comes from: local library first, then a (time-boxed) Soulseek fetch,
 * and finally a direct YouTube stream. A fetch that misses the time box keeps running in the
 * background, so the next play of that track is local.
 */
class TrackResolver(
    private val library: LocalLibrary,
    private val fetcher: TrackFetcher?,
    private val scope: CoroutineScope,
    private val settings: ResolverSettings,
) {
    private val inflight = ConcurrentHashMap<String, Deferred<Path?>>()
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
            return ResolvedAudio.Stream("it wasn't found on Soulseek recently")
        }

        progress("🔎 **${track.title.take(80)}** isn't in the local library — checking Soulseek (up to ${settings.playWait.inWholeSeconds}s)…")
        val job = startFetch(track)
        val path = withTimeoutOrNull(settings.playWait) { job.await() }
        return if (path != null) {
            ResolvedAudio.Local(path, fromLibrary = false)
        } else {
            ResolvedAudio.Stream("Soulseek didn't deliver in time (it keeps trying in the background for next time)")
        }
    }

    private fun recentlyFailed(track: Track): Boolean {
        val at = failedAt[track.id] ?: return false
        if (System.currentTimeMillis() - at < settings.failureCooldown.inWholeMilliseconds) return true
        failedAt.remove(track.id)
        return false
    }

    private fun startFetch(track: Track): Deferred<Path?> =
        inflight.computeIfAbsent(track.id) {
            scope.async {
                try {
                    val result = permits.withPermit {
                        withTimeoutOrNull(settings.backgroundTimeout) { fetcher!!.fetch(track) }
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
        }
}
