package io.github.myungjoo.atether

import android.app.Application
import android.content.Context
import io.github.myungjoo.atether.data.LogBuffer
import io.github.myungjoo.atether.data.PairingRepository
import io.github.myungjoo.atether.data.Settings
import io.github.myungjoo.atether.data.UsageStore
import io.github.myungjoo.atether.service.Notifications

class AtetherApp : Application() {
    lateinit var settings: Settings
        private set
    lateinit var usage: UsageStore
        private set
    lateinit var pairing: PairingRepository
        private set
    val logs = LogBuffer()

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        usage = UsageStore(this)
        pairing = PairingRepository(this)
        Notifications.createChannels(this)
    }
}

val Context.app: AtetherApp get() = applicationContext as AtetherApp
