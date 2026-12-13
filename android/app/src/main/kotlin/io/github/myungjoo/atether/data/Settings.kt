package io.github.myungjoo.atether.data

import android.content.Context
import androidx.core.content.edit
import io.github.myungjoo.atether.relay.ProxyCredentials
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class SettingsState(
    val wifiName: String,
    val wifiPassphrase: String,
    /** Wi-Fi sharing stops after this long without use; 0: never. */
    val wifiIdleMinutes: Int,
    val proxyAuth: Boolean,
    val proxyUser: String,
    val proxyPassword: String,
    val dailyLimitMb: Long,
    val monthlyLimitMb: Long,
    val autoStop: Boolean,
    val verboseLog: Boolean,
) {
    val proxyCredentials: ProxyCredentials?
        get() = if (proxyAuth && proxyUser.isNotEmpty()) ProxyCredentials(proxyUser, proxyPassword) else null
}

/** User settings, kept in SharedPreferences and published as a [StateFlow]. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<SettingsState> = _state

    private fun load(): SettingsState {
        if (!prefs.contains(KEY_PASSPHRASE)) prefs.edit { putString(KEY_PASSPHRASE, newPassphrase()) }
        return SettingsState(
            wifiName = prefs.getString("wifi_name", null) ?: DEFAULT_WIFI_NAME,
            wifiPassphrase = prefs.getString(KEY_PASSPHRASE, null)!!,
            wifiIdleMinutes = prefs.getInt("wifi_idle_minutes", 10),
            proxyAuth = prefs.getBoolean("proxy_auth", false),
            proxyUser = prefs.getString("proxy_user", "").orEmpty(),
            proxyPassword = prefs.getString("proxy_password", "").orEmpty(),
            dailyLimitMb = prefs.getLong("daily_limit_mb", 0),
            monthlyLimitMb = prefs.getLong("monthly_limit_mb", 0),
            autoStop = prefs.getBoolean("auto_stop", true),
            verboseLog = prefs.getBoolean("verbose_log", false),
        )
    }

    fun update(change: (SettingsState) -> SettingsState) {
        val s = change(_state.value)
        prefs.edit {
            putString("wifi_name", s.wifiName)
            putString(KEY_PASSPHRASE, s.wifiPassphrase)
            putInt("wifi_idle_minutes", s.wifiIdleMinutes)
            putBoolean("proxy_auth", s.proxyAuth)
            putString("proxy_user", s.proxyUser)
            putString("proxy_password", s.proxyPassword)
            putLong("daily_limit_mb", s.dailyLimitMb)
            putLong("monthly_limit_mb", s.monthlyLimitMb)
            putBoolean("auto_stop", s.autoStop)
            putBoolean("verbose_log", s.verboseLog)
        }
        _state.value = s
    }

    companion object {
        private const val DEFAULT_WIFI_NAME = "DIRECT-AT-ATether"
        private const val KEY_PASSPHRASE = "wifi_passphrase"
        private const val ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        fun newPassphrase(): String {
            val random = SecureRandom()
            return String(CharArray(12) { ALPHABET[random.nextInt(ALPHABET.length)] })
        }
    }
}
