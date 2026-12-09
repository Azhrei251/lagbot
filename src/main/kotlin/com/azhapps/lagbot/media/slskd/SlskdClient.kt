package com.azhapps.lagbot.media.slskd

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.net.URLEncoder
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.TimeSource

private val log = KotlinLogging.logger {}

/**
 * [SoulseekClient] backed by slskd's REST API (v0).
 *
 * Used endpoints (checked against slskd's swagger.json):
 *  - POST   /searches                              start a search (only id + text are sent; slskd's defaults apply)
 *  - GET    /searches/{id}, /searches/{id}/responses
 *  - PUT    /searches/{id}                         stop a search
 *  - DELETE /searches/{id}
 *  - POST   /transfers/downloads/batches           enqueue downloads (the per-user POST is obsolete)
 *  - GET    /transfers/downloads/batches/{id}      poll the batch and its transfers
 *  - DELETE /transfers/downloads/{username}/{id}   cancel (and with ?remove=true, remove) a transfer
 *
 * The swagger does not document the JSON of the search state/response objects or the API-key header
 * (`X-API-Key`); those follow slskd's documentation.
 */
class SlskdClient(private val http: HttpClient) : SoulseekClient {

    override suspend fun search(
        query: String,
        searchTimeout: Duration,
        earlyExit: (List<SoulseekFile>) -> Boolean,
    ): List<SoulseekFile> = coroutineScope {
        val id = UUID.randomUUID().toString()
        val startedAt = TimeSource.Monotonic.markNow()

        // slskd may hold the POST open until the search has finished, so it runs alongside the polling loop.
        val starter = async {
            runCatching {
                http.post("api/v0/searches") {
                    contentType(ContentType.Application.Json)
                    timeout { requestTimeoutMillis = 120_000 }
                    // Deliberately only id + text: slskd's own defaults (the same ones its web UI uses) apply.
                    // We end the search ourselves via PUT once our timeout passes, so no timeout unit is involved.
                    setBody(SearchRequest(id = id, searchText = query))
                }
            }
        }

        val deadline = TimeSource.Monotonic.markNow() + searchTimeout
        var files = emptyList<SoulseekFile>()
        var lastState: SearchState? = null
        try {
            while (true) {
                delay(1_500)
                if (starter.isCompleted) starter.await().exceptionOrNull()?.let { throw it }
                val state = fetchState(id) // null until slskd has registered the search
                if (state != null) {
                    lastState = state
                    files = fetchFiles(id)
                    log.debug { "slskd search '$query': state='${state.state}' complete=${state.isComplete} files=${files.size}" }
                    if (state.isComplete || earlyExit(files)) break
                }
                if (deadline.hasPassedNow()) break
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { http.put("api/v0/searches/$id") } // stop; 304 if it already finished
                runCatching { http.delete("api/v0/searches/$id") }
                starter.cancel()
            }
        }
        val elapsed = startedAt.elapsedNow()
        log.info {
            "slskd search '$query': ${files.size} files from ${files.map { it.username }.distinct().size} peers " +
                "in ${elapsed.inWholeSeconds}s (state='${lastState?.state ?: "never registered"}')"
        }
        files
    }

    private suspend fun fetchState(id: String): SearchState? = try {
        http.get("api/v0/searches/$id").body<SearchState>()
    } catch (e: ClientRequestException) {
        if (e.response.status == HttpStatusCode.NotFound) null else throw e
    }

    private suspend fun fetchFiles(searchId: String): List<SoulseekFile> {
        val responses = try {
            http.get("api/v0/searches/$searchId/responses").body<List<SearchResponse>>()
        } catch (e: ClientRequestException) {
            if (e.response.status == HttpStatusCode.NotFound) return emptyList() else throw e
        }
        return responses.flatMap { response ->
            response.files.map { file ->
                SoulseekFile(
                    username = response.username,
                    filename = file.filename,
                    size = file.size,
                    bitRate = file.bitRate,
                    lengthSeconds = file.length,
                    extension = (file.extension?.takeIf { it.isNotBlank() } ?: file.filename.substringAfterLast('.', ""))
                        .lowercase().removePrefix("."),
                    isLocked = false, // locked files arrive separately in `lockedFiles`, which we ignore
                    hasFreeUploadSlot = response.hasFreeUploadSlot,
                    queueLength = response.queueLength,
                    uploadSpeed = response.uploadSpeed,
                )
            }
        }
    }

    override suspend fun enqueue(file: SoulseekFile): DownloadHandle {
        // A private destination folder per download makes the finished file easy to find.
        val destination = "lagbot-" + UUID.randomUUID().toString().take(8)
        val response = http.post("api/v0/transfers/downloads/batches") {
            contentType(ContentType.Application.Json)
            setBody(
                EnqueueBatchRequest(
                    username = file.username,
                    files = listOf(BatchItem(filename = file.filename, size = file.size)),
                    options = BatchOptions(destination = destination),
                ),
            )
        }.body<EnqueueBatchResponse>()

        response.failures?.firstOrNull()?.let { error("slskd refused the download: ${it.message ?: "unknown reason"}") }
        val batch = response.batch ?: error("slskd returned no batch for the download")
        return DownloadHandle(batchId = batch.id, username = file.username, destination = destination)
    }

    override suspend fun awaitDownload(
        handle: DownloadHandle,
        file: SoulseekFile,
        timeout: Duration,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadOutcome {
        val deadline = TimeSource.Monotonic.markNow() + timeout
        var lastState: String? = null
        var transferId: String? = null
        while (true) {
            delay(1_000)
            val transfers = fetchBatch(handle.batchId)?.transfers.orEmpty()
            val transfer = transfers.firstOrNull { it.filename == file.filename } ?: transfers.singleOrNull()
            if (transfer != null) {
                transferId = transfer.id
                lastState = transfer.state
                onProgress(DownloadProgress(transfer.state, transfer.percentComplete, transfer.placeInQueue))
                when {
                    transfer.state.contains("Succeeded", ignoreCase = true) -> return DownloadOutcome.Succeeded
                    transfer.state.startsWith("Completed", ignoreCase = true) ->
                        return DownloadOutcome.Failed(transfer.state + (transfer.exception?.let { ": $it" } ?: ""))
                }
            }
            if (deadline.hasPassedNow()) {
                transferId?.let { cancel(handle.username, it) }
                return DownloadOutcome.TimedOut(lastState)
            }
        }
    }

    private suspend fun fetchBatch(batchId: String): BatchState? = try {
        http.get("api/v0/transfers/downloads/batches/$batchId").body<BatchState>()
    } catch (e: ClientRequestException) {
        if (e.response.status == HttpStatusCode.NotFound) null else throw e
    }

    private suspend fun cancel(username: String, transferId: String) {
        runCatching {
            http.delete("api/v0/transfers/downloads/${encode(username)}/$transferId") { parameter("remove", true) }
        }.onFailure { log.debug { "Could not cancel transfer $transferId: ${it.message}" } }
    }

    private fun encode(segment: String): String = URLEncoder.encode(segment, Charsets.UTF_8).replace("+", "%20")
}

// ---- wire models (only the fields we use; unknown fields are ignored) ------------------------------

@Serializable
private data class SearchRequest(
    val id: String,
    val searchText: String,
)

@Serializable
private data class SearchState(
    val id: String = "",
    val state: String = "",
    val isComplete: Boolean = false,
)

@Serializable
private data class SearchResponse(
    val username: String,
    val hasFreeUploadSlot: Boolean = false,
    val uploadSpeed: Long = 0,
    val queueLength: Long = 0,
    val files: List<SearchFile> = emptyList(),
)

/** Subset of slskd's `Soulseek.File`. */
@Serializable
private data class SearchFile(
    val filename: String,
    val size: Long = 0,
    val bitRate: Int? = null,
    val length: Int? = null,
    val extension: String? = null,
)

@Serializable
private data class EnqueueBatchRequest(
    val username: String,
    val files: List<BatchItem>,
    val options: BatchOptions? = null,
)

@Serializable
private data class BatchItem(val filename: String, val size: Long)

@Serializable
private data class BatchOptions(val destination: String? = null)

@Serializable
private data class EnqueueBatchResponse(
    val batch: BatchState? = null,
    val failures: List<BatchFailure>? = null,
)

@Serializable
private data class BatchFailure(val filename: String? = null, val message: String? = null)

@Serializable
private data class BatchState(
    val id: String = "",
    val username: String? = null,
    val transfers: List<BatchTransfer>? = null,
)

/** Subset of slskd's `slskd.Transfers.Transfer`. */
@Serializable
private data class BatchTransfer(
    val id: String = "",
    val filename: String? = null,
    val state: String = "",
    val exception: String? = null,
    val placeInQueue: Int? = null,
    val percentComplete: Double? = null,
)
