package io.github.myungjoo.atether.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.myungjoo.atether.BuildConfig
import io.github.myungjoo.atether.R
import io.github.myungjoo.atether.app
import io.github.myungjoo.atether.data.MB
import io.github.myungjoo.atether.relay.Link
import io.github.myungjoo.atether.relay.LogLevel
import io.github.myungjoo.atether.relay.ProxyServer
import io.github.myungjoo.atether.relay.RelayConfig
import io.github.myungjoo.atether.relay.RelayListener
import io.github.myungjoo.atether.relay.Session
import io.github.myungjoo.atether.relay.SessionListener
import io.github.myungjoo.atether.relay.StreamLink
import io.github.myungjoo.atether.relay.UpstreamIo
import io.github.myungjoo.atether.relay.proto.NoticeCode
import io.github.myungjoo.atether.ui.formatBytes
import io.github.myungjoo.atether.ui.formatRate
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class WifiState { OFF, STARTING, ON, FAILED }

/** What the UI shows; published by [RelayService] every second. */
data class RelayStatus(
    val running: Boolean = false,
    val cellular: Boolean = false,
    val ipv4: Boolean = false,
    val ipv6: Boolean = false,
    val usbLinked: Boolean = false,
    val usbHost: String? = null,
    val wifiState: WifiState = WifiState.OFF,
    val wifiError: String? = null,
    val wifiGroup: GroupInfo? = null,
    val wifiDevices: Int = 0,
    val wifiHosts: List<String> = emptyList(),
    val proxyClients: Int = 0,
    val proxyPacUrl: String? = null,
    val upRate: Long = 0,
    val downRate: Long = 0,
    val totalUp: Long = 0,
    val totalDown: Long = 0,
) {
    val clients: Int get() = (if (usbHost != null) 1 else 0) + wifiHosts.size + proxyClients
}

object RelayState {
    internal val mutable = MutableStateFlow(RelayStatus())
    val status: StateFlow<RelayStatus> = mutable
}

/**
 * The relay (design §4.2): a foreground service of type connectedDevice that owns the cellular
 * network request, the USB accessory session, the Wi-Fi Direct listeners and the proxy server.
 * Running means sharing is on. It never uses the system tethering functions (C-1).
 */
class RelayService : Service() {
    private lateinit var tracker: CellularTracker
    private lateinit var io: UpstreamIo
    private lateinit var config: RelayConfig
    private lateinit var wakeLock: PowerManager.WakeLock
    private val handler = Handler(Looper.getMainLooper())
    private val sessions = CopyOnWriteArrayList<Session>()
    private val wifiSessions = CopyOnWriteArrayList<Session>()

    @Volatile
    private var usbSession: Session? = null
    private var loopback: RelayListener? = null
    private var wifi: WifiDirectController? = null
    private var wifiState = WifiState.OFF
    private var wifiError: String? = null
    private var wifiGroup: GroupInfo? = null
    private var wifiDevices = 0
    private var wifiListener: RelayListener? = null
    private var proxy: ProxyServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastUp = 0L
    private var lastDown = 0L
    private var ticks = 0

    /** The text of the status notification as last posted, to skip reposting the same one every second. */
    private var postedStatus: String? = null
    private var stopping = false
    private var stopNotice = NoticeCode.STOPPED

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground()
        app.pairing.clearDenials()
        tracker = CellularTracker(this) { network -> handler.post { onCellularChanged(network) } }
        tracker.start()
        io = UpstreamIo(AndroidPlatform(tracker), app.logs)
        config = RelayConfig(Build.MODEL, app.pairing, app.logs)
        config.verbose = app.settings.state.value.verboseLog
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "atether:relay")
        wakeLock.acquire(WAKE_LOCK_MS)
        if (BuildConfig.LOOPBACK_LISTENER) {
            loopback = runCatching {
                RelayListener(InetSocketAddress(InetAddress.getLoopbackAddress(), RELAY_PORT), app.logs, ::newSession).start()
            }.onFailure { log(LogLevel.WARN, "loopback listener: ${it.message}") }.getOrNull()
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        handler.post(ticker)
        log(LogLevel.INFO, "sharing started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSharing()
            ACTION_PAIR_DECISION -> app.pairing.decide(intent.getBooleanExtra(EXTRA_APPROVE, false))
            ACTION_WIFI_STOP -> stopWifi()
            ACTION_ACCESSORY -> {
                goForeground()
                IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                    ?.let { attach(it, replace = true) }
            }
            ACTION_WIFI_START -> {
                goForeground()
                attachExistingAccessory()
                startWifi()
            }
            else -> {
                goForeground()
                attachExistingAccessory()
            }
        }
        return START_NOT_STICKY
    }

    /** Required after every startForegroundService(). */
    private fun goForeground() {
        val text = statusText(RelayState.status.value.takeIf { it.running })
        startForeground(Notifications.STATUS_ID, statusNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        // Without the permission the notification is not shown; post it again once it is granted.
        postedStatus = text.takeIf { Notifications.enabled(this) }
    }

    // ---- sessions ------------------------------------------------------------------------------

    private val sessionListener = object : SessionListener {
        override fun onStateChanged(session: Session) {
            handler.post { publish() }
        }

        override fun onClosed(session: Session) {
            sessions.remove(session)
            wifiSessions.remove(session)
            if (usbSession === session) usbSession = null
            handler.post { publish() }
        }
    }

    private fun newSession(link: Link): Session = Session(link, io, config, sessionListener).also { sessions.add(it) }

    private fun newWifiSession(link: Link): Session = newSession(link).also { wifiSessions.add(it) }

    // ---- USB accessory (v1) --------------------------------------------------------------------

    private fun attachExistingAccessory() {
        getSystemService(UsbManager::class.java).accessoryList
            ?.firstOrNull { it.manufacturer == ACCESSORY_MANUFACTURER }
            ?.let { attach(it, replace = false) }
    }

    /** [replace]: the system reported a new attachment, so a session still on the old one is stale. */
    private fun attach(accessory: UsbAccessory, replace: Boolean) {
        if (accessory.manufacturer != ACCESSORY_MANUFACTURER) return
        usbSession?.let {
            if (!replace) return
            it.close() // closes the accessory file, which can be open only once
        }
        val um = getSystemService(UsbManager::class.java)
        if (!um.hasPermission(accessory)) {
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
            um.requestPermission(accessory, PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_MUTABLE))
            return
        }
        val pfd = try {
            um.openAccessory(accessory)
        } catch (e: RuntimeException) {
            null
        }
        if (pfd == null) {
            log(LogLevel.WARN, "could not open the USB accessory")
            return
        }
        val link = StreamLink(
            name = "USB",
            input = FileInputStream(pfd.fileDescriptor),
            output = FileOutputStream(pfd.fileDescriptor),
            usbRules = true,
            reusable = true,
            onClose = { runCatching { pfd.close() } },
        )
        log(LogLevel.INFO, "USB accessory opened")
        usbSession = newSession(link).also { it.start() }
        publish()
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                        ?.let { attach(it, replace = false) }
                }
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> usbSession?.let {
                    log(LogLevel.INFO, "USB accessory detached")
                    it.close()
                }
            }
        }
    }

    // ---- Wi-Fi Direct (v2) ---------------------------------------------------------------------

    private fun startWifi() {
        if (wifi != null) return
        wifiState = WifiState.STARTING
        wifiError = null
        val controller = WifiDirectController(this, wifiCallbacks)
        wifi = controller
        publish()
        val settings = app.settings.state.value
        controller.start(settings.wifiName, settings.wifiPassphrase)
    }

    private val wifiCallbacks = object : WifiDirectController.Listener {
        override fun onGroupStarted(info: GroupInfo) {
            wifiGroup = info
            log(LogLevel.INFO, "Wi-Fi Direct group up")
            bindWifiListeners(info, attempt = 0)
        }

        override fun onGroupFailed(reason: String) {
            log(LogLevel.WARN, "Wi-Fi Direct: $reason")
            stopWifi()
            wifiState = WifiState.FAILED
            wifiError = reason
            publish()
        }

        override fun onClientsChanged(count: Int) {
            wifiDevices = count
            publish()
        }
    }

    /** Listens on the group owner address only (NFR-6). The address can take a moment to come up. */
    private fun bindWifiListeners(info: GroupInfo, attempt: Int) {
        if (wifi == null || wifiListener != null) return
        try {
            wifiListener = RelayListener(InetSocketAddress(info.ownerAddress, RELAY_PORT), app.logs, ::newWifiSession).start()
            proxy = ProxyServer(
                io, InetSocketAddress(info.ownerAddress, PROXY_PORT), info.ownerAddress.hostAddress.orEmpty(),
                { app.settings.state.value.proxyCredentials }, app.logs, config.total,
            ).start()
        } catch (e: IOException) {
            wifiListener?.close()
            wifiListener = null
            if (attempt < BIND_ATTEMPTS) {
                handler.postDelayed({ bindWifiListeners(info, attempt + 1) }, 500)
            } else {
                wifiCallbacks.onGroupFailed("cannot listen on ${info.ownerAddress.hostAddress}: ${e.message}")
            }
            return
        }
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "atether:wifi")
            .apply { acquire() }
        wifiState = WifiState.ON
        publish()
    }

    private fun stopWifi() {
        wifi?.stop()
        wifi = null
        wifiListener?.close()
        wifiListener = null
        proxy?.close()
        proxy = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        wifiSessions.forEach { it.stop() }
        wifiGroup = null
        wifiDevices = 0
        wifiState = WifiState.OFF
        publish()
    }

    // ---- cellular, usage, status ---------------------------------------------------------------

    private fun onCellularChanged(network: Network?) {
        val message = if (network == null) "cellular network lost" else "cellular network available"
        log(LogLevel.INFO, message)
        val code = if (network == null) NoticeCode.UPSTREAM_LOST else NoticeCode.UPSTREAM_AVAILABLE
        sessions.forEach { it.notice(code, message) }
        publish()
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 1000)
        }
    }

    private fun tick() {
        val up = config.total.upBytes
        val down = config.total.downBytes
        val dUp = up - lastUp
        val dDown = down - lastDown
        lastUp = up
        lastDown = down
        app.usage.add(dUp, dDown)
        if (++ticks % 10 == 0) app.usage.flush()
        if (!wakeLock.isHeld) wakeLock.acquire(WAKE_LOCK_MS)
        config.verbose = app.settings.state.value.verboseLog
        publish(dUp, dDown)
        checkLimits()
    }

    /** Usage limits (FR-C7): a warning at 90 %, and sharing stops at 100 % when auto-stop is on. */
    private fun checkLimits() {
        val s = app.settings.state.value
        val u = app.usage.snapshot.value
        val today = LocalDate.now().toString()
        val limits = listOf(
            Triple(s.dailyLimitMb * MB, u.today, today),
            Triple(s.monthlyLimitMb * MB, u.month, today.substring(0, 7)),
        )
        for ((limit, used, period) in limits) {
            if (limit <= 0) continue
            if (used >= limit && s.autoStop) {
                log(LogLevel.INFO, "usage limit reached; stopping")
                Notifications.alert(this, getString(R.string.notif_usage_limit_title), getString(R.string.notif_usage_limit_text))
                stopNotice = NoticeCode.USAGE_LIMIT
                stopSharing()
                return
            }
            if (used >= limit / 10 * 9 && app.usage.firstTime(period)) {
                sessions.forEach { it.notice(NoticeCode.USAGE_WARNING, "90% of the usage limit used") }
                Notifications.alert(
                    this, getString(R.string.notif_usage_warning_title),
                    getString(R.string.notif_usage_warning_text, formatBytes(used), formatBytes(limit)),
                )
            }
        }
    }

    private fun publish(upRate: Long = RelayState.status.value.upRate, downRate: Long = RelayState.status.value.downRate) {
        if (stopping) return
        val usb = usbSession
        val status = RelayStatus(
            running = true,
            cellular = tracker.network != null,
            ipv4 = tracker.ipv4,
            ipv6 = tracker.ipv6,
            usbLinked = usb != null,
            usbHost = usb?.takeIf { it.isEstablished }?.clientName,
            wifiState = wifiState,
            wifiError = wifiError,
            wifiGroup = wifiGroup,
            wifiDevices = wifiDevices,
            wifiHosts = wifiSessions.filter { it.isEstablished }.mapNotNull { it.clientName },
            proxyClients = proxy?.clientCount ?: 0,
            proxyPacUrl = proxy?.pacUrl,
            upRate = upRate,
            downRate = downRate,
            totalUp = config.total.upBytes,
            totalDown = config.total.downBytes,
        )
        RelayState.mutable.value = status
        val text = statusText(status)
        if (text != postedStatus && Notifications.notify(this, Notifications.STATUS_ID, statusNotification(text))) {
            postedStatus = text
        }
    }

    private fun statusText(status: RelayStatus?): String =
        if (status == null || status.clients == 0) getString(R.string.notif_idle)
        else getString(R.string.notif_text, status.clients, formatRate(status.downRate), formatRate(status.upRate))

    private fun statusNotification(text: String): Notification =
        Notifications.status(this, getString(R.string.notif_title), text)

    private fun stopSharing() {
        if (stopping) return
        stopping = true
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(usbReceiver) }
        loopback?.close()
        wifi?.stop()
        wifiListener?.close()
        proxy?.close()
        wifiLock?.let { if (it.isHeld) it.release() }
        val stopMessage = if (stopNotice == NoticeCode.USAGE_LIMIT) {
            "usage limit reached; sharing stopped on the phone"
        } else {
            "sharing stopped on the phone"
        }
        sessions.forEach {
            it.notice(stopNotice, stopMessage)
            it.stop()
        }
        tracker.stop()
        app.usage.flush()
        if (wakeLock.isHeld) wakeLock.release()
        // Session.stop() sends GOAWAY and closes the link after 300 ms; then the I/O threads go.
        val io = io
        thread(name = "atether-stop", isDaemon = true) {
            Thread.sleep(STOP_GRACE_MS)
            io.close()
        }
        RelayState.mutable.value = RelayStatus()
        log(LogLevel.INFO, "sharing stopped")
        super.onDestroy()
    }

    private fun log(level: LogLevel, message: String) = app.logs.log(level, message)

    companion object {
        const val ACTION_START = "io.github.myungjoo.atether.START"
        const val ACTION_STOP = "io.github.myungjoo.atether.STOP"
        const val ACTION_ACCESSORY = "io.github.myungjoo.atether.ACCESSORY"
        const val ACTION_WIFI_START = "io.github.myungjoo.atether.WIFI_START"
        const val ACTION_WIFI_STOP = "io.github.myungjoo.atether.WIFI_STOP"
        const val ACTION_PAIR_DECISION = "io.github.myungjoo.atether.PAIR_DECISION"
        const val EXTRA_APPROVE = "approve"
        private const val ACTION_USB_PERMISSION = "io.github.myungjoo.atether.USB_PERMISSION"
        const val ACCESSORY_MANUFACTURER = "ATether"
        const val RELAY_PORT = 28900
        const val PROXY_PORT = 28901
        private const val BIND_ATTEMPTS = 10
        private const val WAKE_LOCK_MS = 60 * 60 * 1000L
        private const val STOP_GRACE_MS = 600L

        /** Starts the service (sharing on) and hands it [action]. */
        fun start(context: Context, action: String, configure: Intent.() -> Unit = {}) {
            val intent = Intent(context, RelayService::class.java).setAction(action).apply(configure)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Hands [action] to the running service; for actions that do not start sharing. */
        fun command(context: Context, action: String) {
            context.startService(Intent(context, RelayService::class.java).setAction(action))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RelayService::class.java))
        }
    }
}
