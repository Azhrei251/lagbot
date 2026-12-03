package com.azhapps.lagbot

/** Version string from the jar manifest (set from the Gradle project version); "dev" when run from an IDE. */
object BuildInfo {
    val version: String = BuildInfo::class.java.`package`?.implementationVersion ?: "dev"
}
