package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.FrameType
import io.github.myungjoo.atether.relay.proto.Frames
import io.github.myungjoo.atether.relay.proto.OpenResult
import io.github.myungjoo.atether.relay.proto.OpenStatus
import io.github.myungjoo.atether.relay.proto.Protocol
import io.github.myungjoo.atether.relay.proto.ResetReason
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.NetworkChannel
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import java.util.concurrent.TimeUnit

/** A relayed flow of one session. All methods run on the I/O thread. */
internal abstract class RelayStream(
    protected val session: Session,
    val id: Int,
    protected val epoch: Int,
    protected val io: UpstreamIo,
) : IoHandler, Ticking {
    protected var ended = false

    init {
        io.flows.opened()
    }

    /** Upstream addresses resolved; start connecting. */
    abstract fun connect(addresses: List<InetSocketAddress>)

    abstract fun onHostData(payload: ByteArray)

    open fun onHostWindow(increment: Long) = Unit

    open fun onHostFin() = Unit

    /** The host reset the stream: close without answering. */
    fun onHostReset() = finish(abortive = true)

    /** The session is gone: close without sending anything. */
    fun closeSilently() = finish(abortive = true, notifySession = false)

    /** Opening failed: answer the OPEN and forget the stream (no RESET follows). */
    fun fail(status: Int) {
        if (ended) return
        io.flows.failed(openStatusName(status))
        session.sendControl(epoch, Frames.encode(FrameType.OPEN_RESULT, id, OpenResult.encode(status, 0)))
        finish(abortive = true)
    }

    protected fun abort(reason: Int) {
        if (ended) return
        session.dropQueued(epoch, id)
        session.sendControl(epoch, Frames.u8(FrameType.RESET, id, reason))
        finish(abortive = true)
    }

    override fun onFailure(e: Throwable) {
        io.log.log(LogLevel.WARN, "stream $id: $e")
        abort(ResetReason.ERROR)
    }

    protected abstract fun channel(): NetworkChannel?

    protected fun finish(abortive: Boolean, notifySession: Boolean = true) {
        if (ended) return
        ended = true
        io.flows.closed()
        io.removeTicking(this)
        channel()?.let { ch ->
            if (abortive && ch is SocketChannel) runCatching { ch.setOption(StandardSocketOptions.SO_LINGER, 0) }
            runCatching { ch.close() }
        }
        if (notifySession) session.streamEnded(this)
    }
}

internal class TcpStream(
    session: Session,
    id: Int,
    epoch: Int,
    io: UpstreamIo,
    private var sendCredit: Long,
) : RelayStream(session, id, epoch, io) {
    private var channel: SocketChannel? = null
    private var key: SelectionKey? = null
    private var candidates: List<InetSocketAddress> = emptyList()
    private var next = 0
    private var lastFailure = OpenStatus.FAILURE
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Protocol.CONNECT_TIMEOUT_MS)
    private var connected = false
    private val toUpstream = ArrayDeque<ByteBuffer>()
    private var hostCredit = Protocol.DEFAULT_WINDOW.toLong()
    private var pendingGrant = 0L
    private var hostFin = false
    private var outputShut = false
    private var upstreamEof = false

    init {
        io.addTicking(this)
    }

    override fun channel(): NetworkChannel? = channel

    override fun connect(addresses: List<InetSocketAddress>) {
        if (ended) return
        candidates = addresses
        next = 0
        tryNext()
    }

    private fun tryNext() {
        while (next < candidates.size) {
            val address = candidates[next++]
            val ch = try {
                SocketChannel.open()
            } catch (e: IOException) {
                lastFailure = openStatusFor(e)
                continue
            }
            try {
                ch.configureBlocking(false)
                io.platform.bind(ch)
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
                channel = ch
                if (ch.connect(address)) {
                    onConnected()
                } else {
                    key = io.register(ch, SelectionKey.OP_CONNECT, this)
                }
                return
            } catch (e: IOException) {
                lastFailure = openStatusFor(e)
                runCatching { ch.close() }
                channel = null
                key = null
            }
        }
        fail(lastFailure)
    }

    override fun onReady(key: SelectionKey) {
        if (!connected) {
            if (!key.isConnectable) return
            val ch = channel ?: return
            try {
                if (!ch.finishConnect()) return
            } catch (e: IOException) {
                lastFailure = openStatusFor(e)
                key.cancel()
                runCatching { ch.close() }
                channel = null
                this.key = null
                tryNext()
                return
            }
            onConnected()
            return
        }
        if (key.isReadable) readUpstream()
        if (!ended && key.isValid && key.isWritable) writeUpstream()
        if (!ended) updateInterest()
    }

    private fun onConnected() {
        connected = true
        io.removeTicking(this)
        session.sendControl(
            epoch,
            Frames.encode(FrameType.OPEN_RESULT, id, OpenResult.encode(OpenStatus.OK, Protocol.DEFAULT_WINDOW.toLong())),
        )
        if (key == null) key = io.register(channel!!, 0, this)
        writeUpstream()
        if (!ended) updateInterest()
    }

    private fun updateInterest() {
        val k = key ?: return
        if (!k.isValid) return
        var ops = 0
        if (!upstreamEof && sendCredit > 0) ops = ops or SelectionKey.OP_READ
        if (toUpstream.isNotEmpty()) ops = ops or SelectionKey.OP_WRITE
        k.interestOps(ops)
    }

    private fun readUpstream() {
        val ch = channel ?: return
        val buf = io.readBuf
        buf.clear()
        buf.limit(minOf(sendCredit, Protocol.MAX_DATA.toLong()).toInt())
        val n = try {
            ch.read(buf)
        } catch (e: IOException) {
            abort(ResetReason.ERROR)
            return
        }
        if (n < 0) {
            upstreamEof = true
            session.sendStream(epoch, id, Frames.encode(FrameType.FIN, id))
            finishIfDone()
        } else if (n > 0) {
            buf.flip()
            sendCredit -= n
            session.countTraffic(0, n.toLong())
            session.sendStream(epoch, id, Frames.encode(FrameType.DATA, id, buf))
        }
    }

    private fun writeUpstream() {
        val ch = channel ?: return
        var written = 0L
        try {
            while (toUpstream.isNotEmpty()) {
                val b = toUpstream.first()
                written += ch.write(b)
                if (b.hasRemaining()) break
                toUpstream.removeFirst()
            }
        } catch (e: IOException) {
            abort(ResetReason.ERROR)
            return
        }
        if (written > 0) {
            session.countTraffic(written, 0)
            pendingGrant += written
            // Grant credit back in steps of at least 16 KiB, or at once when the host has none left.
            if (pendingGrant >= Protocol.MIN_WINDOW_UPDATE || hostCredit == 0L) {
                hostCredit += pendingGrant
                session.sendControl(epoch, Frames.u32(FrameType.WINDOW, id, pendingGrant))
                pendingGrant = 0
            }
        }
        if (toUpstream.isEmpty() && hostFin && !outputShut) {
            try {
                ch.shutdownOutput()
            } catch (e: IOException) {
                abort(ResetReason.ERROR)
                return
            }
            outputShut = true
            finishIfDone()
        }
    }

    /** Both sides sent FIN and everything upstream was written: the stream is done. */
    private fun finishIfDone() {
        if (outputShut && upstreamEof) finish(abortive = false)
    }

    override fun onHostData(payload: ByteArray) {
        if (ended) return
        hostCredit -= payload.size
        if (hostFin || hostCredit < 0) {
            abort(ResetReason.PROTOCOL)
            return
        }
        if (payload.isEmpty()) return
        toUpstream.addLast(ByteBuffer.wrap(payload))
        if (connected) {
            writeUpstream()
            if (!ended) updateInterest()
        }
    }

    override fun onHostWindow(increment: Long) {
        if (ended) return
        sendCredit += increment
        if (connected) updateInterest()
    }

    override fun onHostFin() {
        if (ended || hostFin) return
        hostFin = true
        if (connected) {
            writeUpstream()
            if (!ended) updateInterest()
        }
    }

    override fun tick(nowNanos: Long) {
        if (!connected && !ended && nowNanos - deadline > 0) {
            channel?.let { runCatching { it.close() } }
            channel = null
            fail(OpenStatus.TIMED_OUT)
        }
    }
}

internal class UdpStream(
    session: Session,
    id: Int,
    epoch: Int,
    io: UpstreamIo,
) : RelayStream(session, id, epoch, io) {
    private var channel: DatagramChannel? = null
    private var lastActivity = System.nanoTime()

    init {
        io.addTicking(this)
    }

    override fun channel(): NetworkChannel? = channel

    override fun connect(addresses: List<InetSocketAddress>) {
        if (ended) return
        val address = addresses.first()
        try {
            val family = if (address.address is Inet6Address) StandardProtocolFamily.INET6 else StandardProtocolFamily.INET
            val ch = DatagramChannel.open(family)
            channel = ch
            ch.configureBlocking(false)
            io.platform.bind(ch)
            ch.connect(address)
            io.register(ch, SelectionKey.OP_READ, this)
        } catch (e: IOException) {
            fail(openStatusFor(e))
            return
        }
        session.sendControl(epoch, Frames.encode(FrameType.OPEN_RESULT, id, OpenResult.encode(OpenStatus.OK, 0)))
    }

    override fun onReady(key: SelectionKey) {
        val ch = channel ?: return
        val buf = io.readBuf
        repeat(MAX_READS_PER_EVENT) {
            buf.clear()
            try {
                // receive() returns null when no datagram is waiting (unlike read(), which cannot
                // tell that apart from an empty datagram).
                ch.receive(buf) ?: return
            } catch (e: PortUnreachableException) {
                return
            } catch (e: IOException) {
                abort(ResetReason.ERROR)
                return
            }
            buf.flip()
            if (buf.remaining() <= Protocol.MAX_PAYLOAD) {
                lastActivity = System.nanoTime()
                session.countTraffic(0, buf.remaining().toLong())
                session.sendStream(epoch, id, Frames.encode(FrameType.DATA, id, buf), dropAbove = MAX_QUEUED)
            }
        }
    }

    override fun onHostData(payload: ByteArray) {
        if (ended) return
        val ch = channel ?: return
        try {
            val n = ch.write(ByteBuffer.wrap(payload))
            session.countTraffic(n.toLong(), 0)
            lastActivity = System.nanoTime()
        } catch (e: PortUnreachableException) {
            // A previous datagram was refused; keep the flow, like a plain UDP socket would.
        } catch (e: IOException) {
            abort(ResetReason.ERROR)
        }
    }

    override fun tick(nowNanos: Long) {
        if (!ended && nowNanos - lastActivity > TimeUnit.MILLISECONDS.toNanos(Protocol.UDP_IDLE_MS)) {
            abort(ResetReason.NORMAL)
        }
    }

    companion object {
        private const val MAX_READS_PER_EVENT = 32
        private const val MAX_QUEUED = 256
    }
}
