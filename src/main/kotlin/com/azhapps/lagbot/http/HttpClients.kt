package com.azhapps.lagbot.http

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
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
fun createJsonClient(baseUrl: String, apiKey: String?): HttpClient = HttpClient(CIO) {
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
            requestTimeoutMillis = 300_000
            connectTimeoutMillis = 15_000
        }
    }

    override suspend fun download(url: String, target: Path) {
        val response: HttpResponse = client.get(url)
        if (!response.status.isSuccess()) error("Download of $url failed: HTTP ${response.status}")
        val bytes = response.bodyAsBytes()
        withContext(Dispatchers.IO) {
            Files.createDirectories(target.toAbsolutePath().parent)
            val tmp = Files.createTempFile(target.toAbsolutePath().parent, "download-", ".tmp")
            Files.write(tmp, bytes)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
