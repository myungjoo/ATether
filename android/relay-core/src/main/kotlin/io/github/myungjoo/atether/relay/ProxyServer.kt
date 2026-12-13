package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.OpenStatus
import io.github.myungjoo.atether.relay.proto.Protocol
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

data class ProxyCredentials(val username: String, val password: String)

/**
 * Proxy for Wi-Fi clients that run no host client (FR-W4): HTTP proxy (CONNECT and absolute-URI
 * requests), SOCKS5 CONNECT (detected by the first byte 0x05), and `GET /proxy.pac`.
 *
 * The handshake runs on a worker thread with blocking I/O; the connected pair is then handed to the
 * [UpstreamIo] selector. TCP only.
 */
class ProxyServer(
    private val io: UpstreamIo,
    bind: InetSocketAddress,
    private val advertisedHost: String,
    private val credentials: () -> ProxyCredentials?,
    private val log: RelayLog,
    total: TrafficCounter,
) : Closeable {
    val traffic = TrafficCounter(total)
    private val server: ServerSocketChannel = ServerSocketChannel.open().apply { bind(bind) }
    private val clients = ConcurrentHashMap<InetAddress, AtomicInteger>()
    private val splices: MutableSet<Splice> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var closed = false

    val localPort: Int get() = (server.localAddress as InetSocketAddress).port

    /** Number of devices with at least one open proxied connection. */
    val clientCount: Int get() = clients.size

    val pacUrl: String get() = "http://$advertisedHost:$localPort/proxy.pac"

    fun start(): ProxyServer {
        thread(name = "atether-proxy-accept", isDaemon = true) { acceptLoop() }
        return this
    }

    private fun acceptLoop() {
        while (!closed) {
            val ch = try {
                server.accept()
            } catch (e: IOException) {
                if (!closed) log.log(LogLevel.WARN, "proxy listener: ${e.message}")
                break
            }
            try {
                io.blocking.execute { handle(ch) }
            } catch (e: Exception) {
                runCatching { ch.close() }
            }
        }
    }

    private class Connected(val upstream: SocketChannel, val initial: ByteArray)

    private fun handle(client: SocketChannel) {
        val timeout = io.timer.schedule({ runCatching { client.close() } }, HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        try {
            val peer = (client.remoteAddress as InetSocketAddress).address
            val input = ChannelInput(client)
            val connected = if (input.peek() == 0x05) socks5(client, input) else http(client, input)
            timeout.cancel(false)
            if (connected == null) {
                client.close()
                return
            }
            clients.computeIfAbsent(peer) { AtomicInteger() }.incrementAndGet()
            io.post {
                val splice = Splice(io, client, connected.upstream, connected.initial, traffic) { s ->
                    splices.remove(s)
                    io.flows.closed()
                    clients.computeIfPresent(peer) { _, c -> if (c.decrementAndGet() <= 0) null else c }
                }
                splices.add(splice)
                io.flows.opened()
                splice.start()
            }
        } catch (e: Exception) {
            timeout.cancel(false)
            runCatching { client.close() }
        }
    }

    // ---- HTTP ----------------------------------------------------------------------------------

    private fun http(client: SocketChannel, input: ChannelInput): Connected? {
        val lines = input.httpHeader().split("\r\n")
        val parts = lines[0].split(' ')
        if (parts.size != 3) return replyHttp(client, 400, "Bad Request")
        val (method, target, version) = parts
        val headers = lines.drop(1).filter { it.isNotEmpty() }
        if (method == "GET" && (target == "/proxy.pac" || target == "/wpad.dat")) {
            servePac(client)
            return null
        }
        if (!httpAuthorized(headers)) return replyHttp(client, 407, "Proxy Authentication Required")
        if (method == "CONNECT") {
            val (host, port) = splitHostPort(target, 443) ?: return replyHttp(client, 400, "Bad Request")
            val upstream = try {
                connect(host, port)
            } catch (e: Exception) {
                return replyHttpFailure(client, e)
            }
            client.writeFully("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            return Connected(upstream, input.leftover())
        }
        if (target.startsWith("http://", ignoreCase = true)) {
            val rest = target.substring(7)
            val slash = rest.indexOf('/')
            val authority = if (slash < 0) rest else rest.substring(0, slash)
            val path = if (slash < 0) "/" else rest.substring(slash)
            val (host, port) = splitHostPort(authority, 80) ?: return replyHttp(client, 400, "Bad Request")
            val upstream = try {
                connect(host, port)
            } catch (e: Exception) {
                return replyHttpFailure(client, e)
            }
            // One request per connection: forward the request in origin form and let the server close.
            val request = StringBuilder("$method $path $version\r\n")
            for (h in headers) {
                if (h.substringBefore(':').trim().lowercase() !in HOP_BY_HOP) request.append(h).append("\r\n")
            }
            request.append("Connection: close\r\n\r\n")
            return Connected(upstream, request.toString().toByteArray(Charsets.ISO_8859_1) + input.leftover())
        }
        return replyHttp(client, 400, "Bad Request")
    }

    private fun httpAuthorized(headers: List<String>): Boolean {
        val creds = credentials() ?: return true
        val value = headers.firstOrNull { it.substringBefore(':').trim().equals("proxy-authorization", true) }
            ?.substringAfter(':')?.trim() ?: return false
        if (!value.startsWith("Basic ", ignoreCase = true)) return false
        val decoded = try {
            String(Base64.getDecoder().decode(value.substring(6).trim()), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return secureEquals(decoded, "${creds.username}:${creds.password}")
    }

    private fun servePac(client: SocketChannel) {
        val body = """
            function FindProxyForURL(url, host) {
              if (isPlainHostName(host) || host == "$advertisedHost" || shExpMatch(host, "*.local")) return "DIRECT";
              return "PROXY $advertisedHost:$localPort";
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/x-ns-proxy-autoconfig\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        client.writeFully(head.toByteArray(Charsets.ISO_8859_1) + body)
    }

    private fun replyHttpFailure(client: SocketChannel, e: Exception): Connected? = when (openStatusFor(e)) {
        OpenStatus.TIMED_OUT -> replyHttp(client, 504, "Gateway Timeout")
        OpenStatus.NETWORK_UNREACHABLE -> replyHttp(client, 503, "Service Unavailable")
        else -> replyHttp(client, 502, "Bad Gateway")
    }

    private fun replyHttp(client: SocketChannel, code: Int, reason: String): Connected? {
        val extra = if (code == 407) "Proxy-Authenticate: Basic realm=\"ATether\"\r\n" else ""
        val text = "HTTP/1.1 $code $reason\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n"
        runCatching { client.writeFully(text.toByteArray(Charsets.ISO_8859_1)) }
        return null
    }

    // ---- SOCKS5 --------------------------------------------------------------------------------

    private fun socks5(client: SocketChannel, input: ChannelInput): Connected? {
        input.u8() // version 5
        val methods = input.bytes(input.u8())
        val creds = credentials()
        val method = if (creds != null) SOCKS_USERPASS else SOCKS_NO_AUTH
        if (methods.none { (it.toInt() and 0xFF) == method }) {
            client.writeFully(byteArrayOf(5, 0xFF.toByte()))
            return null
        }
        client.writeFully(byteArrayOf(5, method.toByte()))
        if (creds != null) {
            if (input.u8() != 1) return null
            val user = String(input.bytes(input.u8()), Charsets.UTF_8)
            val pass = String(input.bytes(input.u8()), Charsets.UTF_8)
            val ok = secureEquals("$user:$pass", "${creds.username}:${creds.password}")
            client.writeFully(byteArrayOf(1, if (ok) 0 else 1))
            if (!ok) return null
        }
        if (input.u8() != 5) return null
        val cmd = input.u8()
        input.u8() // reserved
        val host = when (input.u8()) {
            1 -> InetAddress.getByAddress(input.bytes(4)).hostAddress
            4 -> InetAddress.getByAddress(input.bytes(16)).hostAddress
            3 -> String(input.bytes(input.u8()), Charsets.US_ASCII)
            else -> return socksReply(client, 8)
        }
        val port = (input.u8() shl 8) or input.u8()
        if (cmd != 1) return socksReply(client, 7)
        val upstream = try {
            connect(host, port)
        } catch (e: Exception) {
            return socksReply(client, socksCode(openStatusFor(e)))
        }
        socksReply(client, 0)
        return Connected(upstream, input.leftover())
    }

    private fun socksReply(client: SocketChannel, code: Int): Connected? {
        runCatching { client.writeFully(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)) }
        return null
    }

    private fun socksCode(status: Int): Int = when (status) {
        OpenStatus.NETWORK_UNREACHABLE -> 3
        OpenStatus.HOST_UNREACHABLE, OpenStatus.NAME_FAILED, OpenStatus.TIMED_OUT -> 4
        OpenStatus.REFUSED -> 5
        else -> 1
    }

    // ---- common --------------------------------------------------------------------------------

    private fun connect(host: String, port: Int): SocketChannel {
        io.platform.awaitUpstream()
        val addresses = literalAddress(host)?.let { listOf(it) } ?: io.platform.resolve(host)
        var last: Exception = UnknownHostException(host)
        for (address in addresses) {
            val ch = SocketChannel.open()
            try {
                io.platform.bind(ch)
                ch.socket().connect(InetSocketAddress(address, port), Protocol.CONNECT_TIMEOUT_MS.toInt())
                ch.socket().tcpNoDelay = true
                return ch
            } catch (e: IOException) {
                last = e
                runCatching { ch.close() }
            }
        }
        io.flows.failed("proxy-" + openStatusName(openStatusFor(last)))
        throw last
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        io.post { for (s in splices.toList()) s.close() }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val SOCKS_NO_AUTH = 0x00
        private const val SOCKS_USERPASS = 0x02
        private val HOP_BY_HOP = setOf("proxy-authorization", "proxy-connection", "connection", "keep-alive")
        private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        private fun literalAddress(host: String): InetAddress? =
            if (IPV4_LITERAL.matches(host) || ':' in host) InetAddress.getByName(host) else null

        /** Splits "host:port", "[v6]:port" or a bare host. */
        internal fun splitHostPort(text: String, defaultPort: Int): Pair<String, Int>? {
            val host: String
            val portText: String?
            if (text.startsWith("[")) {
                val end = text.indexOf(']')
                if (end < 0) return null
                host = text.substring(1, end)
                portText = text.substring(end + 1).removePrefix(":").ifEmpty { null }
            } else if (text.count { it == ':' } == 1) {
                host = text.substringBefore(':')
                portText = text.substringAfter(':')
            } else {
                host = text
                portText = null
            }
            val port = portText?.toIntOrNull() ?: if (portText == null) defaultPort else return null
            if (host.isEmpty() || port !in 1..65535) return null
            return host to port
        }

        private fun secureEquals(a: String, b: String) =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
}

private fun SocketChannel.writeFully(bytes: ByteArray) {
    val buf = ByteBuffer.wrap(bytes)
    while (buf.hasRemaining()) write(buf)
}

/** Buffered reads from a blocking channel during a proxy handshake. */
private class ChannelInput(private val ch: SocketChannel) {
    private val buf = ByteBuffer.allocate(16384)
    private var pos = 0

    private fun available() = buf.position() - pos

    private fun need(n: Int) {
        while (available() < n) {
            if (!buf.hasRemaining()) throw IOException("request too large")
            if (ch.read(buf) < 0) throw EOFException()
        }
    }

    fun peek(): Int {
        need(1)
        return buf.get(pos).toInt() and 0xFF
    }

    fun u8(): Int {
        need(1)
        return buf.get(pos++).toInt() and 0xFF
    }

    fun bytes(n: Int): ByteArray {
        need(n)
        val out = ByteArray(n) { buf.get(pos + it) }
        pos += n
        return out
    }

    fun leftover(): ByteArray = bytes(available())

    /** Reads up to the blank line and returns the header lines (request line first). */
    fun httpHeader(): String {
        while (true) {
            for (i in pos..buf.position() - 4) {
                if (buf.get(i) == CR && buf.get(i + 1) == LF && buf.get(i + 2) == CR && buf.get(i + 3) == LF) {
                    val text = String(bytes(i - pos), Charsets.ISO_8859_1)
                    pos += 4
                    return text
                }
            }
            if (!buf.hasRemaining()) throw IOException("header too large")
            if (ch.read(buf) < 0) throw EOFException()
        }
    }

    companion object {
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
    }
}

/** Copies bytes both ways between a proxy client and its upstream connection, on the I/O thread. */
internal class Splice(
    private val io: UpstreamIo,
    private val client: SocketChannel,
    private val upstream: SocketChannel,
    initial: ByteArray,
    private val counter: TrafficCounter,
    private val onClosed: (Splice) -> Unit,
) : IoHandler {
    private val c2u: ByteBuffer = ByteBuffer.allocate(maxOf(BUFFER, initial.size)).put(initial)
    private val u2c: ByteBuffer = ByteBuffer.allocate(BUFFER)
    private var clientEof = false
    private var upstreamEof = false
    private var upstreamShut = false
    private var clientShut = false
    private var clientKey: SelectionKey? = null
    private var upstreamKey: SelectionKey? = null
    private var closed = false

    fun start() {
        try {
            client.configureBlocking(false)
            upstream.configureBlocking(false)
            clientKey = io.register(client, 0, this)
            upstreamKey = io.register(upstream, 0, this)
            pump()
        } catch (e: IOException) {
            close()
        }
    }

    override fun onReady(key: SelectionKey) = pump()

    override fun onFailure(e: Throwable) = close()

    private fun pump() {
        if (closed) return
        try {
            if (!clientEof && c2u.hasRemaining() && client.read(c2u) < 0) clientEof = true
            if (c2u.position() > 0) {
                c2u.flip()
                val n = upstream.write(c2u)
                c2u.compact()
                counter.add(n.toLong(), 0)
            }
            if (clientEof && c2u.position() == 0 && !upstreamShut) {
                upstream.shutdownOutput()
                upstreamShut = true
            }
            if (!upstreamEof && u2c.hasRemaining()) {
                val n = upstream.read(u2c)
                if (n < 0) upstreamEof = true else counter.add(0, n.toLong())
            }
            if (u2c.position() > 0) {
                u2c.flip()
                client.write(u2c)
                u2c.compact()
            }
            if (upstreamEof && u2c.position() == 0 && !clientShut) {
                client.shutdownOutput()
                clientShut = true
            }
        } catch (e: IOException) {
            close()
            return
        }
        if (upstreamShut && clientShut) {
            close()
            return
        }
        val clientOps = (if (!clientEof && c2u.hasRemaining()) SelectionKey.OP_READ else 0) or
            (if (u2c.position() > 0) SelectionKey.OP_WRITE else 0)
        val upstreamOps = (if (!upstreamEof && u2c.hasRemaining()) SelectionKey.OP_READ else 0) or
            (if (c2u.position() > 0) SelectionKey.OP_WRITE else 0)
        clientKey?.interestOps(clientOps)
        upstreamKey?.interestOps(upstreamOps)
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { client.close() }
        runCatching { upstream.close() }
        onClosed(this)
    }

    companion object {
        private const val BUFFER = 65536
    }
}
