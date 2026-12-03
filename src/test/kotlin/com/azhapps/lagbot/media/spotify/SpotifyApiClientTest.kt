package com.azhapps.lagbot.media.spotify

import com.azhapps.lagbot.config.SpotifyConfig
import com.azhapps.lagbot.http.appJson
import com.azhapps.lagbot.media.LookupException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val ID = "4PTG3Z6ehGkBFwjybzWkR8"
private const val TRACK_URL = "https://open.spotify.com/track/$ID"
private const val TRACK_PATH = "/v1/tracks/$ID"

class SpotifyApiClientTest {

    // ---- token handling -------------------------------------------------------------------------------

    @Test
    fun `requests an access token with the client credentials grant`() = runBlocking<Unit> {
        val spotify = FakeSpotify(mapOf(TRACK_PATH to trackJson("Song", "Artist")))

        spotify.client.parseSpotifyLink(TRACK_URL)

        val request = spotify.authEngine.requestHistory.single()
        assertEquals(HttpMethod.Post, request.method)
        assertEquals("/api/token", request.url.encodedPath)
        assertEquals(
            "Basic " + Base64.getEncoder().encodeToString("client-id:client-secret".toByteArray()),
            request.headers[HttpHeaders.Authorization],
        )
        assertEquals("grant_type=client_credentials", request.bodyText())
    }

    @Test
    fun `sends the access token as a bearer token on api requests`() = runBlocking<Unit> {
        val spotify = FakeSpotify(mapOf(TRACK_PATH to trackJson("Song", "Artist")))

        spotify.client.parseSpotifyLink(TRACK_URL)

        assertEquals("Bearer token-1", spotify.apiEngine.requestHistory.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun `reuses a token that has not expired`() = runBlocking<Unit> {
        val spotify = FakeSpotify(mapOf(TRACK_PATH to trackJson("Song", "Artist")), tokenLifetimeSeconds = 3600)

        spotify.client.parseSpotifyLink(TRACK_URL)
        spotify.client.parseSpotifyLink(TRACK_URL)

        assertEquals(1, spotify.authEngine.requestHistory.size)
    }

    @Test
    fun `fetches a new token once the old one is about to expire`() = runBlocking<Unit> {
        // The client refreshes 60 seconds early, so a 1 second token counts as expired straight away.
        val spotify = FakeSpotify(mapOf(TRACK_PATH to trackJson("Song", "Artist")), tokenLifetimeSeconds = 1)

        spotify.client.parseSpotifyLink(TRACK_URL)
        spotify.client.parseSpotifyLink(TRACK_URL)

        assertEquals(2, spotify.authEngine.requestHistory.size)
        assertEquals("Bearer token-2", spotify.apiEngine.requestHistory.last().headers[HttpHeaders.Authorization])
    }

    @Test
    fun `concurrent callers share a single token request`() = runBlocking<Unit> {
        // The delay keeps the first token request in flight while the other callers arrive.
        val spotify = FakeSpotify(mapOf(TRACK_PATH to trackJson("Song", "Artist")), tokenDelayMillis = 100)

        val results = (1..20).map {
            async(Dispatchers.Default) { spotify.client.parseSpotifyLink(TRACK_URL) }
        }.awaitAll()

        assertEquals(1, spotify.authEngine.requestHistory.size)
        assertTrue(results.all { it == listOf("Artist Song lyric") })
    }

    @Test
    fun `a rejected token is replaced and the request retried once`() = runBlocking<Unit> {
        val calls = AtomicInteger(0)
        val spotify = FakeSpotify(
            apiHandler = {
                if (calls.incrementAndGet() == 1) respondError(HttpStatusCode.Unauthorized)
                else respondJson(trackJson("Song", "Artist"))
            },
        )

        val terms = spotify.client.parseSpotifyLink(TRACK_URL)

        assertEquals(listOf("Artist Song lyric"), terms)
        assertEquals(2, spotify.authEngine.requestHistory.size)
        assertEquals(
            listOf("Bearer token-1", "Bearer token-2"),
            spotify.apiEngine.requestHistory.map { it.headers[HttpHeaders.Authorization] },
        )
    }

    @Test
    fun `gives up when a fresh token is rejected too`() = runBlocking<Unit> {
        val spotify = FakeSpotify(apiHandler = { respondError(HttpStatusCode.Unauthorized) })

        assertFailsWith<LookupException> { spotify.client.parseSpotifyLink(TRACK_URL) }

        assertEquals(2, spotify.apiEngine.requestHistory.size) // exactly one retry, no loop
    }

    // ---- link parsing ---------------------------------------------------------------------------------

    @Test
    fun `track link returns a search term with artist and title`() = runBlocking<Unit> {
        val spotify = FakeSpotify(mapOf(TRACK_PATH to trackJson("Never Gonna Give You Up", "Rick Astley")))

        // The share link carries a tracking query string that must not end up in the lookup id.
        val terms = spotify.client.parseSpotifyLink("$TRACK_URL?si=abc123")

        assertEquals(listOf("Rick Astley Never Gonna Give You Up lyric"), terms)
        assertEquals(TRACK_PATH, spotify.apiEngine.requestHistory.single().url.encodedPath)
    }

    @Test
    fun `album link returns one search term per track`() = runBlocking<Unit> {
        val album = albumJson(
            trackJson("First Song", "Rick Astley"),
            trackJson("Second Song", "Rick Astley"),
        )
        val spotify = FakeSpotify(mapOf("/v1/albums/$ID" to album))

        val terms = spotify.client.parseSpotifyLink("https://open.spotify.com/album/$ID")

        assertEquals(listOf("Rick Astley First Song lyric", "Rick Astley Second Song lyric"), terms)
    }

    @Test
    fun `playlist link returns one search term per track`() = runBlocking<Unit> {
        val playlist = playlistJson(
            playlistItem(trackJson("Song A", "Artist A")),
            playlistItem(trackJson("Song B", "Artist B")),
        )
        val spotify = FakeSpotify(mapOf("/v1/playlists/$ID" to playlist))

        val terms = spotify.client.parseSpotifyLink("https://open.spotify.com/playlist/$ID?si=xyz")

        assertEquals(listOf("Artist A Song A lyric", "Artist B Song B lyric"), terms)
    }

    @Test
    fun `playlist entries without a track are skipped`() = runBlocking<Unit> {
        // Spotify returns "track": null for removed or unavailable items.
        val playlist = playlistJson(
            playlistItem(null),
            playlistItem(trackJson("Song B", "Artist B")),
        )
        val spotify = FakeSpotify(mapOf("/v1/playlists/$ID" to playlist))

        val terms = spotify.client.parseSpotifyLink("https://open.spotify.com/playlist/$ID")

        assertEquals(listOf("Artist B Song B lyric"), terms)
    }

    @Test
    fun `a track without artists does not produce the word null`() = runBlocking<Unit> {
        val album = albumJson(trackJson("Lonely Song"))
        val spotify = FakeSpotify(mapOf("/v1/albums/$ID" to album))

        val term = spotify.client.parseSpotifyLink("https://open.spotify.com/album/$ID").single()

        assertTrue("Lonely Song" in term, "term was '$term'")
        assertTrue("null" !in term, "term was '$term'")
    }

    @Test
    fun `unsupported spotify links return nothing and make no requests`() = runBlocking<Unit> {
        val spotify = FakeSpotify()

        val terms = spotify.client.parseSpotifyLink("https://open.spotify.com/artist/$ID")

        assertTrue(terms.isEmpty())
        assertTrue(spotify.authEngine.requestHistory.isEmpty())
        assertTrue(spotify.apiEngine.requestHistory.isEmpty())
    }

    @Test
    fun `a link without a usable id returns nothing and makes no requests`() = runBlocking<Unit> {
        val spotify = FakeSpotify()

        assertTrue(spotify.client.parseSpotifyLink("https://open.spotify.com/track/").isEmpty())
        assertTrue(spotify.client.parseSpotifyLink("https://open.spotify.com/track/..").isEmpty())
        assertTrue(spotify.authEngine.requestHistory.isEmpty())
        assertTrue(spotify.apiEngine.requestHistory.isEmpty())
    }

    // ---- error handling -------------------------------------------------------------------------------

    @Test
    fun `a missing item gives a not found error`() = runBlocking<Unit> {
        val spotify = FakeSpotify() // no bodies registered: every api path answers 404

        val e = assertFailsWith<LookupException> { spotify.client.parseSpotifyLink(TRACK_URL) }

        assertTrue("wasn't found" in e.message.orEmpty(), "message was '${e.message}'")
    }

    @Test
    fun `rate limiting reports how long to wait`() = runBlocking<Unit> {
        val spotify = FakeSpotify(
            apiHandler = {
                respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "30"))
            },
        )

        val e = assertFailsWith<LookupException> { spotify.client.parseSpotifyLink(TRACK_URL) }

        assertTrue("rate limiting" in e.message.orEmpty() && "30" in e.message.orEmpty(), "message was '${e.message}'")
    }

    @Test
    fun `rejected credentials are reported clearly`() = runBlocking<Unit> {
        val spotify = FakeSpotify(tokenStatus = HttpStatusCode.Unauthorized)

        val e = assertFailsWith<LookupException> { spotify.client.parseSpotifyLink(TRACK_URL) }

        assertTrue("credentials" in e.message.orEmpty(), "message was '${e.message}'")
        assertTrue(spotify.apiEngine.requestHistory.isEmpty())
    }

    @Test
    fun `a network failure becomes a lookup error`() = runBlocking<Unit> {
        val spotify = FakeSpotify(apiHandler = { throw IOException("connection refused") })

        val e = assertFailsWith<LookupException> { spotify.client.parseSpotifyLink(TRACK_URL) }

        assertTrue("couldn't reach Spotify" in e.message.orEmpty(), "message was '${e.message}'")
    }

    @Test
    fun `an unreadable response becomes a lookup error`() = runBlocking<Unit> {
        val spotify = FakeSpotify(mapOf(TRACK_PATH to "this is not json"))

        val e = assertFailsWith<LookupException> { spotify.client.parseSpotifyLink(TRACK_URL) }

        assertTrue("couldn't read" in e.message.orEmpty(), "message was '${e.message}'")
    }
}

// ---- test fixtures ----------------------------------------------------------------------------------------

/** A SpotifyApiClient wired to in-memory fake Spotify servers, with every request recorded. */
private class FakeSpotify(
    apiBodies: Map<String, String> = emptyMap(),
    tokenLifetimeSeconds: Long = 3600,
    tokenDelayMillis: Long = 0,
    tokenStatus: HttpStatusCode = HttpStatusCode.OK,
    /** Overrides [apiBodies] when given, for tests that need status codes, headers or failures. */
    apiHandler: MockRequestHandler? = null,
) {
    private val tokensIssued = AtomicInteger(0)

    val authEngine = MockEngine {
        if (tokenDelayMillis > 0) delay(tokenDelayMillis)
        if (tokenStatus != HttpStatusCode.OK) return@MockEngine respondJson("""{"error":"invalid_client"}""", tokenStatus)
        val n = tokensIssued.incrementAndGet()
        respondJson("""{"access_token":"token-$n","token_type":"Bearer","expires_in":$tokenLifetimeSeconds}""")
    }

    val apiEngine = MockEngine { request ->
        when {
            apiHandler != null -> apiHandler.invoke(this, request)
            apiBodies[request.url.encodedPath] != null -> respondJson(apiBodies.getValue(request.url.encodedPath))
            else -> respondError(HttpStatusCode.NotFound)
        }
    }

    val client = SpotifyApiClient(
        http = jsonClient(apiEngine, SPOTIFY_API_BASE_URL),
        authHttp = jsonClient(authEngine, SPOTIFY_AUTH_BASE_URL),
        // Assumes SpotifyConfig(clientId, clientSecret); adjust if your constructor differs.
        spotifyConfig = SpotifyConfig(clientId = "client-id", clientSecret = "client-secret"),
    )
}

private fun jsonClient(engine: MockEngine, baseUrl: String) = HttpClient(engine) {
    install(ContentNegotiation) { json(appJson) }
    defaultRequest { url(baseUrl) }
}

private fun MockRequestHandleScope.respondJson(body: String, status: HttpStatusCode = HttpStatusCode.OK) = respond(
    content = body,
    status = status,
    headers = headersOf(HttpHeaders.ContentType, "application/json"),
)

private fun HttpRequestData.bodyText(): String =
    (body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()

// Shaped like real Spotify responses (snake_case keys, extra fields) so the models are tested against realistic JSON.

private fun artistsJson(vararg names: String) =
    names.joinToString(",", "[", "]") { """{"id":"artist-id","name":"$it","type":"artist"}""" }

private fun trackJson(name: String, vararg artists: String) =
    """{"id":"track-id","name":"$name","artists":${artistsJson(*artists)},"type":"track","duration_ms":213000}"""

private fun albumJson(vararg tracks: String) =
    """{"id":"album-id","name":"Album","artists":${artistsJson("Rick Astley")},"total_tracks":${tracks.size},""" +
        """"tracks":{"total":${tracks.size},"items":[${tracks.joinToString(",")}]}}"""

private fun playlistItem(track: String?) =
    """{"added_at":"2024-01-01T00:00:00Z","track":${track ?: "null"}}"""

private fun playlistJson(vararg items: String) =
    """{"id":"playlist-id","name":"Playlist","tracks":{"total":${items.size},"items":[${items.joinToString(",")}]}}"""
