package io.github.myungjoo.atether.relay

import io.github.myungjoo.atether.relay.proto.Auth
import io.github.myungjoo.atether.relay.proto.Bytes
import io.github.myungjoo.atether.relay.proto.Frame
import io.github.myungjoo.atether.relay.proto.FrameDecoder
import io.github.myungjoo.atether.relay.proto.FrameType
import io.github.myungjoo.atether.relay.proto.Frames
import io.github.myungjoo.atether.relay.proto.Host
import io.github.myungjoo.atether.relay.proto.OpenRequest
import io.github.myungjoo.atether.relay.proto.Proto
import io.github.myungjoo.atether.relay.proto.Protocol
import io.github.myungjoo.atether.relay.proto.Target
import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Test vectors of docs/protocol.md §8 and decoder behaviour. */
class ProtocolTest {
    private fun hex(s: String) = Bytes.fromHex(s)

    @Test
    fun frameVectors() {
        assertArrayEquals(hex("30 00 0004 00000000 01020304"), Frames.encode(FrameType.PING, 0, hex("01020304")))
        val open7 = OpenRequest(Proto.TCP, Target(Host.Ip(InetAddress.getByName("93.184.216.34")), 443), 262144)
        assertArrayEquals(hex("10 00 000C 00000007 01 01 5DB8D822 01BB 00040000"), Frames.encode(FrameType.OPEN, 7, open7.encode()))
        val open8 = OpenRequest(Proto.UDP, Target(Host.Domain("example.com"), 53), 0)
        assertArrayEquals(
            hex("10 00 0014 00000008 02 03 0B 6578616D706C652E636F6D 0035 00000000"),
            Frames.encode(FrameType.OPEN, 8, open8.encode()),
        )
        assertArrayEquals(hex("13 00 0004 00000007 00010000"), Frames.u32(FrameType.WINDOW, 7, 65536))
        assertArrayEquals(hex("7F 00 0000 00000000"), Frames.encode(FrameType.PAD))
    }

    @Test
    fun openRequestParsesVectors() {
        val r = OpenRequest.parse(hex("02 03 0B 6578616D706C652E636F6D 0035 00000000"))
        assertEquals(Proto.UDP, r.proto)
        assertEquals(Host.Domain("example.com"), r.target.host)
        assertEquals(53, r.target.port)
        assertEquals(0L, r.window)
    }

    @Test
    fun authVectors() {
        val secret = ByteArray(32) { (it + 1).toByte() }
        val clientId = ByteArray(16) { (0xA0 + it).toByte() }
        val cn = ByteArray(32) { 0x11 }
        val sn = ByteArray(32) { 0x22 }
        assertEquals(
            "e2a4ba036e5e2cccdb88dead3933e23484e39b5412c7af36061c997808a89b28",
            Bytes.hex(Auth.proof(secret, clientId, cn, sn)),
        )
        assertEquals(
            "a6d08aeabf793df14bcb440e0c373a3f8d602fc4aebde5ed7456f1e17ee98e3c",
            Bytes.hex(Auth.pairingMac(secret, cn, sn)),
        )
        assertEquals("684906", Auth.pairingCode(secret, cn, sn))
    }

    private fun decodeAll(decoder: FrameDecoder, bytes: ByteArray, byteByByte: Boolean): List<Frame> {
        val out = mutableListOf<Frame>()
        if (byteByByte) bytes.indices.forEach { decoder.feed(bytes, it, 1) { f -> out.add(f) } }
        else decoder.feed(bytes, 0, bytes.size) { out.add(it) }
        return out
    }

    @Test
    fun decoderSkipsGarbageUntilSync() {
        val garbage = byteArrayOf(0xA7.toByte(), 0xE7.toByte(), 0x54, 1, 2, 3, 0x12, 0, 0, 5)
        val stream = garbage + Protocol.SYNC + Frames.encode(FrameType.PING, 0, hex("0102")) + Frames.encode(FrameType.PAD)
        for (byteByByte in listOf(false, true)) {
            val frames = decodeAll(FrameDecoder(), stream, byteByByte)
            assertEquals(listOf(FrameType.PING, FrameType.PAD), frames.map { it.type })
            assertArrayEquals(hex("0102"), frames[0].payload)
        }
    }

    @Test
    fun decoderSkipsSyncAtFrameBoundary() {
        val stream = Protocol.SYNC + Frames.encode(FrameType.PING) + Protocol.SYNC + Frames.encode(FrameType.PONG)
        assertEquals(listOf(FrameType.PING, FrameType.PONG), decodeAll(FrameDecoder(), stream, false).map { it.type })
    }

    @Test
    fun decoderResync() {
        val decoder = FrameDecoder()
        decodeAll(decoder, Protocol.SYNC, false)
        decoder.resync()
        val frames = decodeAll(decoder, Frames.encode(FrameType.PING) + Protocol.SYNC + Frames.encode(FrameType.PONG), false)
        assertEquals(listOf(FrameType.PONG), frames.map { it.type })
    }

    @Test
    fun splitHostPort() {
        assertEquals("example.com" to 443, ProxyServer.splitHostPort("example.com:443", 80))
        assertEquals("example.com" to 80, ProxyServer.splitHostPort("example.com", 80))
        assertEquals("::1" to 8080, ProxyServer.splitHostPort("[::1]:8080", 80))
        assertEquals(null, ProxyServer.splitHostPort("example.com:0", 80))
        assertEquals(null, ProxyServer.splitHostPort("example.com:x", 80))
    }
}
