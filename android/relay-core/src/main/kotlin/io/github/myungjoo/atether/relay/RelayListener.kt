package io.github.myungjoo.atether.relay

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Accepts host clients over TCP (Wi-Fi Direct, or loopback for tests) and starts a [Session] for each. */
class RelayListener(
    bind: InetSocketAddress,
    private val log: RelayLog,
    private val newSession: (Link) -> Session,
) : Closeable {
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(bind)
    }

    @Volatile
    private var closed = false

    val localPort: Int get() = server.localPort

    fun start(): RelayListener {
        thread(name = "atether-accept", isDaemon = true) { acceptLoop() }
        return this
    }

    private fun acceptLoop() {
        while (!closed) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (!closed) log.log(LogLevel.WARN, "relay listener: ${e.message}")
                break
            }
            try {
                socket.tcpNoDelay = true
                val peer = socket.inetAddress.hostAddress
                newSession(SocketLink(socket, "TCP $peer")).start()
            } catch (e: Exception) {
                log.log(LogLevel.WARN, "relay listener: ${e.message}")
                runCatching { socket.close() }
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
    }
}
