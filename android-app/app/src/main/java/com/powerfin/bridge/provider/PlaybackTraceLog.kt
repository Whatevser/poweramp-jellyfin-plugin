package com.powerfin.bridge.provider

import android.content.Context
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight cross-process ring-buffer trace log stored in app-private filesDir so
 * `:provider` HTTP streaming diagnostics are immediately readable from `MainActivity`
 * with zero background overhead or SQLite contention.
 */
class PlaybackTraceStore(
    private val traceFile: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val pidProvider: () -> Int = { runCatching { Process.myPid() }.getOrDefault(0) }
) {
    private val lock = Any()

    fun append(event: String) {
        synchronized(lock) {
            runCatching {
                traceFile.parentFile?.mkdirs()
                val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
                val pid = pidProvider()
                val sanitized = event.replace('\n', ' ').replace('\r', ' ').trim()
                val line = "$ts [pid=$pid] $sanitized\n"
                FileOutputStream(traceFile, true).use { out ->
                    out.write(line.toByteArray(Charsets.UTF_8))
                }
                trimIfNeededLocked()
            }
        }
    }

    fun readLines(): List<String> {
        synchronized(lock) {
            return runCatching {
                if (!traceFile.exists()) return emptyList()
                traceFile.readLines(Charsets.UTF_8)
                    .filter { it.isNotBlank() }
                    .takeLast(maxEntries)
            }.getOrDefault(emptyList())
        }
    }

    fun clear() {
        synchronized(lock) {
            runCatching {
                if (traceFile.exists()) {
                    traceFile.delete()
                }
            }
        }
    }

    private fun trimIfNeededLocked() {
        if (!traceFile.exists() || traceFile.length() < 24 * 1024L) return
        val lines = traceFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        if (lines.size <= maxEntries) return
        val trimmed = lines.takeLast(maxEntries).joinToString("\n", postfix = "\n")
        val tmp = File(traceFile.parentFile, "${traceFile.name}.tmp")
        tmp.writeText(trimmed, Charsets.UTF_8)
        if (!tmp.renameTo(traceFile)) {
            tmp.copyTo(traceFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 120
        private const val TRACE_FILE_NAME = "playback_trace.log"

        fun forContext(context: Context): PlaybackTraceStore =
            PlaybackTraceStore(File(context.applicationContext.filesDir, TRACE_FILE_NAME))
    }
}
