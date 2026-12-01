package com.azhapps.lagbot.audio

import com.azhapps.lagbot.model.Track
import java.nio.file.Path

/** Turns a local file or a remote track into a stream of Opus frames. */
interface AudioPipeline {
    fun openFile(path: Path): OpusFrameSource

    fun openStream(track: Track): OpusFrameSource
}

/**
 * ffmpeg-based pipeline. Local files are transcoded directly; remote tracks are piped from the
 * downloader command (yt-dlp) into ffmpeg: `yt-dlp ... -o - | ffmpeg -i pipe:0 ... -f ogg pipe:1`.
 */
class FfmpegAudioPipeline(
    private val bitrateKbps: Int,
    /** The ffmpeg executable; a function so it can be resolved (or downloaded) after construction. */
    private val ffmpegPath: () -> String,
    private val streamCommand: (Track) -> List<String>,
) : AudioPipeline {

    override fun openFile(path: Path): OpusFrameSource {
        val process = ProcessBuilder(ffmpegArgs(path.toAbsolutePath().toString()))
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        process.outputStream.close()
        return ProcessOpusSource(listOf(process), path.fileName.toString().take(24))
    }

    override fun openStream(track: Track): OpusFrameSource {
        val download = ProcessBuilder(streamCommand(track))
            .redirectError(ProcessBuilder.Redirect.INHERIT)
        val ffmpeg = ProcessBuilder(ffmpegArgs("pipe:0"))
            .redirectError(ProcessBuilder.Redirect.INHERIT)
        val processes = ProcessBuilder.startPipeline(listOf(download, ffmpeg))
        processes.first().outputStream.close()
        return ProcessOpusSource(processes, track.id)
    }

    private fun ffmpegArgs(input: String): List<String> = listOf(
        ffmpegPath(),
        "-hide_banner", "-loglevel", "error", "-nostdin",
        "-i", input,
        "-vn", "-map", "0:a:0",
        "-c:a", "libopus",
        "-b:a", "${bitrateKbps}k",
        "-ar", "48000", "-ac", "2",
        "-frame_duration", "20",
        "-application", "audio",
        "-page_duration", "20000",
        "-f", "ogg",
        "pipe:1",
    )
}
