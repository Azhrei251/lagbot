package com.azhapps.lagbot.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration

data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

/** Runs a short-lived external command and captures its output. */
object ProcessRunner {
    suspend fun run(command: List<String>, timeout: Duration): ProcessResult = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(command).start()
        process.outputStream.close()
        try {
            coroutineScope {
                val out = async { process.inputStream.readBytes().toString(Charsets.UTF_8) }
                val err = async { process.errorStream.readBytes().toString(Charsets.UTF_8) }
                if (!process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                    killTree(process)
                    throw TimeoutException("'${command.first()}' did not finish within $timeout")
                }
                ProcessResult(process.exitValue(), out.await(), err.await())
            }
        } finally {
            if (process.isAlive) killTree(process)
        }
    }

    /** Standalone yt-dlp binaries spawn a child process, so kill descendants as well. */
    fun killTree(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }
}
