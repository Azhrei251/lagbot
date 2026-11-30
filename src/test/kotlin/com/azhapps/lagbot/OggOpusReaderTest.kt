package com.azhapps.lagbot

import com.azhapps.lagbot.audio.OggOpusReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OggOpusReaderTest {

    /** Builds one Ogg page from raw lacing values and payload (CRC is left zero; the reader ignores it). */
    private fun page(lacing: List<Int>, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray())
        out.write(0) // version
        out.write(0) // header type
        out.write(ByteArray(8)) // granule position
        out.write(ByteArray(4)) // serial
        out.write(ByteArray(4)) // sequence
        out.write(ByteArray(4)) // crc
        out.write(lacing.size)
        lacing.forEach { out.write(it) }
        out.write(payload)
        return out.toByteArray()
    }

    private fun bytes(length: Int, fill: Int) = ByteArray(length) { fill.toByte() }

    @Test
    fun `skips header packets and returns audio packets`() {
        val head = bytes(19, 1)
        val tags = bytes(10, 2)
        val a = bytes(300, 3) // needs lacing 255 + 45
        val b = bytes(10, 4)
        val stream = page(listOf(19, 10), head + tags) +
            page(listOf(255, 45, 10), a + b)

        val reader = OggOpusReader(ByteArrayInputStream(stream))
        assertContentEquals(a, reader.nextPacket())
        assertContentEquals(b, reader.nextPacket())
        assertNull(reader.nextPacket())
    }

    @Test
    fun `reassembles a packet that continues on the next page`() {
        val head = bytes(19, 1)
        val tags = bytes(10, 2)
        val big = bytes(300, 7)
        val stream = page(listOf(19, 10), head + tags) +
            page(listOf(255), big.copyOfRange(0, 255)) +
            page(listOf(45), big.copyOfRange(255, 300))

        val reader = OggOpusReader(ByteArrayInputStream(stream))
        assertContentEquals(big, reader.nextPacket())
        assertNull(reader.nextPacket())
    }

    @Test
    fun `empty stream yields no packets`() {
        assertNull(OggOpusReader(ByteArrayInputStream(ByteArray(0))).nextPacket())
    }

    @Test
    fun `packet whose length is a multiple of 255 is terminated by a zero lace`() {
        val head = bytes(19, 1)
        val tags = bytes(10, 2)
        val exact = bytes(255, 9)
        val stream = page(listOf(19, 10), head + tags) + page(listOf(255, 0), exact)

        val reader = OggOpusReader(ByteArrayInputStream(stream))
        assertEquals(255, reader.nextPacket()?.size)
        assertNull(reader.nextPacket())
    }
}
