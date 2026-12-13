package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.Auth
import io.github.myungjoo.atether.relay.proto.AuthStatus
import io.github.myungjoo.atether.relay.proto.Caps
import io.github.myungjoo.atether.relay.proto.ClientHello
import io.github.myungjoo.atether.relay.proto.EMPTY_BYTES
import io.github.myungjoo.atether.relay.proto.Frame
import io.github.myungjoo.atether.relay.proto.FrameDecoder
import io.github.myungjoo.atether.relay.proto.FrameType
import io.github.myungjoo.atether.relay.proto.Frames
import io.github.myungjoo.atether.relay.proto.Host
import io.github.myungjoo.atether.relay.proto.OpenRequest
import io.github.myungjoo.atether.relay.proto.OpenResult
import io.github.myungjoo.atether.relay.proto.OpenStatus
import io.github.myungjoo.atether.relay.proto.PayloadReader
import io.github.myungjoo.atether.relay.proto.Proto
import io.github.myungjoo.atether.relay.proto.Protocol
import io.github.myungjoo.atether.relay.proto.ProtocolException
import io.github.myungjoo.atether.relay.proto.ResetReason
import io.github.myungjoo.atether.relay.proto.ServerHello
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

interface SessionListener {
    fun onStateChanged(session: Session) = Unit

    fun onClosed(session: Session) = Unit

    companion object {
        val NONE = object : SessionListener {}
    }
}

/**
 * The relay side of one link (protocol §3–§6).
 *
 * A reader thread decodes frames and never blocks on a stream; a writer thread drains the [OutQueue];
 * stream state lives on the [UpstreamIo] thread. Every session reset starts a new epoch, so frames and
 * I/O tasks of an earlier session are dropped.
 */
class Session(
    private val link: Link,
    private val io: UpstreamIo,
    private val config: RelayConfig,
    private val listener: SessionListener = SessionListener.NONE,
) {
    private enum class State { AWAIT_HELLO, HELLO_SENT, PENDING, ESTABLISHED }

    private class Pending(val request: PairingRequest, val secret: ByteArray, val deadline: Long)

    val linkName: String get() = link.name
    val traffic = TrafficCounter(config.total)

    @Volatile
    var clientName: String? = null
        private set

    @Volatile
    var isEstablished = false
        private set

    private val queue = OutQueue()
    private val decoder = FrameDecoder()
    private val closed = AtomicBoolean(false)
    private val dnsInFlight = AtomicInteger()

    // Handshake state, guarded by lock.
    private val lock = Any()
    private var state = State.AWAIT_HELLO
    private var hello: ClientHello? = null
    private var serverNonce = EMPTY_BYTES
    private var pending: Pending? = null
    private var handshakeGen = 0

    @Volatile
    private var epoch = 0

    @Volatile
    private var lastRx = System.nanoTime()

    @Volatile
    private var resyncRequested = false

    // Reader-thread state.
    private var lastStreamId = 0L

    // I/O-thread state.
    private val streams = HashMap<Int, RelayStream>()
    private val recentlyClosed = LinkedHashMap<Int, Long>()

    private var tickTask: ScheduledFuture<*>? = null

    fun start() {
        thread(name = "atether-read", isDaemon = true) { readLoop() }
        thread(name = "atether-write", isDaemon = true) { writeLoop() }
        tickTask = io.timer.scheduleAtFixedRate({ tick() }, 1, 1, TimeUnit.SECONDS)
    }

    /** Ends the session: tells the host with GOAWAY, then closes the link. */
    fun stop() {
        if (closed.get()) return
        queue.control(epoch, Frames.u8(FrameType.GOAWAY, 0, 0))
        try {
            io.timer.schedule({ shutdown() }, 300, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            shutdown()
        }
    }

    /** Closes the link at once, without telling the host. */
    fun close() = shutdown()

    /** Sends a NOTICE (protocol §6) when the session is established. */
    fun notice(code: Int, message: String) {
        if (!isEstablished) return
        queue.control(epoch, Frames.encode(FrameType.NOTICE, 0, byteArrayOf(code.toByte()) + message.toByteArray()))
    }

    // ---- reader thread -------------------------------------------------------------------------

    private fun readLoop() {
        val buf = ByteArray(link.readSize)
        try {
            while (!closed.get()) {
                val n = link.read(buf)
                if (n < 0) break
                if (resyncRequested) {
                    resyncRequested = false
                    decoder.resync()
                }
                if (n > 0) decoder.feed(buf, 0, n, ::onFrame)
            }
        } catch (e: IOException) {
            if (!closed.get()) log(LogLevel.INFO, "${link.name}: read ended: ${e.message}")
        } finally {
            shutdown()
        }
    }

    private fun onFrame(f: Frame) {
        lastRx = System.nanoTime()
        try {
            when (f.type) {
                FrameType.CLIENT_HELLO -> onClientHello(ClientHello.parse(f.payload))
                FrameType.AUTH -> onAuth(f.payload)
                FrameType.PAIR -> onPair(f.payload)
                FrameType.PING -> if (f.payload.size <= Protocol.MAX_PING) {
                    queue.control(epoch, Frames.encode(FrameType.PONG, 0, f.payload))
                }
                FrameType.PAD -> Unit
                else -> when {
                    isEstablished -> onSessionFrame(f)
                    // Before a session, an unknown type means we are not aligned on frames.
                    !FrameType.isKnown(f.type) -> decoder.resync()
                }
            }
        } catch (e: ProtocolException) {
            log(LogLevel.WARN, "${link.name}: framing error (${e.message}); resynchronising")
            resetSession(goaway = true)
            decoder.resync()
        }
    }

    private fun onClientHello(h: ClientHello) {
        val stale = synchronized(lock) { state != State.AWAIT_HELLO }
        if (stale) resetSession(goaway = false)
        lastStreamId = 0
        io.platform.awaitUpstream() // the reply tells the host which IP versions work
        val nonce = Auth.randomBytes(32)
        val supported = h.version == Protocol.VERSION
        val e = synchronized(lock) {
            if (supported) {
                hello = h
                serverNonce = nonce
                state = State.HELLO_SENT
                handshakeGen++
            }
            epoch
        }
        val known = supported && config.pairing.secretFor(h.clientId) != null
        val reply = ServerHello(Protocol.VERSION, if (supported) 0 else 1, nonce, known, caps(), config.serverName)
        queue.control(e, Protocol.SYNC + Frames.encode(FrameType.SERVER_HELLO, 0, reply.encode()))
        log(LogLevel.INFO, "${link.name}: hello from \"${h.name}\" (${if (known) "paired" else "not paired"})")
    }

    private fun caps(): Int {
        var c = Caps.UDP or Caps.DNS
        if (io.platform.ipv4Available()) c = c or Caps.IPV4
        if (io.platform.ipv6Available()) c = c or Caps.IPV6
        return c
    }

    private fun onAuth(payload: ByteArray) {
        val r = PayloadReader(payload)
        val proof = r.bytes(32)
        r.end()
        val (h, sn, e) = synchronized(lock) {
            if (state != State.HELLO_SENT) return
            Triple(hello!!, serverNonce, epoch)
        }
        val secret = config.pairing.secretFor(h.clientId)
        if (secret != null && Auth.constantTimeEquals(Auth.proof(secret, h.clientId, h.clientNonce, sn), proof)) {
            establish(e, h)
        } else {
            // Stay in HELLO_SENT: the host may now PAIR (or start over with CLIENT_HELLO).
            log(LogLevel.WARN, "${link.name}: authentication failed for \"${h.name}\"")
            queue.control(e, authResult(AuthStatus.UNKNOWN))
        }
    }

    private fun onPair(payload: ByteArray) {
        val r = PayloadReader(payload)
        val secret = r.bytes(32)
        r.end()
        val (request, gen, e) = synchronized(lock) {
            if (state != State.HELLO_SENT) return
            val h = hello!!
            val request = PairingRequest(h.clientId, h.name, Auth.pairingCode(secret, h.clientNonce, serverNonce), link.name)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Protocol.APPROVAL_TIMEOUT_MS)
            pending = Pending(request, secret, deadline)
            state = State.PENDING
            Triple(request, handshakeGen, epoch)
        }
        queue.control(e, authResult(AuthStatus.PENDING))
        log(LogLevel.INFO, "${link.name}: pairing request from \"${request.name}\", code ${request.code}")
        listener.onStateChanged(this)
        config.pairing.requestApproval(request) { approved -> onDecision(gen, approved) }
    }

    private fun onDecision(gen: Int, approved: Boolean) {
        val (p, h, e) = synchronized(lock) {
            if (gen != handshakeGen || state != State.PENDING) return
            val p = pending!!
            pending = null
            if (!approved) state = State.AWAIT_HELLO
            Triple(p, hello!!, epoch)
        }
        if (approved) {
            config.pairing.store(h.clientId, h.name, p.secret)
            log(LogLevel.INFO, "${link.name}: \"${h.name}\" paired")
            establish(e, h)
        } else {
            log(LogLevel.INFO, "${link.name}: pairing with \"${h.name}\" denied")
            queue.control(e, authResult(AuthStatus.DENIED))
            listener.onStateChanged(this)
        }
    }

    private fun establish(e: Int, h: ClientHello) {
        synchronized(lock) {
            if (epoch != e) return
            state = State.ESTABLISHED
        }
        clientName = h.name
        isEstablished = true
        queue.control(e, authResult(AuthStatus.ACCEPTED))
        log(LogLevel.INFO, "${link.name}: session with \"${h.name}\" established")
        listener.onStateChanged(this)
    }

    private fun authResult(status: Int) = Frames.u8(FrameType.AUTH_RESULT, 0, status)

    private fun onSessionFrame(f: Frame) {
        val e = epoch
        when (f.type) {
            FrameType.OPEN -> onOpen(e, f.id, OpenRequest.parse(f.payload))
            FrameType.DATA -> io.post { onStreamFrame(e, f, 0L) }
            FrameType.WINDOW -> {
                val r = PayloadReader(f.payload)
                val increment = r.u32()
                r.end()
                io.post { onStreamFrame(e, f, increment) }
            }
            FrameType.FIN -> {
                if (f.payload.isNotEmpty()) throw ProtocolException("FIN with payload")
                io.post { onStreamFrame(e, f, 0L) }
            }
            FrameType.RESET -> {
                if (f.payload.size != 1) throw ProtocolException("bad RESET")
                io.post { onStreamFrame(e, f, 0L) }
            }
            FrameType.DNS_QUERY -> onDnsQuery(e, f.id, f.payload)
            FrameType.GOAWAY -> {
                log(LogLevel.INFO, "${link.name}: host said goodbye")
                if (link.reusable) resetSession(goaway = false) else shutdown()
            }
            else -> Unit
        }
    }

    private fun onOpen(e: Int, id: Int, req: OpenRequest) {
        val unsigned = id.toLong() and 0xFFFFFFFFL
        if (unsigned == 0L || unsigned <= lastStreamId) {
            io.post { violation(e, id) }
            return
        }
        lastStreamId = unsigned
        if (config.verbose) log(LogLevel.DEBUG, "open $id ${if (req.proto == Proto.TCP) "tcp" else "udp"} ${req.target}")
        io.post { openStream(e, id, req) }
    }

    private fun onDnsQuery(e: Int, tag: Int, query: ByteArray) {
        if (dnsInFlight.incrementAndGet() > MAX_DNS_IN_FLIGHT || !io.platform.upstreamAvailable()) {
            dnsInFlight.decrementAndGet()
            io.flows.failed("dns")
            queue.control(e, Frames.encode(FrameType.DNS_RESPONSE, tag))
            return
        }
        val done = AtomicBoolean(false)
        val reply = { response: ByteArray? ->
            if (done.compareAndSet(false, true)) {
                dnsInFlight.decrementAndGet()
                if (response == null) io.flows.failed("dns")
                val payload = if (response != null && response.size <= Protocol.MAX_PAYLOAD) response else EMPTY_BYTES
                traffic.add(query.size.toLong(), payload.size.toLong())
                queue.control(e, Frames.encode(FrameType.DNS_RESPONSE, tag, payload))
            }
        }
        try {
            io.platform.rawDnsQuery(query, reply)
        } catch (ex: Exception) {
            reply(null)
        }
    }

    // ---- I/O thread ----------------------------------------------------------------------------

    private fun openStream(e: Int, id: Int, req: OpenRequest) {
        if (e != epoch) return
        if (streams.size >= Protocol.MAX_STREAMS) {
            io.flows.failed(openStatusName(OpenStatus.NOT_ALLOWED))
            queue.control(e, Frames.encode(FrameType.OPEN_RESULT, id, OpenResult.encode(OpenStatus.NOT_ALLOWED, 0)))
            return
        }
        if (!io.platform.upstreamAvailable()) {
            io.flows.failed(openStatusName(OpenStatus.NETWORK_UNREACHABLE))
            queue.control(e, Frames.encode(FrameType.OPEN_RESULT, id, OpenResult.encode(OpenStatus.NETWORK_UNREACHABLE, 0)))
            return
        }
        val stream = if (req.proto == Proto.TCP) TcpStream(this, id, e, io, req.window) else UdpStream(this, id, e, io)
        streams[id] = stream
        val port = req.target.port
        when (val host = req.target.host) {
            is Host.Ip -> stream.connect(listOf(InetSocketAddress(host.address, port)))
            is Host.Domain -> {
                val resolve = Runnable {
                    try {
                        val addresses = io.platform.resolve(host.name)
                        io.post {
                            if (addresses.isEmpty()) stream.fail(OpenStatus.NAME_FAILED)
                            else stream.connect(addresses.map { InetSocketAddress(it, port) })
                        }
                    } catch (ex: Exception) {
                        io.post { stream.fail(openStatusFor(ex)) }
                    }
                }
                try {
                    io.blocking.execute(resolve)
                } catch (ex: Exception) {
                    stream.fail(OpenStatus.FAILURE)
                }
            }
        }
    }

    private fun onStreamFrame(e: Int, f: Frame, increment: Long) {
        if (e != epoch) return
        val stream = streams[f.id]
        if (stream == null) {
            if (f.type != FrameType.RESET && f.id !in recentlyClosed) {
                queue.control(e, Frames.u8(FrameType.RESET, f.id, ResetReason.PROTOCOL))
            }
            return
        }
        when (f.type) {
            FrameType.DATA -> stream.onHostData(f.payload)
            FrameType.WINDOW -> stream.onHostWindow(increment)
            FrameType.FIN -> stream.onHostFin()
            FrameType.RESET -> {
                queue.dropStream(e, f.id)
                stream.onHostReset()
            }
        }
    }

    /** An OPEN reused a stream id. */
    private fun violation(e: Int, id: Int) {
        if (e != epoch) return
        streams[id]?.closeSilently()
        streams.remove(id)
        queue.dropStream(e, id)
        queue.control(e, Frames.u8(FrameType.RESET, id, ResetReason.PROTOCOL))
    }

    internal fun sendControl(e: Int, frame: ByteArray) = queue.control(e, frame)

    internal fun sendStream(e: Int, id: Int, frame: ByteArray, dropAbove: Int = Int.MAX_VALUE) {
        queue.stream(e, id, frame, dropAbove)
    }

    internal fun dropQueued(e: Int, id: Int) = queue.dropStream(e, id)

    internal fun countTraffic(up: Long, down: Long) = traffic.add(up, down)

    internal fun streamEnded(stream: RelayStream) {
        if (streams[stream.id] === stream) streams.remove(stream.id)
        val now = System.nanoTime()
        recentlyClosed[stream.id] = now
        val it = recentlyClosed.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (recentlyClosed.size > MAX_RECENTLY_CLOSED || now - entry.value > LINGER_NANOS) it.remove() else break
        }
    }

    private fun closeStreams() {
        for (s in streams.values.toList()) s.closeSilently()
        streams.clear()
        recentlyClosed.clear()
    }

    // ---- writer thread -------------------------------------------------------------------------

    private fun writeLoop() {
        val sink = ByteSink()
        try {
            while (queue.drainTo(sink, BATCH_BYTES)) writeBatch(sink)
        } catch (e: IOException) {
            if (!closed.get()) log(LogLevel.INFO, "${link.name}: write ended: ${e.message}")
        } catch (e: InterruptedException) {
            // shutting down
        } finally {
            shutdown()
        }
    }

    /** Writes whole frames; on USB in writes of at most 16384 bytes that never end on a 512-byte boundary. */
    private fun writeBatch(sink: ByteSink) {
        val buf = sink.array
        val len = sink.size
        if (!link.usbRules) {
            link.write(buf, 0, len)
            return
        }
        var off = 0
        // 16383 is not a multiple of 512, so these writes always end with a short packet.
        while (len - off > USB_CHUNK) {
            link.write(buf, off, USB_CHUNK)
            off += USB_CHUNK
        }
        var rest = len - off
        if (rest % Protocol.USB_PACKET_ALIGN == 0) {
            // Empty PAD frame: 7F 00 0000 00000000 (ByteSink keeps 8 spare bytes).
            buf.fill(0, len, len + 8)
            buf[len] = FrameType.PAD.toByte()
            rest += 8
        }
        link.write(buf, off, rest)
    }

    // ---- any thread ----------------------------------------------------------------------------

    private fun tick() {
        val now = System.nanoTime()
        var timedOut: PairingRequest? = null
        var e = 0
        val silent = synchronized(lock) {
            val p = pending
            if (state == State.PENDING && p != null && now - p.deadline > 0) {
                timedOut = p.request
                pending = null
                state = State.AWAIT_HELLO
                handshakeGen++
                e = epoch
            }
            (state == State.HELLO_SENT || state == State.ESTABLISHED) && now - lastRx > SILENCE_NANOS
        }
        timedOut?.let {
            config.pairing.cancelApproval(it)
            queue.control(e, authResult(AuthStatus.TIMEOUT))
            log(LogLevel.INFO, "${link.name}: pairing request timed out")
            listener.onStateChanged(this)
        }
        if (silent) {
            log(LogLevel.INFO, "${link.name}: no frames for ${Protocol.SILENCE_MS / 1000} s")
            if (link.reusable) {
                resetSession(goaway = true)
                resyncRequested = true
            } else {
                shutdown()
            }
        }
    }

    /** Drops the current session (streams, queued output, handshake) and waits for a new CLIENT_HELLO. */
    private fun resetSession(goaway: Boolean) {
        val e = synchronized(lock) {
            pending?.let { config.pairing.cancelApproval(it.request) }
            pending = null
            hello = null
            state = State.AWAIT_HELLO
            handshakeGen++
            epoch += 1
            queue.reset(epoch)
            epoch
        }
        val wasEstablished = isEstablished
        isEstablished = false
        clientName = null
        if (goaway) queue.control(e, Frames.u8(FrameType.GOAWAY, 0, 1))
        io.post { closeStreams() }
        if (wasEstablished) listener.onStateChanged(this)
    }

    private fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        tickTask?.cancel(false)
        synchronized(lock) {
            pending?.let { config.pairing.cancelApproval(it.request) }
            pending = null
            state = State.AWAIT_HELLO
        }
        isEstablished = false
        queue.close()
        runCatching { link.close() }
        io.post { closeStreams() }
        log(LogLevel.INFO, "${link.name}: closed")
        listener.onClosed(this)
    }

    private fun log(level: LogLevel, message: String) = config.log.log(level, message)

    companion object {
        private const val BATCH_BYTES = 65536
        private const val USB_CHUNK = Protocol.USB_MAX_WRITE - 1
        private const val MAX_DNS_IN_FLIGHT = 256
        private const val MAX_RECENTLY_CLOSED = 8192
        private val LINGER_NANOS = TimeUnit.SECONDS.toNanos(30)
        private val SILENCE_NANOS = TimeUnit.MILLISECONDS.toNanos(Protocol.SILENCE_MS)
    }
}
