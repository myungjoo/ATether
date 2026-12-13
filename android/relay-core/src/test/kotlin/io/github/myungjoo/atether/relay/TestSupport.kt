package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.Auth
import io.github.myungjoo.atether.relay.proto.AuthStatus
import io.github.myungjoo.atether.relay.proto.ClientHello
import io.github.myungjoo.atether.relay.proto.Frame
import io.github.myungjoo.atether.relay.proto.FrameDecoder
import io.github.myungjoo.atether.relay.proto.FrameType
import io.github.myungjoo.atether.relay.proto.Frames
import io.github.myungjoo.atether.relay.proto.Protocol
import io.github.myungjoo.atether.relay.proto.ServerHello
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/** Platform for tests: loopback network, scripted name resolution and DNS answers. */
class FakePlatform : Platform {
    @Volatile var dnsAnswer: (ByteArray) -> ByteArray? = { it }
    @Volatile var resolveDelayMs = 0L
    @Volatile var available = true
    @Volatile var availableOnDemand = false

    override fun upstreamAvailable() = available
    override fun awaitUpstream() {
        if (availableOnDemand) available = true
    }
    override fun ipv4Available() = available
    override fun ipv6Available() = false
    override fun bind(channel: SocketChannel) {
        if (!available) throw NoUpstreamException()
    }
    override fun bind(channel: DatagramChannel) {
        if (!available) throw NoUpstreamException()
    }
    override fun resolve(host: String): List<InetAddress> {
        if (resolveDelayMs > 0) Thread.sleep(resolveDelayMs)
        if (host.endsWith(".invalid")) throw java.net.UnknownHostException(host)
        return listOf(InetAddress.getLoopbackAddress())
    }
    override fun rawDnsQuery(query: ByteArray, callback: (ByteArray?) -> Unit) {
        thread { callback(dnsAnswer(query)) }
    }
}

/** An in-memory link. The relay side is a [Link]; the test drives the host side. */
class MemoryLink(override val usbRules: Boolean = false, override val reusable: Boolean = usbRules) : Link {
    private val toRelay = LinkedBlockingQueue<ByteArray>()
    private val toHost = LinkedBlockingQueue<ByteArray>()
    private var pending: ByteArray? = null
    private var pendingOff = 0
    val writeSizes: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())

    override val name = "MEM"
    override val readSize = Protocol.USB_READ_SIZE

    @Volatile
    private var closed = false

    override fun read(buf: ByteArray): Int {
        var chunk = pending
        if (chunk == null) {
            chunk = toRelay.take()
            if (chunk.isEmpty()) {
                toRelay.put(chunk)
                return -1
            }
            pendingOff = 0
        }
        val n = minOf(buf.size, chunk.size - pendingOff)
        System.arraycopy(chunk, pendingOff, buf, 0, n)
        pendingOff += n
        pending = if (pendingOff == chunk.size) null else chunk
        return n
    }

    override fun write(buf: ByteArray, off: Int, len: Int) {
        if (closed) throw IOException("closed")
        writeSizes.add(len)
        toHost.put(buf.copyOfRange(off, off + len))
    }

    override fun close() {
        closed = true
        toRelay.put(ByteArray(0))
    }

    /** Host side: bytes to the relay. */
    fun hostWrite(bytes: ByteArray) = toRelay.put(bytes)

    /** Host side: next bytes from the relay, or null after [timeoutMs]. */
    fun hostRead(timeoutMs: Long): ByteArray? = toHost.poll(timeoutMs, TimeUnit.MILLISECONDS)
}

/** The host end of a test session: sends frames, waits for frames. */
class TestHost(val link: MemoryLink) {
    private val decoder = FrameDecoder()
    private val frames = ArrayDeque<Frame>()
    val clientId = ByteArray(16) { (0xA0 + it).toByte() }
    val secret = ByteArray(32) { (it + 1).toByte() }
    val clientNonce = ByteArray(32) { 0x11 }
    var serverHello: ServerHello? = null

    fun send(type: Int, id: Int = 0, payload: ByteArray = ByteArray(0)) = link.hostWrite(Frames.encode(type, id, payload))

    fun sendRaw(bytes: ByteArray) = link.hostWrite(bytes)

    /** Next frame (PAD skipped) or null after [timeoutMs]. */
    fun next(timeoutMs: Long = 5000): Frame? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            while (frames.isNotEmpty()) {
                val f = frames.removeFirst()
                if (f.type != FrameType.PAD) return f
            }
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            val bytes = link.hostRead(left) ?: return null
            decoder.feed(bytes, 0, bytes.size) { frames.addLast(it) }
        }
    }

    /** Waits for a frame of [type], skipping others for which [skip] is true. */
    fun expect(type: Int, timeoutMs: Long = 5000, skip: (Frame) -> Boolean = { true }): Frame {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val f = next(deadline - System.currentTimeMillis())
                ?: throw AssertionError("timed out waiting for frame 0x${type.toString(16)}")
            if (f.type == type) return f
            if (!skip(f)) fail("unexpected frame 0x${f.type.toString(16)} while waiting for 0x${type.toString(16)}")
        }
    }

    fun hello(name: String = "test-host") {
        sendRaw(Protocol.SYNC + Frames.encode(FrameType.CLIENT_HELLO, 0, ClientHello(1, clientId, clientNonce, name).encode()))
        serverHello = ServerHello.parse(expect(FrameType.SERVER_HELLO).payload)
    }

    fun authenticate(): Int {
        val sh = serverHello!!
        send(FrameType.AUTH, payload = Auth.proof(secret, clientId, clientNonce, sh.serverNonce))
        return expect(FrameType.AUTH_RESULT).payload[0].toInt()
    }

    /** Pairs through an auto-approving store, then returns the final AUTH_RESULT status. */
    fun pair(): Int {
        send(FrameType.PAIR, payload = secret)
        var status = expect(FrameType.AUTH_RESULT).payload[0].toInt()
        if (status == AuthStatus.PENDING) status = expect(FrameType.AUTH_RESULT).payload[0].toInt()
        return status
    }

    fun establish() {
        hello()
        assertEquals(AuthStatus.ACCEPTED, pair())
    }
}

/** A TCP echo server on loopback; echoes until EOF, then closes its side. */
class EchoServer : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort
    val address get() = InetSocketAddress(InetAddress.getLoopbackAddress(), port)

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    s.use {
                        val buf = ByteArray(65536)
                        val input = it.getInputStream()
                        val output = it.getOutputStream()
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                        }
                        it.shutdownOutput()
                    }
                }
            }
        }
    }

    override fun close() = server.close()
}
