package com.azhapps.lagbot.player

import com.azhapps.lagbot.discord.EmbedSpec
import com.azhapps.lagbot.discord.MessageSender
import com.azhapps.lagbot.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun track(
    title: String = "Never Gonna Give You Up",
    requestedBy: String = "Alice",
    duration: Long? = 213,
    url: String = "https://youtu.be/x",
) = Track(
    id = "x",
    title = title,
    uploader = "RickAstleyVEVO",
    artist = "Rick Astley",
    trackName = null,
    durationSeconds = duration,
    url = url,
    requestedBy = requestedBy,
    thumbnailUrl = "https://img.example/x.jpg",
)

private fun state(
    phase: PanelPhase = PanelPhase.IDLE,
    current: Track? = null,
    source: String? = null,
    status: String? = null,
    elapsed: Long? = null,
    upcoming: List<Track> = emptyList(),
    loop: Boolean = false,
    activity: List<String> = emptyList(),
    note: String? = null,
) = PanelState(phase, current, source, status, elapsed, upcoming, loop, activity, note)

class PanelRendererTest {

    @Test
    fun `idle panel explains how to queue something`() {
        val embed = PanelRenderer.render(state())

        assertEquals("💤 Nothing playing", embed.title)
        assertTrue("/play" in embed.description.orEmpty())
        assertNull(embed.thumbnailUrl)
        assertTrue(embed.fields.isEmpty())
        assertEquals("Loop: off", embed.footer)
    }

    @Test
    fun `preparing panel shows the current step but no source`() {
        val embed = PanelRenderer.render(
            state(PanelPhase.PREPARING, track(), status = "⬇️ Downloading “x.flac” from peer — 45%"),
        )

        assertEquals("⏳ Getting ready", embed.title)
        assertEquals("⬇️ Downloading “x.flac” from peer — 45%", embed.fields.single { it.name == "Status" }.value)
        assertTrue(embed.fields.none { it.name == "Source" })
    }

    @Test
    fun `playing panel shows the track, requester, source and thumbnail`() {
        val embed = PanelRenderer.render(
            state(PanelPhase.PLAYING, track(), source = "📚 Local library", elapsed = 30),
        )

        val description = embed.description.orEmpty()
        assertEquals("🎶 Now playing", embed.title)
        assertTrue("[Never Gonna Give You Up](https://youtu.be/x)" in description, description)
        assertTrue("by Rick Astley" in description, description)
        assertTrue("3:33" in description, description)
        assertTrue("requested by Alice" in description, description)
        assertEquals("📚 Local library", embed.fields.single { it.name == "Source" }.value)
        assertEquals("https://img.example/x.jpg", embed.thumbnailUrl)
    }

    @Test
    fun `progress bar fills in proportion to the elapsed time`() {
        val embed = PanelRenderer.render(
            state(PanelPhase.PLAYING, track(duration = 212), source = "s", elapsed = 106),
        )

        assertTrue("▰▰▰▰▰▰▰▱▱▱▱▱▱▱  1:46 / 3:32" in embed.description.orEmpty(), embed.description)
    }

    @Test
    fun `up next shows five tracks and counts the rest`() {
        val upcoming = (1..8).map { track(title = "Song $it", duration = 200) }
        val embed = PanelRenderer.render(state(PanelPhase.PLAYING, track(), upcoming = upcoming, loop = true))

        val field = embed.fields.single { it.name.startsWith("Up next") }
        assertEquals("Up next (8)", field.name)
        assertEquals(6, field.value.lines().size) // five tracks plus the "and N more" line
        assertTrue(field.value.lines().last().contains("and 3 more"), field.value)
        assertEquals("Loop: on · 8 queued · 26:40 of music", embed.footer)
    }

    @Test
    fun `activity is listed as given`() {
        val embed = PanelRenderer.render(state(activity = listOf("one", "two")))

        assertEquals("one\ntwo", embed.fields.single { it.name == "Activity" }.value)
    }

    @Test
    fun `markdown in titles is escaped and parentheses in urls cannot break the link`() {
        val embed = PanelRenderer.render(
            state(
                PanelPhase.PLAYING,
                track(title = "Song *with* _marks_", url = "https://example.com/a(b)c"),
                source = "s",
                elapsed = 0,
            ),
        )

        val description = embed.description.orEmpty()
        assertTrue("Song \\*with\\* \\_marks\\_" in description, description)
        assertTrue("https://example.com/a%28b%29c" in description, description)
    }

    @Test
    fun `fields and description stay within Discord's limits`() {
        val long = "x".repeat(500)
        val embed = PanelRenderer.render(
            state(
                PanelPhase.PLAYING,
                track(title = long),
                source = long,
                upcoming = (1..300).map { track(title = long, requestedBy = long) },
                activity = List(5) { long },
                note = long,
            ),
        )

        assertTrue(embed.fields.all { it.value.length <= 1024 }, "a field value was too long")
        assertTrue(embed.description.orEmpty().length <= 4096)
    }
}

class PanelPublisherTest {

    private class FakeMessages : MessageSender {
        val sent = CopyOnWriteArrayList<Pair<Long, EmbedSpec>>()
        val edits = CopyOnWriteArrayList<Triple<Long, Long, EmbedSpec>>()
        val deleted = CopyOnWriteArrayList<Pair<Long, Long>>()
        private val nextId = AtomicLong(100)

        @Volatile
        var editsSucceed = true

        /** What the fake reports as the number of messages posted after the panel; null means "can't read history". */
        @Volatile
        var messagesAfter: Int? = 0

        override suspend fun send(channelId: Long, text: String) = Unit

        override suspend fun sendEmbed(channelId: Long, embed: EmbedSpec): Long {
            sent += channelId to embed
            return nextId.getAndIncrement()
        }

        override suspend fun editEmbed(channelId: Long, messageId: Long, embed: EmbedSpec): Boolean {
            if (!editsSucceed) return false
            edits += Triple(channelId, messageId, embed)
            return true
        }

        override suspend fun deleteMessage(channelId: Long, messageId: Long) {
            deleted += channelId to messageId
        }

        override suspend fun countMessagesAfter(channelId: Long, messageId: Long, limit: Int): Int? = messagesAfter
    }

    private class Harness(
        bump: BumpPolicy = BumpPolicy.DISABLED,
        phase: PanelPhase = PanelPhase.IDLE,
    ) {
        val messages = FakeMessages()
        val channel = AtomicLong(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val phaseRef = AtomicReference(phase)
        val publisher = PanelPublisher(
            scope = scope,
            messages = messages,
            channelId = { channel.get() },
            state = { state(phase = phaseRef.get()) },
            bump = bump,
            editInterval = 50.milliseconds,
        )

        fun close() {
            publisher.close()
            scope.cancel()
        }
    }

    private suspend fun waitUntil(condition: () -> Boolean) {
        withTimeout(3_000) { while (!condition()) delay(10) }
    }

    @Test
    fun `the first request posts the panel and later requests edit it`() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.publisher.request()
            waitUntil { h.messages.sent.size == 1 }
            h.publisher.request()
            waitUntil { h.messages.edits.size == 1 }

            assertEquals(1, h.messages.sent.size)
            assertEquals(100L, h.messages.edits.single().second)
        } finally {
            h.close()
        }
    }

    @Test
    fun `a burst of requests becomes only a few updates`() = runBlocking<Unit> {
        val h = Harness()
        try {
            repeat(50) { h.publisher.request() }
            delay(400)

            val updates = h.messages.sent.size + h.messages.edits.size
            assertNotNull(h.messages.sent.firstOrNull())
            assertTrue(updates in 1..4, "expected a handful of updates, got $updates")
        } finally {
            h.close()
        }
    }

    @Test
    fun `changing channel deletes the old panel and posts a new one`() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.publisher.request()
            waitUntil { h.messages.sent.size == 1 }

            h.channel.set(2)
            h.publisher.request()
            waitUntil { h.messages.sent.size == 2 }

            assertEquals(listOf(1L to 100L), h.messages.deleted.toList())
            assertEquals(2L, h.messages.sent.last().first)
        } finally {
            h.close()
        }
    }

    @Test
    fun `a panel that can no longer be edited is posted again`() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.publisher.request()
            waitUntil { h.messages.sent.size == 1 }

            h.messages.editsSucceed = false // for example, a user deleted the message
            h.publisher.request()
            waitUntil { h.messages.sent.size == 2 }

            assertEquals(listOf(1L to 100L), h.messages.deleted.toList())
        } finally {
            h.close()
        }
    }

    @Test
    fun `nothing is posted until a channel is known`() = runBlocking<Unit> {
        val h = Harness()
        try {
            val noChannel = PanelPublisher(h.scope, h.messages, { null }, { state() }, editInterval = 50.milliseconds)
            noChannel.request()
            delay(200)

            assertTrue(h.messages.sent.isEmpty())
            noChannel.close()
        } finally {
            h.close()
        }
    }

    // ---- bumping a buried panel -----------------------------------------------------------------------

    private fun bumpPolicy(after: Int = 5, minInterval: Duration = 100.milliseconds) =
        BumpPolicy(afterMessages = after, minInterval = minInterval, checkInterval = 50.milliseconds)

    @Test
    fun `a buried panel is deleted and reposted while the bot is active`() = runBlocking<Unit> {
        val h = Harness(bumpPolicy(), PanelPhase.PLAYING)
        try {
            h.messages.messagesAfter = 7
            h.publisher.request()
            waitUntil { h.messages.sent.size >= 2 }

            assertEquals(1L to 100L, h.messages.deleted.first())
        } finally {
            h.close()
        }
    }

    @Test
    fun `a panel with few messages below it is left alone`() = runBlocking<Unit> {
        val h = Harness(bumpPolicy(after = 5), PanelPhase.PLAYING)
        try {
            h.messages.messagesAfter = 2
            h.publisher.request()
            delay(400)

            assertEquals(1, h.messages.sent.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun `an idle bot never bumps the panel`() = runBlocking<Unit> {
        val h = Harness(bumpPolicy(), PanelPhase.IDLE)
        try {
            h.messages.messagesAfter = 50
            h.publisher.request()
            delay(400)

            assertEquals(1, h.messages.sent.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun `bumps are spaced by the minimum interval`() = runBlocking<Unit> {
        val h = Harness(bumpPolicy(minInterval = 10.seconds), PanelPhase.PLAYING)
        try {
            h.messages.messagesAfter = 50
            h.publisher.request()
            delay(400)

            assertEquals(1, h.messages.sent.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun `bumping can be switched off`() = runBlocking<Unit> {
        val h = Harness(bumpPolicy(after = 0), PanelPhase.PLAYING)
        try {
            h.messages.messagesAfter = 50
            h.publisher.request()
            delay(400)

            assertEquals(1, h.messages.sent.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun `unreadable channel history means no bump and no failure`() = runBlocking<Unit> {
        val h = Harness(bumpPolicy(), PanelPhase.PLAYING)
        try {
            h.messages.messagesAfter = null
            h.publisher.request()
            delay(400)

            assertEquals(1, h.messages.sent.size)
            assertTrue(h.messages.deleted.isEmpty())
        } finally {
            h.close()
        }
    }
}
