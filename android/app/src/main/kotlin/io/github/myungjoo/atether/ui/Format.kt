package io.github.myungjoo.atether.ui

import java.util.Locale

fun formatBytes(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return if (unit == 0) "$bytes B" else String.format(Locale.US, "%.1f %s", value, units[unit])
}

/** Bytes per second as bits per second, the way link speeds are usually quoted. */
fun formatRate(bytesPerSecond: Long): String {
    val bits = bytesPerSecond * 8.0
    return when {
        bits >= 1e9 -> String.format(Locale.US, "%.1f Gbit/s", bits / 1e9)
        bits >= 1e6 -> String.format(Locale.US, "%.1f Mbit/s", bits / 1e6)
        bits >= 1e3 -> String.format(Locale.US, "%.0f kbit/s", bits / 1e3)
        else -> String.format(Locale.US, "%.0f bit/s", bits)
    }
}
