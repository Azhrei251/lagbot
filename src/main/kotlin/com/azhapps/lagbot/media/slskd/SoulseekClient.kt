package com.azhapps.lagbot.media.slskd

import kotlin.time.Duration

data class SoulseekFile(
    val username: String,
    /** Full remote path as Soulseek reports it (backslash separated). */
    val filename: String,
    val size: Long,
    val bitRate: Int?,
    val lengthSeconds: Int?,
    val extension: String,
    val isLocked: Boolean,
    val hasFreeUploadSlot: Boolean,
    val queueLength: Long,
    val uploadSpeed: Long,
) {
    val baseName: String get() = filename.substringAfterLast('\\').substringAfterLast('/')
}

/** Identifies a queued download so it can be awaited and its file located on disk. */
data class DownloadHandle(
    val batchId: String,
    val username: String,
    /** Sub-directory of slskd's downloads directory that this download was told to use. */
    val destination: String,
)

/** A snapshot of an in-flight download, as reported by the Soulseek client. */
data class DownloadProgress(
    val state: String,
    val percentComplete: Double?,
    val placeInQueue: Int?,
)

sealed interface DownloadOutcome {
    data object Succeeded : DownloadOutcome

    data class Failed(val reason: String) : DownloadOutcome

    data class TimedOut(val lastState: String?) : DownloadOutcome
}

/** What the bot needs from a Soulseek client. The slskd implementation is [SlskdClient]. */
interface SoulseekClient {
    /**
     * Runs a search and returns every file found. [earlyExit] is consulted with the results so far
     * while the search is running; returning true ends the search early.
     */
    suspend fun search(
        query: String,
        timeout: Duration,
        earlyExit: (List<SoulseekFile>) -> Boolean = { false },
    ): List<SoulseekFile>

    /** Queues a download. Throws if the client refuses it. */
    suspend fun enqueue(file: SoulseekFile): DownloadHandle

    /** Waits for the download to finish. [onProgress] is called on every poll with the transfer's current state. */
    suspend fun awaitDownload(
        handle: DownloadHandle,
        file: SoulseekFile,
        timeout: Duration,
        onProgress: (DownloadProgress) -> Unit = {},
    ): DownloadOutcome
}
