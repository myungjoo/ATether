package io.github.myungjoo.atether.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import io.github.myungjoo.atether.relay.NoUpstreamException
import io.github.myungjoo.atether.relay.Platform
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors

/**
 * Holds a request for the cellular data network (requirement C-3) between [start] and [release], so it
 * stays up even while the phone is on Wi-Fi, and tracks whether it has IPv4 and IPv6. The request
 * keeps the modem from resting, so [RelayService] lets it go while no client uses the relay;
 * [await] brings it back and calls [onDemand].
 */
class CellularTracker(
    context: Context,
    private val onDemand: () -> Unit,
    private val onChange: (Network?) -> Unit,
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    // Guarded by lock, as are all changes of network.
    private val lock = Object()
    private var callback: Callback? = null
    private var waiters = 0
    private var closed = false

    @Volatile
    var network: Network? = null
        private set

    @Volatile
    var ipv4 = false
        private set

    @Volatile
    var ipv6 = false
        private set

    private inner class Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            synchronized(lock) {
                if (callback !== this) return
                cm.getLinkProperties(n)?.let(::updateFrom)
                network = n
                lock.notifyAll()
            }
            onChange(n)
        }

        override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
            if (n == network) updateFrom(lp)
        }

        override fun onLost(n: Network) {
            synchronized(lock) {
                if (callback !== this || n != network) return
                network = null
            }
            onChange(null)
        }
    }

    private fun updateFrom(lp: LinkProperties) {
        val addresses = lp.linkAddresses.map { it.address }
        ipv6 = addresses.any { it is Inet6Address && !it.isLinkLocalAddress && (it.address[0].toInt() and 0xFE) != 0xFC }
        // An IPv6-only network with 464XLAT still reaches IPv4 destinations through its NAT64 prefix.
        val nat64 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lp.nat64Prefix != null
        ipv4 = addresses.any { it is Inet4Address } || nat64 || !ipv6
    }

    fun start() = synchronized(lock) {
        if (callback != null || closed) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val c = Callback()
        callback = c
        cm.requestNetwork(request, c)
    }

    /** Requests the network if needed and waits up to [AWAIT_MS] for it. */
    fun await() {
        onDemand()
        if (network != null) return
        synchronized(lock) {
            start()
            waiters++
            try {
                val deadline = SystemClock.elapsedRealtime() + AWAIT_MS
                while (network == null && !closed) {
                    val left = deadline - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    lock.wait(left)
                }
            } finally {
                waiters--
            }
        }
    }

    /** Lets the network go, unless someone is waiting for it. */
    fun release() = synchronized(lock) {
        if (waiters == 0) drop()
    }

    /** Lets the network go for good. */
    fun close() = synchronized(lock) {
        closed = true
        drop()
        lock.notifyAll()
    }

    private fun drop() {
        callback?.let { c -> runCatching { cm.unregisterNetworkCallback(c) } }
        callback = null
        network = null
    }

    private companion object {
        const val AWAIT_MS = 5_000L
    }
}

/** The relay's upstream: every socket and DNS query goes over the cellular [Network]. */
class AndroidPlatform(private val tracker: CellularTracker) : Platform {
    private val dnsExecutor = Executors.newCachedThreadPool()

    private fun network(): Network = tracker.network ?: throw NoUpstreamException()

    override fun upstreamAvailable() = tracker.network != null

    override fun awaitUpstream() = tracker.await()

    override fun ipv4Available() = tracker.network != null && tracker.ipv4

    override fun ipv6Available() = tracker.network != null && tracker.ipv6

    override fun bind(channel: SocketChannel) = network().bindSocket(channel.socket())

    override fun bind(channel: DatagramChannel) = network().bindSocket(channel.socket())

    override fun resolve(host: String): List<InetAddress> = network().getAllByName(host).toList()

    override fun rawDnsQuery(query: ByteArray, callback: (ByteArray?) -> Unit) {
        val n = tracker.network ?: return callback(null)
        val answer = object : DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) = callback(answer)

            override fun onError(error: DnsResolver.DnsException) = callback(null)
        }
        // Errors, a malformed query included, arrive through onError.
        DnsResolver.getInstance().rawQuery(n, query, DnsResolver.FLAG_EMPTY, dnsExecutor, null, answer)
    }
}
