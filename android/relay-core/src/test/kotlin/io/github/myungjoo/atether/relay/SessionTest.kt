package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.Auth
import io.github.myungjoo.atether.relay.proto.AuthStatus
import io.github.myungjoo.atether.relay.proto.Bytes
import io.github.myungjoo.atether.relay.proto.Caps
import io.github.myungjoo.atether.relay.proto.FrameType
import io.github.myungjoo.atether.relay.proto.Frames
import io.github.myungjoo.atether.relay.proto.Host
import io.github.myungjoo.atether.relay.proto.OpenRequest
import io.github.myungjoo.atether.relay.proto.OpenStatus
import io.github.myungjoo.atether.relay.proto.PayloadReader
import io.github.myungjoo.atether.relay.proto.Proto
import io.github.myungjoo.atether.relay.proto.Protocol
import io.github.myungjoo.atether.relay.proto.ResetReason
import io.github.myungjoo.atether.relay.proto.Target
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {
    private val platform = FakePlatform()
    private val io = UpstreamIo(platform, RelayLog { _, _ -> })
    private val sessions = mutableListOf<Session>()

    @After
    fun tearDown() {
        sessions.forEach { it.stop() }
        io.close()
    }

    private fun start(store: PairingStore = MemoryPairingStore(autoApprove = true), usb: Boolean = false): TestHost {
        val link = MemoryLink(usbRules = usb)
        val session = Session(link, io, RelayConfig("test-phone", store, RelayLog { _, _ -> }))
        sessions.add(session)
        session.start()
        return TestHost(link)
    }

    private fun TestHost.open(id: Int, proto: Int, target: Target, window: Long = Protocol.DEFAULT_WINDOW.toLong()): Pair<Int, Long> {
        send(FrameType.OPEN, id, OpenRequest(proto, target, window).encode())
        val r = PayloadReader(expect(FrameType.OPEN_RESULT).payload)
        return r.u8() to r.u32()
    }

    private fun loopback(port: Int) = Target(Host.Ip(InetAddress.getLoopbackAddress()), port)

    /** Collects DATA payload bytes of stream [id] until [bytes] arrived or nothing came for [quietMs]. */
    private fun TestHost.collect(id: Int, bytes: Int, quietMs: Long = 1000): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < bytes) {
            val f = next(quietMs) ?: break
            if (f.type == FrameType.DATA && f.id == id) out.write(f.payload)
        }
        return out.toByteArray()
    }

    @Test
    fun knownClientAuthenticates() {
        val store = MemoryPairingStore(autoApprove = false)
        val host = start(store)
        store.store(host.clientId, "test-host", host.secret)
        host.hello()
        val sh = host.serverHello!!
        assertTrue(sh.known)
        assertEquals(0, sh.status)
        assertEquals(Caps.IPV4 or Caps.UDP or Caps.DNS, sh.caps)
        assertEquals("test-phone", sh.name)
        assertEquals(AuthStatus.ACCEPTED, host.authenticate())
    }

    @Test
    fun wrongProofIsRejectedAndPairingFollows() {
        val host = start()
        host.hello()
        assertEquals(false, host.serverHello!!.known)
        host.send(FrameType.AUTH, payload = ByteArray(32))
        assertEquals(AuthStatus.UNKNOWN, host.expect(FrameType.AUTH_RESULT).payload[0].toInt())
        assertEquals(AuthStatus.ACCEPTED, host.pair())
    }

    private class ManualStore : PairingStore {
        val requests = LinkedBlockingQueue<Pair<PairingRequest, (Boolean) -> Unit>>()
        val stored = mutableListOf<String>()
        override fun secretFor(clientId: ByteArray): ByteArray? = null
        override fun requestApproval(request: PairingRequest, decide: (Boolean) -> Unit) {
            requests.put(request to decide)
        }
        override fun cancelApproval(request: PairingRequest) = Unit
        override fun store(clientId: ByteArray, name: String, secret: ByteArray) {
            stored.add(name)
        }
    }

    @Test
    fun pairingApprovedAndDenied() {
        for (approve in listOf(true, false)) {
            val store = ManualStore()
            val host = start(store)
            host.hello("pc-$approve")
            host.send(FrameType.PAIR, payload = host.secret)
            assertEquals(AuthStatus.PENDING, host.expect(FrameType.AUTH_RESULT).payload[0].toInt())
            val (request, decide) = store.requests.poll(5, TimeUnit.SECONDS)!!
            assertEquals("pc-$approve", request.name)
            assertEquals(Auth.pairingCode(host.secret, host.clientNonce, host.serverHello!!.serverNonce), request.code)
            decide(approve)
            val expected = if (approve) AuthStatus.ACCEPTED else AuthStatus.DENIED
            assertEquals(expected, host.expect(FrameType.AUTH_RESULT).payload[0].toInt())
            assertEquals(if (approve) listOf("pc-true") else emptyList<String>(), store.stored)
        }
    }

    @Test
    fun framesBeforeAuthenticationAreIgnored() {
        val host = start()
        host.hello()
        host.send(FrameType.OPEN, 1, OpenRequest(Proto.TCP, loopback(9), 1000).encode())
        host.send(FrameType.PING, payload = byteArrayOf(9))
        val f = host.expect(FrameType.PONG, skip = { false })
        assertArrayEquals(byteArrayOf(9), f.payload)
    }

    @Test
    fun tcpRelayWithHalfClose() {
        EchoServer().use { echo ->
            val host = start()
            host.establish()
            assertEquals(OpenStatus.OK to Protocol.DEFAULT_WINDOW.toLong(), host.open(1, Proto.TCP, loopback(echo.port)))
            host.send(FrameType.DATA, 1, "hello".toByteArray())
            assertArrayEquals("hello".toByteArray(), host.collect(1, 5))
            host.send(FrameType.FIN, 1)
            host.expect(FrameType.FIN)
        }
    }

    @Test
    fun domainTargetsAreResolvedOnThePhone() {
        EchoServer().use { echo ->
            val host = start()
            host.establish()
            assertEquals(OpenStatus.OK, host.open(1, Proto.TCP, Target(Host.Domain("echo.test"), echo.port)).first)
            assertEquals(OpenStatus.NAME_FAILED, host.open(2, Proto.TCP, Target(Host.Domain("nothing.invalid"), 80)).first)
        }
    }

    @Test
    fun noUpstreamGivesNetworkUnreachable() {
        val host = start()
        host.establish()
        platform.available = false
        assertEquals(OpenStatus.NETWORK_UNREACHABLE, host.open(1, Proto.TCP, loopback(9)).first)
    }

    @Test
    fun relayRespectsHostWindow() {
        val total = 1 shl 20
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                server.accept().use { it.getOutputStream().write(ByteArray(total)) }
            }
            val host = start(usb = true)
            host.establish()
            assertEquals(OpenStatus.OK, host.open(1, Proto.TCP, loopback(server.localPort), window = 65536).first)
            assertEquals(65536, host.collect(1, total, quietMs = 1000).size)
            host.send(FrameType.WINDOW, 1, Bytes.u32(100000))
            assertEquals(100000, host.collect(1, total, quietMs = 1000).size)
            // USB transfer rule (protocol §7): no write over 16384 bytes or on a 512-byte boundary.
            for (size in host.link.writeSizes) {
                assertTrue("write of $size", size <= Protocol.USB_MAX_WRITE && size % Protocol.USB_PACKET_ALIGN != 0)
            }
        }
    }

    @Test
    fun hostExceedingCreditIsReset() {
        platform.resolveDelayMs = 2000 // the stream stays unconnected, so nothing is written upstream
        val host = start()
        host.establish()
        host.send(FrameType.OPEN, 1, OpenRequest(Proto.TCP, Target(Host.Domain("slow.test"), 9), 65536).encode())
        repeat(Protocol.DEFAULT_WINDOW / Protocol.MAX_DATA) { host.send(FrameType.DATA, 1, ByteArray(Protocol.MAX_DATA)) }
        host.send(FrameType.DATA, 1, ByteArray(1))
        val reset = host.expect(FrameType.RESET)
        assertEquals(1, reset.id)
        assertEquals(ResetReason.PROTOCOL, reset.payload[0].toInt())
    }

    @Test
    fun udpEcho() {
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { socket ->
            thread(isDaemon = true) {
                val buf = ByteArray(2048)
                while (!socket.isClosed) {
                    val p = DatagramPacket(buf, buf.size)
                    runCatching { socket.receive(p) }.onFailure { return@thread }
                    socket.send(DatagramPacket(buf, p.length, p.socketAddress))
                }
            }
            val host = start()
            host.establish()
            assertEquals(OpenStatus.OK to 0L, host.open(1, Proto.UDP, loopback(socket.localPort), window = 0))
            host.send(FrameType.DATA, 1, "ping".toByteArray())
            assertArrayEquals("ping".toByteArray(), host.expect(FrameType.DATA).payload)
        }
    }

    @Test
    fun dnsQueries() {
        platform.dnsAnswer = { q -> if (q[0] == 0.toByte()) null else q.reversedArray() }
        val host = start()
        host.establish()
        host.send(FrameType.DNS_QUERY, 42, byteArrayOf(1, 2, 3))
        val ok = host.expect(FrameType.DNS_RESPONSE)
        assertEquals(42, ok.id)
        assertArrayEquals(byteArrayOf(3, 2, 1), ok.payload)
        host.send(FrameType.DNS_QUERY, 43, byteArrayOf(0, 2, 3))
        val failed = host.expect(FrameType.DNS_RESPONSE)
        assertEquals(43, failed.id)
        assertEquals(0, failed.payload.size)
    }

    @Test
    fun usbWriteEndingOnPacketBoundaryGetsPad() {
        platform.dnsAnswer = { ByteArray(512 - Protocol.HEADER_SIZE) }
        val host = start(usb = true)
        host.establish()
        host.link.writeSizes.clear()
        host.send(FrameType.DNS_QUERY, 1, byteArrayOf(1, 2))
        assertEquals(512 - Protocol.HEADER_SIZE, host.expect(FrameType.DNS_RESPONSE).payload.size)
        assertEquals(listOf(520), host.link.writeSizes.toList())
    }

    @Test
    fun garbageBeforeHelloIsSkipped() {
        val host = start()
        host.sendRaw(ByteArray(1000) { (it * 7).toByte() })
        host.establish()
    }

    @Test
    fun framingErrorSendsGoawayAndResyncs() {
        val host = start(usb = true)
        host.establish()
        host.send(FrameType.WINDOW, 1, byteArrayOf(1, 2, 3)) // malformed payload
        val goaway = host.expect(FrameType.GOAWAY)
        assertEquals(1, goaway.payload[0].toInt())
        host.establish()
    }

    @Test
    fun clientHelloMidSessionStartsOver() {
        EchoServer().use { echo ->
            val host = start(usb = true)
            host.establish()
            assertEquals(OpenStatus.OK, host.open(1, Proto.TCP, loopback(echo.port)).first)
            host.establish()
            // Stream ids start again in the new session.
            assertEquals(OpenStatus.OK, host.open(1, Proto.TCP, loopback(echo.port)).first)
            host.send(FrameType.DATA, 1, "again".toByteArray())
            assertArrayEquals("again".toByteArray(), host.collect(1, 5))
        }
    }

    @Test
    fun unknownStreamIsReset() {
        val host = start()
        host.establish()
        host.send(FrameType.DATA, 77, byteArrayOf(1))
        val reset = host.expect(FrameType.RESET)
        assertEquals(77, reset.id)
        assertEquals(ResetReason.PROTOCOL, reset.payload[0].toInt())
    }

    @Test
    fun outQueueIsFair() {
        val q = OutQueue()
        q.stream(0, 1, byteArrayOf(1))
        q.stream(0, 1, byteArrayOf(2))
        q.stream(0, 1, byteArrayOf(3))
        q.stream(0, 2, byteArrayOf(4))
        q.control(0, byteArrayOf(0))
        q.stream(1, 3, byteArrayOf(9)) // other epoch: dropped
        val sink = ByteSink()
        assertTrue(q.drainTo(sink, 1024))
        assertArrayEquals(byteArrayOf(0, 1, 4, 2, 3), sink.array.copyOf(sink.size))
    }

    @Test
    fun stopSendsGoaway() {
        val host = start()
        host.establish()
        sessions.single().stop()
        assertEquals(0, host.expect(FrameType.GOAWAY).payload[0].toInt())
        assertNotNull(host.link)
    }
}
