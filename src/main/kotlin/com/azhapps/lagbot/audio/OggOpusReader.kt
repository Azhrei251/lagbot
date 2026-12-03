package com.azhapps.lagbot.audio

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Minimal Ogg demuxer that yields the raw Opus packets from an Ogg/Opus stream.
 * The first two packets (OpusHead, OpusTags) are skipped. CRCs are not verified because the
 * data comes straight from a local ffmpeg pipe.
 */
class OggOpusReader(input: InputStream) {
    private val din = DataInputStream(BufferedInputStream(input, 64 * 1024))
    private val pending = ArrayDeque<ByteArray>()
    private val partial = ByteArrayOutputStream()
    private var packetIndex = 0

    /** Returns the next Opus packet, or null at end of stream. Blocks while waiting for data. */
    fun nextPacket(): ByteArray? {
        while (pending.isEmpty()) {
            if (!readPage()) return null
        }
        return pending.removeFirst()
    }

    private fun readPage(): Boolean {
        try {
            val header = ByteArray(27)
            if (!readFullyOrEof(header)) return false
            if (header[0] != 'O'.code.toByte() || header[1] != 'g'.code.toByte() ||
                header[2] != 'g'.code.toByte() || header[3] != 'S'.code.toByte()
            ) {
                throw IOException("Not an Ogg stream (missing capture pattern)")
            }
            val segmentCount = header[26].toInt() and 0xFF
            val lacing = ByteArray(segmentCount)
            din.readFully(lacing)
            for (lace in lacing) {
                val length = lace.toInt() and 0xFF
                if (length > 0) {
                    val chunk = ByteArray(length)
                    din.readFully(chunk)
                    partial.write(chunk)
                }
                // A lacing value below 255 terminates the packet (255 means it continues).
                if (length < 255) {
                    val packet = partial.toByteArray()
                    partial.reset()
                    if (packetIndex++ >= 2 && packet.isNotEmpty()) pending.addLast(packet)
                }
            }
            return true
        } catch (_: EOFException) {
            return false
        }
    }

    private fun readFullyOrEof(buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val n = din.read(buffer, offset, buffer.size - offset)
            if (n < 0) {
                if (offset == 0) return false
                throw EOFException()
            }
            offset += n
        }
        return true
    }
}
