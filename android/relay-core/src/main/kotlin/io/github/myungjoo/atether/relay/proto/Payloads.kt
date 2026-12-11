package io.github.myungjoo.atether.relay.proto

import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

object Bytes {
    fun u32(value: Long): ByteArray = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
    )

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun fromHex(text: String): ByteArray {
        val clean = text.filter { !it.isWhitespace() }
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/** Sequential reader over a payload; every underflow is a [ProtocolException]. */
class PayloadReader(private val buf: ByteArray) {
    private var pos = 0

    val remaining: Int get() = buf.size - pos

    fun u8(): Int {
        need(1)
        return buf[pos++].toInt() and 0xFF
    }

    fun u16(): Int = (u8() shl 8) or u8()

    fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()

    fun bytes(n: Int): ByteArray {
        need(n)
        val out = buf.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    fun rest(): ByteArray = bytes(remaining)

    fun end() {
        if (pos != buf.size) throw ProtocolException("trailing bytes")
    }

    private fun need(n: Int) {
        if (n < 0 || pos + n > buf.size) throw ProtocolException("payload too short")
    }
}

/** Builds a payload. */
class PayloadWriter {
    private val out = ByteArrayOutputStream()

    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { u8(v ushr 8); u8(v) }
    fun u32(v: Long) = apply { out.write(Bytes.u32(v)) }
    fun bytes(b: ByteArray) = apply { out.write(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Destination host of an OPEN: an IP address or a domain name to resolve on the phone. */
sealed class Host {
    data class Ip(val address: InetAddress) : Host()
    data class Domain(val name: String) : Host()
}

data class Target(val host: Host, val port: Int) {
    override fun toString(): String = when (host) {
        is Host.Ip -> if (host.address is Inet6Address) "[${host.address.hostAddress}]:$port" else "${host.address.hostAddress}:$port"
        is Host.Domain -> "${host.name}:$port"
    }

    fun write(w: PayloadWriter) {
        when (host) {
            is Host.Ip -> {
                w.u8(if (host.address is Inet4Address) ATYP_IPV4 else ATYP_IPV6)
                w.bytes(host.address.address)
            }
            is Host.Domain -> {
                val name = host.name.toByteArray(Charsets.US_ASCII)
                w.u8(ATYP_DOMAIN).u8(name.size).bytes(name)
            }
        }
        w.u16(port)
    }

    companion object {
        const val ATYP_IPV4 = 1
        const val ATYP_DOMAIN = 3
        const val ATYP_IPV6 = 4

        fun read(r: PayloadReader): Target {
            val host = when (val atyp = r.u8()) {
                ATYP_IPV4 -> Host.Ip(InetAddress.getByAddress(r.bytes(4)))
                ATYP_IPV6 -> Host.Ip(InetAddress.getByAddress(r.bytes(16)))
                ATYP_DOMAIN -> {
                    val len = r.u8()
                    if (len == 0) throw ProtocolException("empty domain")
                    Host.Domain(String(r.bytes(len), Charsets.US_ASCII))
                }
                else -> throw ProtocolException("bad atyp $atyp")
            }
            return Target(host, r.u16())
        }
    }
}

class ClientHello(val version: Int, val clientId: ByteArray, val clientNonce: ByteArray, val name: String) {
    fun encode(): ByteArray = PayloadWriter().bytes(Protocol.MAGIC).u8(version).bytes(clientId).bytes(clientNonce)
        .nameField(name).toByteArray()

    companion object {
        fun parse(payload: ByteArray): ClientHello {
            val r = PayloadReader(payload)
            if (!r.bytes(4).contentEquals(Protocol.MAGIC)) throw ProtocolException("bad magic")
            val version = r.u8()
            val clientId = r.bytes(16)
            val nonce = r.bytes(32)
            val name = r.nameField()
            return ClientHello(version, clientId, nonce, name)
        }
    }
}

class ServerHello(
    val version: Int,
    val status: Int,
    val serverNonce: ByteArray,
    val known: Boolean,
    val caps: Int,
    val name: String,
) {
    fun encode(): ByteArray = PayloadWriter().bytes(Protocol.MAGIC).u8(version).u8(status).bytes(serverNonce)
        .u8(if (known) 1 else 0).u8(caps).nameField(name).toByteArray()

    companion object {
        fun parse(payload: ByteArray): ServerHello {
            val r = PayloadReader(payload)
            if (!r.bytes(4).contentEquals(Protocol.MAGIC)) throw ProtocolException("bad magic")
            return ServerHello(r.u8(), r.u8(), r.bytes(32), r.u8() == 1, r.u8(), r.nameField())
        }
    }
}

class OpenRequest(val proto: Int, val target: Target, val window: Long) {
    fun encode(): ByteArray {
        val w = PayloadWriter().u8(proto)
        target.write(w)
        return w.u32(window).toByteArray()
    }

    companion object {
        fun parse(payload: ByteArray): OpenRequest {
            val r = PayloadReader(payload)
            val proto = r.u8()
            if (proto != Proto.TCP && proto != Proto.UDP) throw ProtocolException("bad proto $proto")
            val target = Target.read(r)
            val window = r.u32()
            r.end()
            return OpenRequest(proto, target, window)
        }
    }
}

object OpenResult {
    fun encode(status: Int, window: Long): ByteArray = PayloadWriter().u8(status).u32(window).toByteArray()
}

/** Writes a `name_len u8 | name` field, truncated to [Protocol.MAX_NAME] bytes on a character boundary. */
fun PayloadWriter.nameField(name: String): PayloadWriter {
    var bytes = name.toByteArray(Charsets.UTF_8)
    if (bytes.size > Protocol.MAX_NAME) {
        var cut = name
        while (cut.toByteArray(Charsets.UTF_8).size > Protocol.MAX_NAME) cut = cut.dropLast(1)
        bytes = cut.toByteArray(Charsets.UTF_8)
    }
    return u8(bytes.size).bytes(bytes)
}

fun PayloadReader.nameField(): String {
    val len = u8()
    if (len > Protocol.MAX_NAME) throw ProtocolException("name too long")
    return String(bytes(len), Charsets.UTF_8)
}
