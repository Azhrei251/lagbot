package com.azhapps.lagbot.config

import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class ConfigException(message: String) : RuntimeException(message)

/** Typed access to a flat string map (environment variables, optionally merged with a `.env` file). */
class Env(private val values: Map<String, String>) {

    fun string(key: String): String? = values[key]?.trim()?.takeIf { it.isNotEmpty() }

    fun string(key: String, default: String): String = string(key) ?: default

    fun require(key: String): String =
        string(key) ?: throw ConfigException("Missing required setting: $key")

    fun int(key: String, default: Int): Int {
        val raw = string(key) ?: return default
        return raw.toIntOrNull() ?: throw ConfigException("$key must be an integer, got '$raw'")
    }

    fun long(key: String): Long? {
        val raw = string(key) ?: return null
        return raw.toLongOrNull() ?: throw ConfigException("$key must be a number, got '$raw'")
    }

    fun double(key: String, default: Double): Double {
        val raw = string(key) ?: return default
        return raw.toDoubleOrNull() ?: throw ConfigException("$key must be a number, got '$raw'")
    }

    fun bool(key: String, default: Boolean): Boolean {
        val raw = string(key) ?: return default
        return when (raw.lowercase()) {
            "1", "true", "yes", "on" -> true
            "0", "false", "no", "off" -> false
            else -> throw ConfigException("$key must be true or false, got '$raw'")
        }
    }

    fun seconds(key: String, default: Int): Duration = int(key, default).seconds

    fun path(key: String): Path? = string(key)?.let { Path.of(it) }

    fun list(key: String, default: List<String>): List<String> =
        string(key)?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() } ?: default
}

/** Minimal `.env` parser so the bot can be started locally without exporting variables. */
object DotEnv {
    fun parse(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (rawLine in text.lines()) {
            var line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("export ")) line = line.removePrefix("export ").trim()
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim()
            var value = line.substring(idx + 1).trim()
            if (value.length >= 2 &&
                ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith('\'') && value.endsWith('\'')))
            ) {
                value = value.substring(1, value.length - 1)
            }
            result[key] = value
        }
        return result
    }

    fun load(path: Path): Map<String, String> =
        if (Files.isRegularFile(path)) parse(Files.readString(path)) else emptyMap()
}
