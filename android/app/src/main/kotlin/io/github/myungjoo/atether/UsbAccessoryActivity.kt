package io.github.myungjoo.atether

import android.app.Activity
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.core.content.IntentCompat
import io.github.myungjoo.atether.service.RelayService

/**
 * Started by the system when the host client switches the phone into accessory mode (FR-U8). Hands
 * the accessory to [RelayService] and finishes; nothing is shown.
 */
class UsbAccessoryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val accessory = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        if (accessory != null) {
            RelayService.start(this, RelayService.ACTION_ACCESSORY) { putExtra(UsbManager.EXTRA_ACCESSORY, accessory) }
        }
        finish()
    }
}
