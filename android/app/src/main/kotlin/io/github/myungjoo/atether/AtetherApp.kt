package io.github.myungjoo.atether

import android.app.Application
import android.content.Context
import io.github.myungjoo.atether.data.LogBuffer
import io.github.myungjoo.atether.data.PairingRepository
import io.github.myungjoo.atether.data.PowerLog
import io.github.myungjoo.atether.data.Settings
import io.github.myungjoo.atether.data.UsageStore
import io.github.myungjoo.atether.relay.LogLevel
import io.github.myungjoo.atether.service.Notifications

class AtetherApp : Application() {
    lateinit var settings: Settings
        private set
    lateinit var usage: UsageStore
        private set
    lateinit var pairing: PairingRepository
        private set
    lateinit var logs: LogBuffer
        private set
    lateinit var power: PowerLog
        private set

    override fun onCreate() {
        super.onCreate()
        logs = LogBuffer(this)
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { logs.logCrash(thread, e) }
            system?.uncaughtException(thread, e)
        }
        power = PowerLog(this, logs)
        power.logExits()
        logs.log(LogLevel.INFO, "app process started, version ${BuildConfig.VERSION_NAME}")
        settings = Settings(this)
        usage = UsageStore(this)
        pairing = PairingRepository(this)
        Notifications.createChannels(this)
    }
}

val Context.app: AtetherApp get() = applicationContext as AtetherApp
