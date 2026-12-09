package com.azhapps.lagbot.model

data class Track(
    /** Stable id of the source video; used as the cache key and embedded in library file names. */
    val id: String,
    val title: String,
    val uploader: String?,
    /** Structured music metadata, when the source provides it (YouTube Music style uploads do). */
    val artist: String?,
    val trackName: String?,
    val durationSeconds: Long?,
    val url: String,
    val requestedBy: String,
    val thumbnailUrl: String? = null,
)
