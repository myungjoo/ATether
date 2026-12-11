package io.github.myungjoo.atether.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import io.github.myungjoo.atether.relay.NoUpstreamException
import io.github.myungjoo.atether.relay.Platform
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors

/**
 * Keeps a request for the cellular data network (requirement C-3), so it stays up even while the
 * phone is on Wi-Fi, and tracks whether it has IPv4 and IPv6.
 */
class CellularTracker(context: Context, private val onChange: (Network?) -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    @Volatile
    var network: Network? = null
        private set

    @Volatile
    var ipv4 = false
        private set

    @Volatile
    var ipv6 = false
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            network = n
            cm.getLinkProperties(n)?.let(::updateFrom)
            onChange(n)
        }

        override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
            if (n == network) updateFrom(lp)
        }

        override fun onLost(n: Network) {
            if (n == network) {
                network = null
                onChange(null)
            }
        }
    }

    private fun updateFrom(lp: LinkProperties) {
        val addresses = lp.linkAddresses.map { it.address }
        ipv6 = addresses.any { it is Inet6Address && !it.isLinkLocalAddress && (it.address[0].toInt() and 0xFE) != 0xFC }
        // An IPv6-only network with 464XLAT still reaches IPv4 destinations through its NAT64 prefix.
        val nat64 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lp.nat64Prefix != null
        ipv4 = addresses.any { it is Inet4Address } || nat64 || !ipv6
    }

    fun start() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.requestNetwork(request, callback)
    }

    fun stop() {
        runCatching { cm.unregisterNetworkCallback(callback) }
        network = null
    }
}

/** The relay's upstream: every socket and DNS query goes over the cellular [Network]. */
class AndroidPlatform(private val tracker: CellularTracker) : Platform {
    private val dnsExecutor = Executors.newCachedThreadPool()

    private fun network(): Network = tracker.network ?: throw NoUpstreamException()

    override fun upstreamAvailable() = tracker.network != null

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
