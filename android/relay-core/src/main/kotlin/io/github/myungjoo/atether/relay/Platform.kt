package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.OpenStatus
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel

/** Access to the upstream network. On Android this is the cellular network (requirement C-3). */
interface Platform {
    fun upstreamAvailable(): Boolean

    /**
     * A client is about to need the upstream network: brings it up if it was let go while nothing used
     * it, and waits a few seconds for it. Blocking; not for the I/O thread.
     */
    fun awaitUpstream() = Unit

    fun ipv4Available(): Boolean

    fun ipv6Available(): Boolean

    /** Binds an unconnected channel to the upstream network; throws [NoUpstreamException] without one. */
    @Throws(IOException::class)
    fun bind(channel: SocketChannel)

    @Throws(IOException::class)
    fun bind(channel: DatagramChannel)

    /** Resolves a name over the upstream network. Blocking. */
    @Throws(IOException::class)
    fun resolve(host: String): List<InetAddress>

    /** Sends a DNS query (wire format) over the upstream network; [callback] gets the response or null. */
    fun rawDnsQuery(query: ByteArray, callback: (ByteArray?) -> Unit)
}

class NoUpstreamException : IOException("no upstream network")

/** A short name of an [OpenStatus] for the log. */
internal fun openStatusName(status: Int): String = when (status) {
    OpenStatus.NETWORK_UNREACHABLE -> "no-network"
    OpenStatus.HOST_UNREACHABLE -> "unreachable"
    OpenStatus.REFUSED -> "refused"
    OpenStatus.TIMED_OUT -> "timeout"
    OpenStatus.NAME_FAILED -> "name"
    OpenStatus.NOT_ALLOWED -> "too-many"
    else -> "other"
}

/** Maps a connect or resolve failure to an OPEN_RESULT status (protocol §4). */
fun openStatusFor(e: Throwable): Int {
    val msg = e.message.orEmpty()
    return when {
        e is NoUpstreamException -> OpenStatus.NETWORK_UNREACHABLE
        e is UnknownHostException -> OpenStatus.NAME_FAILED
        e is SocketTimeoutException || "ETIMEDOUT" in msg || "timed out" in msg -> OpenStatus.TIMED_OUT
        "ENETUNREACH" in msg || "Network is unreachable" in msg -> OpenStatus.NETWORK_UNREACHABLE
        e is NoRouteToHostException || "EHOSTUNREACH" in msg || "No route to host" in msg -> OpenStatus.HOST_UNREACHABLE
        e is ConnectException || "ECONNREFUSED" in msg || "refused" in msg -> OpenStatus.REFUSED
        else -> OpenStatus.FAILURE
    }
}
