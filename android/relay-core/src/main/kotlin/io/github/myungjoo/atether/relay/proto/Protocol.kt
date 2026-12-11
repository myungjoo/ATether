package io.github.myungjoo.atether.relay.proto

/** Constants of the ATether Link Protocol (docs/protocol.md). */
object Protocol {
    val SYNC: ByteArray = byteArrayOf(0xA7.toByte(), 0xE7.toByte(), 0x54, 0x48, 0x52, 0x53, 0x59, 0x4E)
    val MAGIC: ByteArray = "ATHR".toByteArray(Charsets.US_ASCII)
    const val VERSION = 1

    const val HEADER_SIZE = 8
    const val MAX_PAYLOAD = 65535
    const val MAX_DATA = 16384
    const val MAX_NAME = 64
    const val MAX_PING = 64

    const val DEFAULT_WINDOW = 262144
    const val MIN_WINDOW_UPDATE = 16384
    const val MAX_STREAMS = 4096

    const val CONNECT_TIMEOUT_MS = 15_000L
    const val UDP_IDLE_MS = 60_000L
    const val SILENCE_MS = 20_000L
    const val APPROVAL_TIMEOUT_MS = 120_000L

    /** Largest single write on an AOA link (relay side). */
    const val USB_MAX_WRITE = 16384

    /** Read buffer size on an AOA link (relay side). */
    const val USB_READ_SIZE = 16384

    /** A USB bulk write whose length is a multiple of this gets a PAD frame. */
    const val USB_PACKET_ALIGN = 512
}

object FrameType {
    const val CLIENT_HELLO = 0x01
    const val SERVER_HELLO = 0x02
    const val AUTH = 0x03
    const val PAIR = 0x04
    const val AUTH_RESULT = 0x05
    const val OPEN = 0x10
    const val OPEN_RESULT = 0x11
    const val DATA = 0x12
    const val WINDOW = 0x13
    const val FIN = 0x14
    const val RESET = 0x15
    const val DNS_QUERY = 0x20
    const val DNS_RESPONSE = 0x21
    const val PING = 0x30
    const val PONG = 0x31
    const val NOTICE = 0x40
    const val GOAWAY = 0x41
    const val PAD = 0x7F

    private val KNOWN = setOf(
        CLIENT_HELLO, SERVER_HELLO, AUTH, PAIR, AUTH_RESULT, OPEN, OPEN_RESULT, DATA, WINDOW, FIN, RESET,
        DNS_QUERY, DNS_RESPONSE, PING, PONG, NOTICE, GOAWAY, PAD,
    )

    fun isKnown(type: Int): Boolean = type in KNOWN
}

object OpenStatus {
    const val OK = 0
    const val FAILURE = 1
    const val NETWORK_UNREACHABLE = 2
    const val HOST_UNREACHABLE = 3
    const val REFUSED = 4
    const val TIMED_OUT = 5
    const val NAME_FAILED = 6
    const val NOT_ALLOWED = 7
}

object AuthStatus {
    const val ACCEPTED = 0
    const val PENDING = 1
    const val DENIED = 2
    const val UNKNOWN = 3
    const val TIMEOUT = 4
}

object ResetReason {
    const val NORMAL = 0
    const val ERROR = 1
    const val PROTOCOL = 2
    const val UPSTREAM_LOST = 3
}

object NoticeCode {
    const val UPSTREAM_LOST = 1
    const val UPSTREAM_AVAILABLE = 2
    const val USAGE_WARNING = 3
    const val USAGE_LIMIT = 4
    const val STOPPED = 5
}

object Caps {
    const val IPV4 = 1
    const val IPV6 = 2
    const val UDP = 4
    const val DNS = 8
}

object Proto {
    const val TCP = 1
    const val UDP = 2
}

/** A payload that does not match its frame type's layout. */
class ProtocolException(message: String) : Exception(message)
