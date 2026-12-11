package io.github.myungjoo.atether.data

import android.content.Context
import androidx.core.content.edit
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class UsageSnapshot(val todayUp: Long, val todayDown: Long, val monthUp: Long, val monthDown: Long) {
    val today: Long get() = todayUp + todayDown
    val month: Long get() = monthUp + monthDown
}

const val MB = 1024L * 1024L

/** True when a daily or monthly limit is used up and sharing must stop (or not start). */
fun SettingsState.limitReached(usage: UsageSnapshot): Boolean =
    autoStop && (
        (dailyLimitMb > 0 && usage.today >= dailyLimitMb * MB) ||
            (monthlyLimitMb > 0 && usage.month >= monthlyLimitMb * MB)
        )

/**
 * Relayed bytes per day (design §4.2): SharedPreferences key `d:yyyy-MM-dd` holds "up,down". Month
 * totals are sums of the days. Additions are kept in memory and written by [flush]. Keys `w:<period>`
 * remember that the 90 % warning was shown.
 */
class UsageStore(context: Context) {
    private val prefs = context.getSharedPreferences("usage", Context.MODE_PRIVATE)
    private val lock = Any()
    private var pendingDay: LocalDate = LocalDate.now()
    private var pendingUp = 0L
    private var pendingDown = 0L
    private val _snapshot = MutableStateFlow(compute(LocalDate.now()))
    val snapshot: StateFlow<UsageSnapshot> = _snapshot

    fun add(up: Long, down: Long) {
        synchronized(lock) {
            val today = LocalDate.now()
            if (today != pendingDay) flushLocked()
            pendingDay = today
            pendingUp += up
            pendingDown += down
            _snapshot.value = compute(today)
        }
    }

    fun flush() = synchronized(lock) { flushLocked() }

    /** True the first time it is called for [period] (`yyyy-MM-dd` or `yyyy-MM`): warn once per period. */
    fun firstTime(period: String): Boolean = synchronized(lock) {
        if (prefs.getBoolean("w:$period", false)) return false
        prefs.edit { putBoolean("w:$period", true) }
        true
    }

    private fun flushLocked() {
        if (pendingUp == 0L && pendingDown == 0L) return
        val key = dayKey(pendingDay)
        val (up, down) = parse(prefs.getString(key, null))
        prefs.edit { putString(key, "${up + pendingUp},${down + pendingDown}") }
        pendingUp = 0
        pendingDown = 0
        prune()
    }

    private fun compute(today: LocalDate): UsageSnapshot {
        val (dayUp, dayDown) = parse(prefs.getString(dayKey(today), null))
        var monthUp = 0L
        var monthDown = 0L
        val monthPrefix = "d:" + today.toString().substring(0, 7)
        for ((k, v) in prefs.all) {
            if (k.startsWith(monthPrefix)) {
                val (u, d) = parse(v as? String)
                monthUp += u
                monthDown += d
            }
        }
        val extraUp = if (pendingDay == today) pendingUp else 0
        val extraDown = if (pendingDay == today) pendingDown else 0
        return UsageSnapshot(dayUp + extraUp, dayDown + extraDown, monthUp + extraUp, monthDown + extraDown)
    }

    private fun prune() {
        val oldest = LocalDate.now().minusDays(KEEP_DAYS).toString()
        val stale = prefs.all.keys.filter { it.length > 2 && it.substring(2) < oldest }
        if (stale.isNotEmpty()) prefs.edit { stale.forEach { remove(it) } }
    }

    private fun dayKey(day: LocalDate) = "d:$day"

    private fun parse(value: String?): Pair<Long, Long> {
        val parts = value?.split(',') ?: return 0L to 0L
        return (parts.getOrNull(0)?.toLongOrNull() ?: 0L) to (parts.getOrNull(1)?.toLongOrNull() ?: 0L)
    }

    companion object {
        private const val KEEP_DAYS = 400L
    }
}
