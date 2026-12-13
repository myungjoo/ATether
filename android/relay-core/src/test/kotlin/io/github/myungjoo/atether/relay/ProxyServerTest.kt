package io.github.myungjoo.atether.relay

import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyServerTest {
    private val platform = FakePlatform()
    private val io = UpstreamIo(platform, RelayLog { _, _ -> })
    private val echo = EchoServer()

    @Volatile
    private var credentials: ProxyCredentials? = null
    private val proxy = ProxyServer(
        io, InetSocketAddress(InetAddress.getLoopbackAddress(), 0), "127.0.0.1", { credentials }, RelayLog { _, _ -> }, TrafficCounter(),
    ).start()

    @After
    fun tearDown() {
        proxy.close()
        echo.close()
        io.close()
    }

    private fun connect() = Socket(InetAddress.getLoopbackAddress(), proxy.localPort).apply { soTimeout = 5000 }

    private fun InputStream.readLine(): String {
        val sb = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0 || c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun InputStream.readHeader(): List<String> {
        val lines = mutableListOf<String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) return lines
            lines.add(line)
        }
    }

    private fun InputStream.readN(n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = read(out, off, n - off)
            if (r < 0) break
            off += r
        }
        return out.copyOf(off)
    }

    private fun Socket.assertEchoes(text: String) {
        getOutputStream().write(text.toByteArray())
        assertEquals(text, String(getInputStream().readN(text.length)))
    }

    @Test
    fun connectionBringsTheUpstreamUp() {
        platform.available = false
        platform.availableOnDemand = true
        connect().use { s ->
            s.getOutputStream().write("CONNECT 127.0.0.1:${echo.port} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            assertTrue(s.getInputStream().readHeader()[0].startsWith("HTTP/1.1 200"))
            s.assertEchoes("woken")
        }
    }

    @Test
    fun httpConnect() {
        connect().use { s ->
            s.getOutputStream().write("CONNECT 127.0.0.1:${echo.port} HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            assertTrue(s.getInputStream().readHeader()[0].startsWith("HTTP/1.1 200"))
            s.assertEchoes("through the tunnel")
        }
    }

    @Test
    fun socks5Connect() {
        connect().use { s ->
            val out = s.getOutputStream()
            val input = s.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0), input.readN(2))
            out.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, (echo.port shr 8).toByte(), echo.port.toByte()))
            assertEquals(0, input.readN(10)[1].toInt())
            s.assertEchoes("socks data")
        }
    }

    @Test
    fun socks5Domain() {
        connect().use { s ->
            val out = s.getOutputStream()
            val input = s.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            input.readN(2)
            val name = "echo.test".toByteArray()
            out.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf((echo.port shr 8).toByte(), echo.port.toByte()))
            assertEquals(0, input.readN(10)[1].toInt())
            s.assertEchoes("by name")
        }
    }

    @Test
    fun pacFile() {
        connect().use { s ->
            s.getOutputStream().write("GET /proxy.pac HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            val header = s.getInputStream().readHeader()
            assertTrue(header[0].startsWith("HTTP/1.1 200"))
            val body = String(s.getInputStream().readAllBytes())
            assertTrue(body, "PROXY 127.0.0.1:${proxy.localPort}" in body)
        }
        assertEquals("http://127.0.0.1:${proxy.localPort}/proxy.pac", proxy.pacUrl)
    }

    @Test
    fun absoluteUriRequestIsForwardedInOriginForm() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val received = java.util.concurrent.LinkedBlockingQueue<List<String>>()
            thread(isDaemon = true) {
                server.accept().use { c ->
                    received.put(c.getInputStream().readHeader())
                    c.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
            credentials = ProxyCredentials("u", "p")
            connect().use { s ->
                val auth = Base64.getEncoder().encodeToString("u:p".toByteArray())
                s.getOutputStream().write(
                    ("GET http://127.0.0.1:${server.localPort}/path?q=1 HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                        "Proxy-Authorization: Basic $auth\r\nProxy-Connection: keep-alive\r\n\r\n").toByteArray(),
                )
                assertTrue(s.getInputStream().readHeader()[0].startsWith("HTTP/1.1 204"))
            }
            val header = received.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
            assertEquals("GET /path?q=1 HTTP/1.1", header[0])
            assertTrue("Connection: close" in header)
            assertTrue(header.none { it.startsWith("Proxy-", ignoreCase = true) })
        }
    }

    @Test
    fun httpAuthentication() {
        credentials = ProxyCredentials("user", "secret")
        connect().use { s ->
            s.getOutputStream().write("CONNECT 127.0.0.1:${echo.port} HTTP/1.1\r\n\r\n".toByteArray())
            val header = s.getInputStream().readHeader()
            assertTrue(header[0].startsWith("HTTP/1.1 407"))
            assertTrue(header.any { it.startsWith("Proxy-Authenticate: Basic") })
        }
        connect().use { s ->
            val auth = Base64.getEncoder().encodeToString("user:secret".toByteArray())
            s.getOutputStream().write("CONNECT 127.0.0.1:${echo.port} HTTP/1.1\r\nProxy-Authorization: Basic $auth\r\n\r\n".toByteArray())
            assertTrue(s.getInputStream().readHeader()[0].startsWith("HTTP/1.1 200"))
            s.assertEchoes("authorized")
        }
    }

    @Test
    fun socks5Authentication() {
        credentials = ProxyCredentials("user", "secret")
        connect().use { s ->
            s.getOutputStream().write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0xFF.toByte()), s.getInputStream().readN(2))
        }
        for ((password, ok) in listOf("wrong" to false, "secret" to true)) {
            connect().use { s ->
                val out = s.getOutputStream()
                val input = s.getInputStream()
                out.write(byteArrayOf(5, 1, 2))
                assertArrayEquals(byteArrayOf(5, 2), input.readN(2))
                out.write(byteArrayOf(1, 4) + "user".toByteArray() + byteArrayOf(password.length.toByte()) + password.toByteArray())
                assertArrayEquals(byteArrayOf(1, if (ok) 0 else 1), input.readN(2))
                if (ok) {
                    out.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, (echo.port shr 8).toByte(), echo.port.toByte()))
                    assertEquals(0, input.readN(10)[1].toInt())
                    s.assertEchoes("socks auth")
                }
            }
        }
    }

    @Test
    fun clientCountTracksOpenConnections() {
        connect().use { s ->
            s.getOutputStream().write("CONNECT 127.0.0.1:${echo.port} HTTP/1.1\r\n\r\n".toByteArray())
            s.getInputStream().readHeader()
            s.assertEchoes("x")
            assertEquals(1, proxy.clientCount)
        }
        val deadline = System.currentTimeMillis() + 5000
        while (proxy.clientCount != 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(0, proxy.clientCount)
    }
}
