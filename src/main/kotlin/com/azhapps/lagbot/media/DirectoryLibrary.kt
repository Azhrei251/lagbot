package com.azhapps.lagbot.media

import io.github.oshai.kotlinlogging.KotlinLogging
import com.azhapps.lagbot.config.ImportMode
import com.azhapps.lagbot.model.Track
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

private val log = KotlinLogging.logger {}

/**
 * A folder of audio files. Files are named `Artist - Title [trackId].ext`, and the trailing `[trackId]`
 * is how a track is found again, so the index is rebuilt from the folder on every start (no database).
 */
class DirectoryLibrary(
    private val root: Path,
    private val importMode: ImportMode,
) : LocalLibrary {

    private val index = ConcurrentHashMap<String, Path>()
    private val idPattern = Regex("""\[([A-Za-z0-9_-]+)]\.[A-Za-z0-9]{2,5}$""")

    init {
        Files.createDirectories(root)
        scan()
    }

    fun scan() {
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                idPattern.find(file.fileName.toString())?.let { index[it.groupValues[1]] = file }
            }
        }
        log.info { "Local library: ${index.size} tracks in $root" }
    }

    override fun find(track: Track): Path? {
        val path = index[track.id] ?: return null
        if (Files.isRegularFile(path)) return path
        index.remove(track.id)
        return null
    }

    override fun import(track: Track, file: Path): Path {
        val extension = file.fileName.toString().substringAfterLast('.', "bin").lowercase()
        val name = sanitize("${track.artist ?: track.uploader ?: "Unknown"} - ${track.trackName ?: track.title}")
        val target = root.resolve("$name [${track.id}].$extension")
        Files.createDirectories(root)
        when (importMode) {
            ImportMode.COPY -> Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING)
            ImportMode.MOVE -> try {
                Files.move(file, target, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                log.warn { "Could not move ${file.fileName} (${e.message}); copying instead" }
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        index[track.id] = target
        log.info { "Imported ${target.fileName}" }
        return target
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").replace(Regex("""\s+"""), " ").trim().take(120)
}
