package io.github.myungjoo.atether.service

import android.app.AlarmManager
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
import android.os.SystemClock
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

/** What the UI shows; published by [RelayService] on every change, and every second while in use. */
data class RelayStatus(
    val running: Boolean = false,
    /** No client uses the relay, so it has let go of the cellular network. */
    val standby: Boolean = false,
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
 *
 * Power (NFR-5): the wake lock, the Wi-Fi lock, the cellular request and the one-second tick are held
 * only while a client uses the relay and for [HOLD_MS] after that. An unused Wi-Fi group, and then the
 * whole service, stops by itself; see [checkIdle].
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

    // Use of the relay, main thread only. Times are SystemClock.elapsedRealtime().
    private var holding = false
    private var lastUse = 0L
    private var wifiLastUse = 0L
    private var lastProxyBytes = 0L

    // The once-a-minute line of the diagnostics log.
    private var useTicks = 0
    private var loggedUp = 0L
    private var loggedDown = 0L
    private val idleAlarm = AlarmManager.OnAlarmListener { checkIdle() }
    private val idleCheck = Runnable { checkIdle() }
    private var stopNotice = NoticeCode.STOPPED

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground()
        app.pairing.clearDenials()
        log(LogLevel.INFO, "sharing started")
        tracker = CellularTracker(
            this,
            onDemand = { handler.post { touch() } },
            onChange = { network -> handler.post { onCellularChanged(network) } },
        )
        io = UpstreamIo(AndroidPlatform(tracker), app.logs)
        config = RelayConfig(Build.MODEL, app.pairing, app.logs)
        config.verbose = app.settings.state.value.verboseLog
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "atether:relay")
        if (BuildConfig.LOOPBACK_LISTENER) {
            loopback = runCatching {
                RelayListener(InetSocketAddress(InetAddress.getLoopbackAddress(), RELAY_PORT), app.logs, ::newSession).start()
            }.onFailure { log(LogLevel.WARN, "loopback listener: ${it.message}") }.getOrNull()
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        touch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSharing()
            ACTION_PAIR_DECISION -> app.pairing.decide(intent.getBooleanExtra(EXTRA_APPROVE, false))
            ACTION_WIFI_STOP -> {
                stopWifi()
                checkIdle()
            }
            ACTION_CHECK_IDLE -> checkIdle()
            ACTION_ACCESSORY -> {
                goForeground()
                touch()
                IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                    ?.let { attach(it, replace = true) }
            }
            ACTION_WIFI_START -> {
                goForeground()
                touch()
                attachExistingAccessory()
                startWifi()
            }
            else -> {
                goForeground()
                touch()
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
            val usb = usbSession === session
            if (usb) usbSession = null
            handler.post {
                if (usb) lastUse = SystemClock.elapsedRealtime() // time to plug the cable back in
                publish()
                checkIdle()
            }
        }
    }

    private fun newSession(link: Link): Session = Session(link, io, config, sessionListener).also {
        sessions.add(it)
        handler.post { touch() }
    }

    private fun newWifiSession(link: Link): Session = newSession(link).also { wifiSessions.add(it) }

    // ---- power ---------------------------------------------------------------------------------

    /** A client uses the relay. A USB link on which no host client has signed in does not count. */
    private fun inUse(): Boolean =
        sessions.any { it !== usbSession || it.isEstablished } || app.pairing.pending.value != null || (proxy?.clientCount ?: 0) > 0

    /** Something needs the relay now or is about to: holds the wake lock and the cellular network. */
    private fun touch() {
        if (stopping) return
        lastUse = SystemClock.elapsedRealtime()
        if (holding) return
        holding = true
        useTicks = 0
        cancelIdleCheck()
        app.power.restEnds()
        log(LogLevel.INFO, "awake: holding the wake lock and the cellular network; ${app.power.describe()}")
        wakeLock.acquire(WAKE_LOCK_MS)
        wifiLock?.acquire()
        tracker.start()
        handler.post(ticker)
    }

    /** Nobody has used the relay for a while: nothing here keeps the phone awake any more. */
    private fun standBy() {
        if (useTicks % 60 != 0) logUse()
        holding = false
        handler.removeCallbacks(ticker)
        tracker.release()
        wifiLock?.let { if (it.isHeld) it.release() }
        app.usage.flush()
        publish(0, 0)
        log(LogLevel.INFO, "standing by: wake lock and cellular network released")
        app.power.restBegins("standby")
        if (wakeLock.isHeld) wakeLock.release()
    }

    /**
     * Stops Wi-Fi sharing that no client has used for the time set by the user, and the service when
     * neither Wi-Fi sharing nor a USB link is left. An idle USB link costs nothing (a blocked read, and
     * the cable charges the phone), and the host client could not reopen the app on a phone that is
     * already in accessory mode, so it stays.
     */
    private fun checkIdle() {
        if (stopping) return
        cancelIdleCheck()
        val now = SystemClock.elapsedRealtime()
        var next: Long? = null
        val minutes = app.settings.state.value.wifiIdleMinutes
        if (wifi != null && minutes > 0) {
            val deadline = wifiLastUse + minutes * 60_000L
            if (now >= deadline) {
                log(LogLevel.INFO, "Wi-Fi sharing unused for $minutes min; stopping it")
                stopWifi()
                Notifications.wifiStopped(this, minutes)
            } else {
                next = deadline
            }
        }
        if (wifi == null && usbSession == null && !inUse()) {
            val deadline = lastUse + IDLE_STOP_MS
            if (now >= deadline) {
                log(LogLevel.INFO, "sharing unused; stopping")
                stopSharing()
                return
            }
            next = deadline
        }
        // While holding, the tick checks every second.
        if (next != null && !holding) {
            // The handler's clock stands still while the phone sleeps; the alarm wakes it, but may be late.
            handler.postDelayed(idleCheck, next - now)
            getSystemService(AlarmManager::class.java)
                .set(AlarmManager.ELAPSED_REALTIME_WAKEUP, next, "atether:idle", idleAlarm, handler)
        }
    }

    private fun cancelIdleCheck() {
        handler.removeCallbacks(idleCheck)
        getSystemService(AlarmManager::class.java).cancel(idleAlarm)
    }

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
                Intent.ACTION_SCREEN_ON -> log(LogLevel.INFO, "screen on")
                Intent.ACTION_SCREEN_OFF -> log(LogLevel.INFO, "screen off")
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    val idle = getSystemService(PowerManager::class.java).isDeviceIdleMode
                    log(LogLevel.INFO, if (idle) "phone enters Doze" else "phone leaves Doze")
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
        wifiLastUse = SystemClock.elapsedRealtime()
        lastProxyBytes = 0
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
            if (count != wifiDevices) log(LogLevel.INFO, "Wi-Fi devices: $count")
            if (count > wifiDevices) { // a device joined: be ready for its first connection
                wifiLastUse = SystemClock.elapsedRealtime()
                touch()
            }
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
            .apply {
                setReferenceCounted(false)
                if (holding) acquire()
            }
        wifiState = WifiState.ON
        publish()
    }

    private fun stopWifi() {
        if (wifi != null) log(LogLevel.INFO, "Wi-Fi sharing stops")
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
            if (holding && !stopping) handler.postDelayed(this, 1000)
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
        if (++useTicks % 60 == 0) logUse()

        val now = SystemClock.elapsedRealtime()
        // A device can keep proxy connections open for hours without using them, so there only traffic counts.
        val proxyBytes = proxy?.traffic?.let { it.upBytes + it.downBytes } ?: 0
        if (wifiSessions.isNotEmpty() || proxyBytes != lastProxyBytes) wifiLastUse = now
        lastProxyBytes = proxyBytes
        if (inUse()) lastUse = now
        if (!stopping && now - lastUse >= HOLD_MS) standBy()
        checkIdle()
    }

    /** What was relayed since the last such line. */
    private fun logUse() {
        val up = config.total.upBytes
        val down = config.total.downBytes
        val s = RelayState.status.value
        log(
            LogLevel.INFO,
            "use: up ${(up - loggedUp) / 1024} KB, down ${(down - loggedDown) / 1024} KB, ${io.flows.report()}; " +
                "usb ${if (s.usbHost != null) "in use" else if (s.usbLinked) "linked" else "none"}, " +
                "wifi ${s.wifiState.name.lowercase()} ${s.wifiDevices} devices ${s.wifiHosts.size} hosts ${s.proxyClients} proxy, " +
                "cellular ${if (tracker.network != null) "up" else "down"}; ${app.power.describe()}",
        )
        loggedUp = up
        loggedDown = down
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
            standby = !holding,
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
        if (holding) logUse()
        app.power.restEnds() // of a standby
        handler.removeCallbacksAndMessages(null)
        cancelIdleCheck()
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
        tracker.close()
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
        app.power.restBegins("sharing off")
        super.onDestroy()
    }

    private fun log(level: LogLevel, message: String) = app.logs.log(level, message)

    companion object {
        const val ACTION_START = "io.github.myungjoo.atether.START"
        const val ACTION_STOP = "io.github.myungjoo.atether.STOP"
        const val ACTION_ACCESSORY = "io.github.myungjoo.atether.ACCESSORY"
        const val ACTION_WIFI_START = "io.github.myungjoo.atether.WIFI_START"
        const val ACTION_WIFI_STOP = "io.github.myungjoo.atether.WIFI_STOP"
        /** The idle time for Wi-Fi sharing was changed. */
        const val ACTION_CHECK_IDLE = "io.github.myungjoo.atether.CHECK_IDLE"
        const val ACTION_PAIR_DECISION = "io.github.myungjoo.atether.PAIR_DECISION"
        const val EXTRA_APPROVE = "approve"
        private const val ACTION_USB_PERMISSION = "io.github.myungjoo.atether.USB_PERMISSION"
        const val ACCESSORY_MANUFACTURER = "ATether"
        const val RELAY_PORT = 28900
        const val PROXY_PORT = 28901
        private const val BIND_ATTEMPTS = 10
        private const val WAKE_LOCK_MS = 60 * 60 * 1000L
        /** How long the phone is kept awake and the cellular network up after the last use. */
        private const val HOLD_MS = 60_000L

        /** How long sharing stays on without a USB link, Wi-Fi sharing or a client. */
        private const val IDLE_STOP_MS = 2 * 60_000L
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
