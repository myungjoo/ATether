package io.github.myungjoo.atether.data

import android.util.Log
import io.github.myungjoo.atether.relay.LogLevel
import io.github.myungjoo.atether.relay.RelayLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The diagnostics log (FR-C12): the last [CAPACITY] lines in memory, exported through the share sheet. */
class LogBuffer : RelayLog {
    private val lines = ArrayDeque<String>()
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    override fun log(level: LogLevel, message: String) {
        when (level) {
            LogLevel.DEBUG -> Log.d(TAG, message)
            LogLevel.INFO -> Log.i(TAG, message)
            LogLevel.WARN -> Log.w(TAG, message)
            LogLevel.ERROR -> Log.e(TAG, message)
        }
        synchronized(lines) {
            lines.addLast("${format.format(Date())} ${level.name.first()} $message")
            while (lines.size > CAPACITY) lines.removeFirst()
        }
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    companion object {
        private const val TAG = "ATether"
        private const val CAPACITY = 1000
    }
}
