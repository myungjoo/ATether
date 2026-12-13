package io.github.myungjoo.atether.data

import android.content.Context
import android.os.Build
import android.util.Log
import io.github.myungjoo.atether.BuildConfig
import io.github.myungjoo.atether.relay.LogFiles
import io.github.myungjoo.atether.relay.LogLevel
import io.github.myungjoo.atether.relay.RelayLog
import io.github.myungjoo.atether.relay.RepeatFilter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The diagnostics log (FR-C12), on disk in at most 2 MB. DEBUG lines, which hold destination
 * addresses, have a file and a limit of their own, so they cannot push out the rest. Written by one
 * background thread that sleeps while there is nothing to write.
 */
class LogBuffer(private val context: Context) : RelayLog {
    private val dir = File(context.filesDir, "logs")
    private val events = LogFiles(dir, "events", maxBytes = 1536 * 1024)
    private val destinations = LogFiles(dir, "destinations", maxBytes = 512 * 1024)
    private val repeats = RepeatFilter()
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "atether-log").apply { isDaemon = true } }
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSZ", Locale.US) // writer thread only

    override fun log(level: LogLevel, message: String) {
        when (level) {
            LogLevel.DEBUG -> Log.d(TAG, message)
            LogLevel.INFO -> Log.i(TAG, message)
            LogLevel.WARN -> Log.w(TAG, message)
            LogLevel.ERROR -> Log.e(TAG, message)
        }
        val now = System.currentTimeMillis()
        writer.execute {
            if (level == LogLevel.DEBUG) {
                destinations.append("${format.format(Date(now))} $message")
            } else {
                for (m in repeats.filter(message, now)) events.append("${format.format(Date(now))} ${level.name.first()} $m")
            }
        }
    }

    /** Writes the stack trace of a crash before the process dies. */
    fun logCrash(thread: Thread, e: Throwable) {
        val line = "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSZ", Locale.US).format(Date())} E crash in ${thread.name}: "
        events.append(line + Log.getStackTraceString(e).ifEmpty { e.toString() })
    }

    /** Zips the log as plain text into the cache and calls [done] with the file, or null on failure. */
    fun export(done: (File?) -> Unit) = writer.execute {
        val file = runCatching {
            val out = File(context.cacheDir, "export").apply {
                deleteRecursively()
                mkdirs()
            }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            File(out, "atether-log-$stamp.zip").also { f ->
                ZipOutputStream(f.outputStream().buffered()).use { zip ->
                    zip.putNextEntry(ZipEntry("events.txt"))
                    zip.write("ATether ${BuildConfig.VERSION_NAME}, ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n".toByteArray())
                    events.copyTo(zip)
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("destinations.txt"))
                    destinations.copyTo(zip)
                    zip.closeEntry()
                }
            }
        }.getOrNull()
        done(file)
    }

    fun clear() = writer.execute {
        events.clear()
        destinations.clear()
        File(context.cacheDir, "export").deleteRecursively()
    }

    private companion object {
        const val TAG = "ATether"
    }
}
