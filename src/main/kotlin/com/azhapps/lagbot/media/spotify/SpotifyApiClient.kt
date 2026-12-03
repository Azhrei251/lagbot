package com.azhapps.lagbot.media.spotify

import com.azhapps.lagbot.config.SpotifyConfig
import com.azhapps.lagbot.media.LookupException
import com.azhapps.lagbot.media.SpotifyClient
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

const val SPOTIFY_API_BASE_URL = "https://api.spotify.com/v1/"
const val SPOTIFY_AUTH_BASE_URL = "https://accounts.spotify.com/"

/** Tokens are treated as expired this long before Spotify says they are. */
private val EXPIRY_OFFSET = 60.seconds

private val log = KotlinLogging.logger {}

private val SPOTIFY_ID = Regex("[A-Za-z0-9]+")

class SpotifyApiClient(
    private val http: HttpClient,
    private val authHttp: HttpClient,
    private val spotifyConfig: SpotifyConfig,
) : SpotifyClient {

    /** Guards token refreshes so concurrent callers share one request instead of each fetching their own. */
    private val tokenMutex = Mutex()

    /** One immutable object, so readers can never see a token paired with another token's expiry. */
    @Volatile
    private var cachedToken: CachedToken? = null

    /**
     * Returns a YouTube search term for every track behind a Spotify link, or an empty list if the link is not a
     * track, album or playlist link. Throws [LookupException] (with a user-presentable message) if Spotify
     * cannot be reached, rejects the request, or the item does not exist.
     */
    override suspend fun parseSpotifyLink(url: String): List<String> {
        val link = parseLink(url) ?: return emptyList()
        return when (link.type) {
            LinkType.TRACK -> listOf(fetch<SpotifyTrack>("tracks/${link.id}", "track").getSearchTerm())
            LinkType.ALBUM ->
                fetch<SpotifyAlbum>("albums/${link.id}", "album").tracks.items.map { it.getSearchTerm() }
            LinkType.PLAYLIST ->
                fetch<SpotifyPlaylist>("playlists/${link.id}", "playlist").tracks.items
                    .mapNotNull { it.track?.getSearchTerm() }
        }
    }

    private fun parseLink(url: String): SpotifyLink? {
        val id = url.substringAfterLast('/').substringBefore('?')
        if (!SPOTIFY_ID.matches(id)) return null
        val type = when {
            url.contains("track") -> LinkType.TRACK
            url.contains("album") -> LinkType.ALBUM
            url.contains("playlist") -> LinkType.PLAYLIST
            else -> return null
        }
        return SpotifyLink(type, id)
    }

    // ---- API requests ---------------------------------------------------------------------------------

    private suspend inline fun <reified T> fetch(path: String, what: String): T {
        var token = accessToken()
        var response = send("couldn't reach Spotify") {
            http.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
        }

        // A 401 means the token we hold was revoked or expired early: get a new one and try once more.
        if (response.status == HttpStatusCode.Unauthorized) {
            invalidateToken(token)
            token = accessToken()
            response = send("couldn't reach Spotify") {
                http.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
            }
        }

        if (!response.status.isSuccess()) {
            log.warn { "Spotify GET $path failed: HTTP ${response.status.value}" }
            throw response.toLookupException(what)
        }
        return response.parse("response for that $what")
    }

    // ---- authentication ---------------------------------------------------------------------------------

    private suspend fun accessToken(): String {
        cachedToken?.takeIf { it.isValid() }?.let { return it.value } // fast path, no lock
        return tokenMutex.withLock {
            // Someone else may have refreshed while we waited for the lock.
            cachedToken?.takeIf { it.isValid() }?.value ?: requestToken().also { cachedToken = it }.value
        }
    }

    private suspend fun invalidateToken(rejected: String) {
        tokenMutex.withLock {
            if (cachedToken?.value == rejected) cachedToken = null
        }
    }

    private suspend fun requestToken(): CachedToken {
        val response = send("couldn't reach Spotify to sign in") {
            authHttp.post("api/token") {
                header(HttpHeaders.Authorization, spotifyConfig.basicAuthValue())
                setBody(FormDataContent(parameters { append("grant_type", "client_credentials") }))
            }
        }
        if (!response.status.isSuccess()) {
            log.warn { "Spotify token request failed: HTTP ${response.status.value}" }
            throw when (response.status) {
                HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized ->
                    LookupException("Spotify rejected the bot's credentials (check the client id and secret)")
                else -> LookupException("Spotify sign-in failed (HTTP ${response.status.value})")
            }
        }
        val token = response.parse<AuthToken>("sign-in response")
        if (token.accessToken.isBlank()) throw LookupException("Spotify didn't return an access token")
        return CachedToken(
            value = token.accessToken,
            expiresAt = TimeSource.Monotonic.markNow() + token.expiresIn.seconds - EXPIRY_OFFSET,
        )
    }

    private fun SpotifyConfig.basicAuthValue(): String =
        "Basic " + Base64.getEncoder().encodeToString("$clientId:$clientSecret".toByteArray())
}

// ---- helpers ------------------------------------------------------------------------------------------------

/**
 * Runs a request and always yields the response, whatever the client's `expectSuccess` setting is: an HTTP error
 * status is returned for the caller to interpret, and any other failure (DNS, timeout, refused connection)
 * becomes a [LookupException] with [unreachable] as its message.
 */
private inline fun send(unreachable: String, block: () -> HttpResponse): HttpResponse =
    try {
        block()
    } catch (e: ResponseException) {
        e.response
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn(e) { "Spotify request failed: ${e.message}" }
        throw LookupException(unreachable)
    }

private suspend inline fun <reified T> HttpResponse.parse(what: String): T =
    try {
        body<T>()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn(e) { "Could not read Spotify $what: ${e.message}" }
        throw LookupException("Spotify sent a $what I couldn't read")
    }

private fun HttpResponse.toLookupException(what: String): LookupException = when (status) {
    HttpStatusCode.NotFound ->
        LookupException("that Spotify $what wasn't found (it may be private, deleted or Spotify-curated)")
    HttpStatusCode.Forbidden -> LookupException("Spotify won't let me read that $what")
    HttpStatusCode.Unauthorized -> LookupException("Spotify rejected the bot's access token")
    HttpStatusCode.TooManyRequests -> {
        val wait = headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.let { ", try again in ${it}s" }.orEmpty()
        LookupException("Spotify is rate limiting me$wait")
    }
    else -> LookupException("Spotify returned an error (HTTP ${status.value}; Description ${status.description})")
}

private enum class LinkType { TRACK, ALBUM, PLAYLIST }

private data class SpotifyLink(val type: LinkType, val id: String)

private class CachedToken(val value: String, private val expiresAt: TimeMark) {
    fun isValid(): Boolean = expiresAt.hasNotPassedNow()
}

// ---- Spotify wire models --------------------------------------------------------------------------------

@Serializable
private data class AuthToken(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("expires_in") val expiresIn: Long = 0L,
)

@Serializable
data class SpotifyPlaylist(
    val name: String = "",
    val tracks: PlaylistTracks,
)

@Serializable
data class PlaylistTracks(val items: List<PlaylistTrackItem> = emptyList())

/** [track] is null for items Spotify can no longer serve (removed or unavailable). */
@Serializable
data class PlaylistTrackItem(val track: SpotifyTrack? = null)

@Serializable
data class SpotifyTrack(
    val name: String,
    val artists: List<SpotifyArtist> = emptyList(),
) {
    fun getSearchTerm(): String = listOfNotNull(artists.firstOrNull()?.name, name, "lyric").joinToString(" ")
}

@Serializable
data class SpotifyArtist(
    val name: String,
)

@Serializable
data class SpotifyAlbum(
    val name: String = "",
    val artists: List<SpotifyArtist> = emptyList(),
    @SerialName("total_tracks") val totalTracks: Int = 0,
    val tracks: AlbumTracks,
)

@Serializable
data class AlbumTracks(val items: List<SpotifyTrack> = emptyList())
