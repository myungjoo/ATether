package io.github.myungjoo.atether.relay.jvm

import io.github.myungjoo.atether.relay.MemoryPairingStore
import io.github.myungjoo.atether.relay.ProxyServer
import io.github.myungjoo.atether.relay.RelayConfig
import io.github.myungjoo.atether.relay.RelayListener
import io.github.myungjoo.atether.relay.RelayLog
import io.github.myungjoo.atether.relay.Session
import io.github.myungjoo.atether.relay.UpstreamIo
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.system.exitProcess

/**
 * The relay on a desktop TCP port, for interop tests with the host client. Pairing requests are
 * approved automatically; the upstream is the desktop's own network.
 *
 * Arguments: --port N (28900), --bind ADDR (127.0.0.1), --dns ADDR (8.8.8.8), --proxy-port N (off),
 * --verbose.
 */
fun main(args: Array<String>) {
    var port = 28900
    var bind = "127.0.0.1"
    var dns = "8.8.8.8"
    var proxyPort: Int? = null
    var verbose = false
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--port" -> port = args[++i].toInt()
            "--bind" -> bind = args[++i]
            "--dns" -> dns = args[++i]
            "--proxy-port" -> proxyPort = args[++i].toInt()
            "--verbose" -> verbose = true
            else -> {
                System.err.println("unknown argument: ${args[i]}")
                exitProcess(2)
            }
        }
        i++
    }

    val log = RelayLog.STDERR
    val io = UpstreamIo(JvmPlatform(InetSocketAddress(InetAddress.getByName(dns), 53)), log)
    val config = RelayConfig("ATether DevServer", MemoryPairingStore(autoApprove = true), log).apply {
        this.verbose = verbose
    }
    val bindAddress = InetAddress.getByName(bind)
    val listener = RelayListener(InetSocketAddress(bindAddress, port), log) { link -> Session(link, io, config) }.start()
    println("ATether DevServer: relay listening on $bind:${listener.localPort}")
    proxyPort?.let {
        val proxy = ProxyServer(io, InetSocketAddress(bindAddress, it), bind, { null }, log, config.total).start()
        println("ATether DevServer: proxy listening on $bind:${proxy.localPort}")
    }
    System.out.flush()
    Thread.currentThread().join()
}
