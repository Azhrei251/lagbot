package com.azhapps.lagbot.media

import com.azhapps.lagbot.model.Track
import java.nio.file.Path

/** Looks up tracks on YouTube (or anything yt-dlp understands) and describes how to stream them. */
interface YoutubeClient {
    /** [input] is a URL or free-text search words. Throws [LookupException] with a user-presentable message. */
    suspend fun lookup(input: String, requestedBy: String): Track

    /** Command line that writes the track's best audio stream to stdout. */
    fun streamCommand(track: Track): List<String>
}

class LookupException(message: String) : RuntimeException(message)

/** The on-disk library of tracks we already have locally. */
interface LocalLibrary {
    fun find(track: Track): Path?

    /** Moves/copies [file] into the library and returns its new location. */
    fun import(track: Track, file: Path): Path
}

/** Gets a track onto local disk from somewhere other than YouTube (currently: Soulseek via slskd). */
interface TrackFetcher {
    /** Returns the path of the imported file, or null if the track could not be obtained. */
    suspend fun fetch(track: Track): Path?
}

/** Something that can refresh an external tool (yt-dlp) while the bot is running. */
interface ToolUpdater {
    /** Returns true only if the tool actually changed version, i.e. a retry is worthwhile. */
    suspend fun updateNow(reason: String): Boolean
}
