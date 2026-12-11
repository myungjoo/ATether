package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.Protocol
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/** A reliable, ordered byte stream to one host client. */
interface Link : Closeable {
    /** Shown in logs and the UI, e.g. "USB" or "Wi-Fi 192.168.49.23". */
    val name: String

    /** Apply the USB transfer rule (protocol §7) when writing. */
    val usbRules: Boolean

    /** Buffer size for [read]. */
    val readSize: Int

    /**
     * True when the link outlives a session: on USB the accessory stays open and a restarted host
     * client handshakes again on the same link. A TCP link is closed with its session.
     */
    val reusable: Boolean

    /** Blocks until bytes arrive; returns -1 at end of stream. */
    @Throws(IOException::class)
    fun read(buf: ByteArray): Int

    @Throws(IOException::class)
    fun write(buf: ByteArray, off: Int, len: Int)
}

/** A link over a pair of blocking streams, such as an AOA accessory file descriptor. */
open class StreamLink(
    override val name: String,
    private val input: InputStream,
    private val output: OutputStream,
    override val usbRules: Boolean,
    override val reusable: Boolean,
    override val readSize: Int = if (usbRules) Protocol.USB_READ_SIZE else 65536,
    private val onClose: () -> Unit = {},
) : Link {
    override fun read(buf: ByteArray): Int = input.read(buf, 0, readSize.coerceAtMost(buf.size))

    override fun write(buf: ByteArray, off: Int, len: Int) {
        output.write(buf, off, len)
        output.flush()
    }

    override fun close() {
        runCatching { input.close() }
        runCatching { output.close() }
        onClose()
    }
}

/** A link over a TCP connection (Wi-Fi, or the loopback listener used for testing). */
class SocketLink(private val socket: Socket, name: String) : StreamLink(
    name = name,
    input = socket.getInputStream(),
    output = socket.getOutputStream(),
    usbRules = false,
    reusable = false,
    onClose = { runCatching { socket.close() } },
)
