package io.github.myungjoo.atether.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import io.github.myungjoo.atether.relay.LogLevel
import io.github.myungjoo.atether.relay.RelayLog
import java.util.Locale

/** The clocks and the battery at one moment, to tell what a period without use has cost. */
private class PowerSnapshot(
    val boot: Int,
    val elapsedMs: Long,
    /** Stands still while the CPU sleeps. */
    val awakeMs: Long,
    val percent: Int,
    /** 0 when the phone does not report it. */
    val microAmpHours: Long,
    val plugged: Boolean,
) {
    override fun toString() = "$boot,$elapsedMs,$awakeMs,$percent,$microAmpHours,$plugged"

    companion object {
        fun parse(text: String): PowerSnapshot? {
            val p = text.split(',')
            if (p.size != 6) return null
            return PowerSnapshot(
                p[0].toIntOrNull() ?: return null, p[1].toLongOrNull() ?: return null, p[2].toLongOrNull() ?: return null,
                p[3].toIntOrNull() ?: return null, p[4].toLongOrNull() ?: return null, p[5].toBoolean(),
            )
        }
    }
}

/**
 * Battery and lifecycle lines for the diagnostics log. Only reads state when something else has woken
 * the phone; nothing here runs on a timer.
 */
class PowerLog(private val context: Context, private val log: RelayLog) {
    private val prefs = context.getSharedPreferences("log", Context.MODE_PRIVATE)
    private val battery = context.getSystemService(BatteryManager::class.java)

    private fun batteryIntent(): Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun snapshot(): PowerSnapshot {
        val i = batteryIntent()
        return PowerSnapshot(
            boot = AndroidSettings.Global.getInt(context.contentResolver, AndroidSettings.Global.BOOT_COUNT, 0),
            elapsedMs = SystemClock.elapsedRealtime(),
            awakeMs = SystemClock.uptimeMillis(),
            percent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            microAmpHours = battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).takeIf { it > 0 } ?: 0,
            plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
        )
    }

    /** For example "battery 83% 31.2C charging, screen off". */
    fun describe(): String {
        val i = batteryIntent()
        val percent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val celsius = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val plugged = if ((i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0) " plugged in" else ""
        val screen = if (context.getSystemService(PowerManager::class.java).isInteractive) "on" else "off"
        return String.format(Locale.US, "battery %d%% %.1fC%s, screen %s", percent, celsius, plugged, screen)
    }

    /** The relay lets go of everything: [what] ("standby" or "sharing off") begins. */
    fun restBegins(what: String) = prefs.edit { putString(KEY_REST, "$what,${snapshot()}") }

    /** The relay is needed again: logs how long it rested and what the phone used meanwhile. */
    fun restEnds() {
        val saved = prefs.getString(KEY_REST, null) ?: return
        prefs.edit { remove(KEY_REST) }
        val what = saved.substringBefore(',')
        val from = PowerSnapshot.parse(saved.substringAfter(',')) ?: return
        val to = snapshot()
        if (from.boot != to.boot || to.elapsedMs <= from.elapsedMs) {
            log.log(LogLevel.INFO, "$what until a restart of the phone")
            return
        }
        val elapsed = to.elapsedMs - from.elapsedMs
        val asleep = 100 - 100 * (to.awakeMs - from.awakeMs) / elapsed
        val charge = if (from.microAmpHours > 0 && to.microAmpHours > 0) {
            String.format(Locale.US, " (%+d mAh)", (to.microAmpHours - from.microAmpHours) / 1000)
        } else {
            ""
        }
        val plugged = if (from.plugged || to.plugged) ", plugged in at its start or end" else ""
        log.log(
            LogLevel.INFO,
            "$what for ${elapsed / 3_600_000}h ${elapsed / 60_000 % 60}m ${elapsed / 1000 % 60}s: " +
                "battery ${from.percent}% to ${to.percent}%$charge for the whole phone, CPU asleep $asleep%$plugged",
        )
    }

    /** Logs why earlier processes of the app ended, as far as that is not logged yet (Android 11). */
    fun logExits() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val since = prefs.getLong(KEY_EXIT, 0)
        val exits = runCatching {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 10)
        }.getOrNull().orEmpty().filter { it.timestamp > since }.sortedBy { it.timestamp }
        for (e in exits) {
            val ago = (System.currentTimeMillis() - e.timestamp) / 1000
            log.log(LogLevel.INFO, "an earlier process ended ${ago}s ago: ${exitReason(e)}; ${e.description ?: "no details"}")
        }
        exits.lastOrNull()?.let { prefs.edit { putLong(KEY_EXIT, it.timestamp) } }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun exitReason(e: ApplicationExitInfo): String = when (e.reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit"
        ApplicationExitInfo.REASON_SIGNALED -> "signal ${e.status}"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "not responding"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "could not start"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission changed"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource use"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "stopped by the user or an update"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user profile stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency died"
        else -> "reason ${e.reason}"
    }

    private companion object {
        const val KEY_REST = "rest"
        const val KEY_EXIT = "last_exit"
    }
}
