package io.github.myungjoo.atether.relay

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * A log of bounded size on disk. Lines go to `<name>.log`; at [segmentBytes] that file becomes
 * `<name>-<number>.log.gz`, and the oldest of those are deleted to keep everything within [maxBytes].
 * Every line is handed to the system at once, so it survives a killed process. Disk errors lose lines
 * but never reach the caller.
 */
class LogFiles(
    private val dir: File,
    private val name: String,
    private val maxBytes: Long,
    private val segmentBytes: Long = 256 * 1024,
) : Closeable {
    private val current = File(dir, "$name.log")
    private var out: FileOutputStream? = null
    private var size = 0L

    @Synchronized
    fun append(line: String) {
        val bytes = (line + "\n").toByteArray()
        try {
            val o = out ?: open()
            o.write(bytes)
            size += bytes.size
            if (size >= segmentBytes) rotate()
        } catch (e: IOException) {
            close()
        }
    }

    private fun open(): FileOutputStream {
        dir.mkdirs()
        size = current.length()
        return FileOutputStream(current, true).also { out = it }
    }

    private fun rotate() {
        close()
        val number = (segments().lastOrNull()?.let(::numberOf) ?: 0) + 1
        val tmp = File(dir, "$name.tmp") // a half-written one is overwritten next time
        GZIPOutputStream(FileOutputStream(tmp)).use { gz -> current.inputStream().use { it.copyTo(gz) } }
        if (tmp.renameTo(File(dir, "%s-%08d.log.gz".format(name, number)))) current.delete()
        var total = segments().sumOf { it.length() }
        for (old in segments()) {
            if (total <= maxBytes - segmentBytes) break
            total -= old.length()
            old.delete()
        }
    }

    private fun numberOf(f: File): Int? =
        f.name.takeIf { it.startsWith("$name-") && it.endsWith(".log.gz") }
            ?.removeSurrounding("$name-", ".log.gz")?.toIntOrNull()

    /** Oldest first. */
    private fun segments(): List<File> = dir.listFiles().orEmpty().filter { numberOf(it) != null }.sortedBy(::numberOf)

    /** Writes the whole log as plain text, oldest line first. */
    @Synchronized
    fun copyTo(target: OutputStream) {
        for (f in segments()) runCatching { GZIPInputStream(f.inputStream()).use { it.copyTo(target) } }
        if (current.exists()) current.inputStream().use { it.copyTo(target) }
    }

    @Synchronized
    fun clear() {
        close()
        segments().forEach { it.delete() }
        current.delete()
    }

    @Synchronized
    override fun close() {
        runCatching { out?.close() }
        out = null
    }
}

/**
 * Keeps a message that repeats from flooding the log: of messages that differ only in their digits,
 * [BURST] pass within [WINDOW_MS]; the rest are counted and reported in one line afterwards. Not
 * thread-safe.
 */
class RepeatFilter {
    private class Seen(val since: Long, var count: Int = 0, var last: String = "")

    private val seen = LinkedHashMap<String, Seen>()

    /** The lines to write for [message], the reports of ended windows first. */
    fun filter(message: String, nowMs: Long): List<String> {
        val lines = mutableListOf<String>()
        val ended = seen.entries.iterator()
        while (ended.hasNext()) {
            val s = ended.next().value
            if (nowMs - s.since < WINDOW_MS) break // in order of their start
            if (s.count > BURST) lines.add("(${s.count - BURST} more like this: ${s.last})")
            ended.remove()
        }
        val s = seen.getOrPut(DIGITS.replace(message, "#")) { Seen(nowMs) }
        s.count++
        s.last = message
        if (s.count <= BURST) lines.add(message)
        return lines
    }

    companion object {
        const val BURST = 5
        const val WINDOW_MS = 60_000L
        private val DIGITS = Regex("[0-9]+")
    }
}
