package io.github.myungjoo.atether.relay.proto

import java.nio.ByteBuffer

val EMPTY_BYTES = ByteArray(0)

/** One decoded frame. [id] holds the u32 field as a (possibly negative) Int. */
class Frame(val type: Int, val flags: Int, val id: Int, val payload: ByteArray)

object Frames {
    /** Encodes a whole frame: header followed by [payload]. */
    fun encode(type: Int, id: Int = 0, payload: ByteArray = EMPTY_BYTES, flags: Int = 0): ByteArray {
        require(payload.size <= Protocol.MAX_PAYLOAD) { "payload too large: ${payload.size}" }
        val out = ByteArray(Protocol.HEADER_SIZE + payload.size)
        writeHeader(out, type, flags, payload.size, id)
        System.arraycopy(payload, 0, out, Protocol.HEADER_SIZE, payload.size)
        return out
    }

    /** Encodes a frame whose payload is the remaining bytes of [src]; consumes them. */
    fun encode(type: Int, id: Int, src: ByteBuffer): ByteArray {
        val n = src.remaining()
        require(n <= Protocol.MAX_PAYLOAD) { "payload too large: $n" }
        val out = ByteArray(Protocol.HEADER_SIZE + n)
        writeHeader(out, type, 0, n, id)
        src.get(out, Protocol.HEADER_SIZE, n)
        return out
    }

    fun u8(type: Int, id: Int, value: Int): ByteArray = encode(type, id, byteArrayOf(value.toByte()))

    fun u32(type: Int, id: Int, value: Long): ByteArray = encode(type, id, Bytes.u32(value))

    private fun writeHeader(out: ByteArray, type: Int, flags: Int, length: Int, id: Int) {
        out[0] = type.toByte()
        out[1] = flags.toByte()
        out[2] = (length ushr 8).toByte()
        out[3] = length.toByte()
        out[4] = (id ushr 24).toByte()
        out[5] = (id ushr 16).toByte()
        out[6] = (id ushr 8).toByte()
        out[7] = id.toByte()
    }
}

/**
 * Incremental frame decoder with SYNC scanning (protocol §1).
 *
 * Starts unsynced: bytes are discarded until the SYNC marker has been seen. Once synced, a frame
 * header equal to SYNC (8 bytes, the same size as a header) is skipped, so a peer that restarts at a
 * frame boundary is picked up without losing its first frame.
 */
class FrameDecoder {
    private var synced = false
    private var syncMatched = 0
    private val header = ByteArray(Protocol.HEADER_SIZE)
    private var headerFill = 0
    private var payload: ByteArray? = null
    private var payloadFill = 0
    private var type = 0
    private var flags = 0
    private var id = 0

    val isSynced: Boolean get() = synced

    /** Forgets any partial frame and scans for SYNC again. */
    fun resync() {
        synced = false
        syncMatched = 0
        headerFill = 0
        payload = null
    }

    fun feed(buf: ByteArray, off: Int, len: Int, sink: (Frame) -> Unit) {
        var i = off
        val end = off + len
        while (i < end) {
            if (!synced) {
                val b = buf[i++]
                if (b == Protocol.SYNC[syncMatched]) {
                    syncMatched++
                    if (syncMatched == Protocol.SYNC.size) {
                        synced = true
                        syncMatched = 0
                        headerFill = 0
                        payload = null
                    }
                } else {
                    // SYNC[0] does not occur again inside SYNC, so a mismatch restarts at this byte.
                    syncMatched = if (b == Protocol.SYNC[0]) 1 else 0
                }
                continue
            }
            val p = payload
            if (p == null) {
                val n = minOf(Protocol.HEADER_SIZE - headerFill, end - i)
                System.arraycopy(buf, i, header, headerFill, n)
                headerFill += n
                i += n
                if (headerFill < Protocol.HEADER_SIZE) continue
                headerFill = 0
                if (header.contentEquals(Protocol.SYNC)) continue
                type = header[0].toInt() and 0xFF
                flags = header[1].toInt() and 0xFF
                val length = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                id = ((header[4].toInt() and 0xFF) shl 24) or ((header[5].toInt() and 0xFF) shl 16) or
                    ((header[6].toInt() and 0xFF) shl 8) or (header[7].toInt() and 0xFF)
                if (length == 0) {
                    sink(Frame(type, flags, id, EMPTY_BYTES))
                } else {
                    payload = ByteArray(length)
                    payloadFill = 0
                }
            } else {
                val n = minOf(p.size - payloadFill, end - i)
                System.arraycopy(buf, i, p, payloadFill, n)
                payloadFill += n
                i += n
                if (payloadFill == p.size) {
                    payload = null
                    sink(Frame(type, flags, id, p))
                }
            }
        }
    }
}
