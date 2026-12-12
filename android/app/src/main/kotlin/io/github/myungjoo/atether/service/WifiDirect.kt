package io.github.myungjoo.atether.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.net.InetAddress

data class GroupInfo(val ssid: String, val passphrase: String, val ownerAddress: InetAddress)

/**
 * A Wi-Fi Direct group with this phone as group owner (design §4.2, D-5). Other devices join it as
 * a normal Wi-Fi network. This is not the system Mobile Hotspot and enables no tethering (C-1).
 * All callbacks run on the main thread.
 */
class WifiDirectController(private val context: Context, private val listener: Listener) {
    interface Listener {
        fun onGroupStarted(info: GroupInfo)

        fun onGroupFailed(reason: String)

        fun onClientsChanged(count: Int)
    }

    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var networkName = ""
    private var passphrase = ""
    private var started = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val info = IntentCompat.getParcelableExtra(intent, WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
            val group = IntentCompat.getParcelableExtra(intent, WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java)
            if (info == null || group == null || !info.groupFormed || !info.isGroupOwner) {
                // Wi-Fi turned off, or the system removed the group.
                if (started) listener.onGroupFailed("the Wi-Fi Direct group ended")
                return
            }
            listener.onClientsChanged(group.clientList.size)
            val owner = info.groupOwnerAddress ?: return
            if (!started) {
                started = true
                listener.onGroupStarted(GroupInfo(group.networkName, group.passphrase ?: passphrase, owner))
            }
        }
    }

    @SuppressLint("MissingPermission") // checked by hasPermission() before start()
    fun start(networkName: String, passphrase: String) {
        if (!hasPermission(context)) {
            listener.onGroupFailed("permission denied")
            return
        }
        val ch = manager?.initialize(context, Looper.getMainLooper()) { listener.onGroupFailed("Wi-Fi Direct stopped") }
        if (ch == null) {
            listener.onGroupFailed("Wi-Fi Direct is not available")
            return
        }
        channel = ch
        this.networkName = networkName
        this.passphrase = passphrase
        // Remove a leftover group first: createGroup fails while one exists. Listening starts after
        // that, so the old group's state is not taken for the new one.
        manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = listenAndCreate(ch)

            override fun onFailure(reason: Int) = listenAndCreate(ch)
        })
    }

    private fun listenAndCreate(ch: WifiP2pManager.Channel) {
        if (channel !== ch) return // stopped meanwhile
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        create(ch, preferFiveGhz = true)
    }

    @SuppressLint("MissingPermission") // checked in start()
    private fun create(ch: WifiP2pManager.Channel, preferFiveGhz: Boolean) {
        val config = WifiP2pConfig.Builder()
            .setNetworkName(networkName)
            .setPassphrase(passphrase)
            .setGroupOperatingBand(if (preferFiveGhz) WifiP2pConfig.GROUP_OWNER_BAND_5GHZ else WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
            .enablePersistentMode(false)
            .build()
        manager.createGroup(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit // WIFI_P2P_CONNECTION_CHANGED_ACTION follows

            override fun onFailure(reason: Int) {
                if (channel !== ch) return
                if (preferFiveGhz) create(ch, preferFiveGhz = false)
                else listener.onGroupFailed("createGroup failed (reason $reason)")
            }
        })
    }

    fun stop() {
        runCatching { context.unregisterReceiver(receiver) }
        channel?.let {
            manager.removeGroup(it, null)
            it.close()
        }
        channel = null
        started = false
    }

    companion object {
        /** Every Wi-Fi Direct group name starts with this, followed by two ASCII letters or digits. */
        const val NAME_PREFIX = "DIRECT-"
        private val NAME_START = Regex("^$NAME_PREFIX[a-zA-Z0-9]{2}")

        /** The rules of [WifiP2pConfig.Builder.setNetworkName], which throws on anything else. */
        fun isValidName(name: String) =
            NAME_START.containsMatchIn(name) && name.toByteArray().size <= 32 && name.none(Char::isISOControl)

        /** A WPA2 passphrase: 8 to 63 printable ASCII characters. */
        fun isValidPassphrase(passphrase: String) = passphrase.length in 8..63 && passphrase.all { it in ' '..'~' }

        /** The runtime permissions Wi-Fi Direct needs; the last one is the one that counts. */
        fun permissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)

        fun hasPermission(context: Context) =
            ContextCompat.checkSelfPermission(context, permissions().last()) == PackageManager.PERMISSION_GRANTED
    }
}
