package io.github.myungjoo.atether.relay.jvm

import io.github.myungjoo.atether.relay.Platform
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Platform for the desktop JVM (dev server, tests): the default network, and raw DNS queries sent to
 * [dnsServer] over UDP.
 */
class JvmPlatform(private val dnsServer: InetSocketAddress) : Platform {
    private val dnsPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "atether-dns").apply { isDaemon = true }
    }

    override fun upstreamAvailable() = true

    override fun ipv4Available() = hasAddress { it is Inet4Address }

    override fun ipv6Available() = hasAddress { it is Inet6Address && !it.isLinkLocalAddress && !it.isSiteLocalAddress }

    private fun hasAddress(match: (InetAddress) -> Boolean): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().any { nif ->
            nif.isUp && !nif.isLoopback && nif.inetAddresses.toList().any(match)
        }
    }.getOrDefault(false)

    override fun bind(channel: SocketChannel) = Unit

    override fun bind(channel: DatagramChannel) = Unit

    override fun resolve(host: String): List<InetAddress> = InetAddress.getAllByName(host).toList()

    override fun rawDnsQuery(query: ByteArray, callback: (ByteArray?) -> Unit) {
        dnsPool.execute { callback(udpQuery(query)) }
    }

    private fun udpQuery(query: ByteArray): ByteArray? {
        if (query.size < 2) return null
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 5000
                socket.send(DatagramPacket(query, query.size, dnsServer))
                val buf = ByteArray(65535)
                var answer: ByteArray? = null
                while (answer == null) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    // Accept only the answer to this query (same DNS message id).
                    if (packet.length >= 2 && buf[0] == query[0] && buf[1] == query[1]) answer = buf.copyOf(packet.length)
                }
                answer
            }
        } catch (e: IOException) {
            null
        }
    }
}
