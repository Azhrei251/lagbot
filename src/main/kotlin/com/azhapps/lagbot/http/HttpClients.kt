package com.azhapps.lagbot.http

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.prepareGet
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

val appJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
}

/** The only place that knows which Ktor engine is used. */
fun createJsonClient(baseUrl: String, apiKey: String? = null): HttpClient = HttpClient(CIO) {
    expectSuccess = true
    install(ContentNegotiation) { json(appJson) }
    install(HttpTimeout) {
        requestTimeoutMillis = 30_000
        connectTimeoutMillis = 10_000
    }
    defaultRequest {
        url(baseUrl.trimEnd('/') + "/")
        if (apiKey != null) header("X-API-Key", apiKey)
    }
}

/** Abstraction over "download this URL to that file" so the yt-dlp updater is not tied to Ktor. */
interface FileDownloader {
    suspend fun download(url: String, target: Path)
}

class KtorFileDownloader : FileDownloader {
    private val client = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = 1_800_000 // large downloads (ffmpeg) on slow links
            socketTimeoutMillis = 60_000
            connectTimeoutMillis = 15_000
        }
    }

    override suspend fun download(url: String, target: Path) {
        val dir = target.toAbsolutePath().parent
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, "download-", ".tmp")
        try {
            client.prepareGet(url).execute { response ->
                if (!response.status.isSuccess()) error("Download of $url failed: HTTP ${response.status}")
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(64 * 1024)
                withContext(Dispatchers.IO) {
                    Files.newOutputStream(tmp).use { out ->
                        while (true) {
                            val read = channel.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            if (read > 0) out.write(buffer, 0, read)
                        }
                    }
                }
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
