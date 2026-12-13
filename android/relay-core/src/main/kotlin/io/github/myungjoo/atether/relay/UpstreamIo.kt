package io.github.myungjoo.atether.relay

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Something registered with the selector. Called on the I/O thread only. */
internal interface IoHandler {
    fun onReady(key: SelectionKey)

    /** An unexpected exception escaped [onReady]. */
    fun onFailure(e: Throwable)
}

/** Called on the I/O thread about four times a second while registered (timeouts). */
internal interface Ticking {
    fun tick(nowNanos: Long)
}

/**
 * One selector thread for every upstream socket of every session and for the proxy server's
 * connections. Stream state is confined to this thread; other threads hand work over with [post].
 */
class UpstreamIo(val platform: Platform, internal val log: RelayLog) : Closeable {
    private val selector: Selector = Selector.open()
    private val tasks = ConcurrentLinkedQueue<Runnable>()
    private val ticking = LinkedHashSet<Ticking>()

    val flows = FlowStats()

    /** Scratch buffer for reads on the I/O thread. */
    internal val readBuf: ByteBuffer = ByteBuffer.allocateDirect(65536)

    /** Timers (session silence, approval timeouts, proxy handshakes). */
    val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(daemon("atether-timer"))

    /** Blocking work: name resolution, proxy handshakes. */
    val blocking: ExecutorService = ThreadPoolExecutor(
        32, 32, 30, TimeUnit.SECONDS, LinkedBlockingQueue(), daemon("atether-worker"),
    ).apply { allowCoreThreadTimeOut(true) }

    @Volatile
    private var running = true
    private val thread = Thread(::loop, "atether-io").apply {
        isDaemon = true
        start()
    }

    fun post(task: Runnable) {
        tasks.add(task)
        selector.wakeup()
    }

    internal fun register(channel: SelectableChannel, ops: Int, handler: IoHandler): SelectionKey =
        channel.register(selector, ops, handler)

    internal fun addTicking(t: Ticking) {
        ticking.add(t)
    }

    internal fun removeTicking(t: Ticking) {
        ticking.remove(t)
    }

    private fun loop() {
        var lastTick = System.nanoTime()
        while (running) {
            try {
                // Sleep until there is work when no stream has a timeout to check.
                selector.select(if (ticking.isEmpty()) 0 else TICK_MS)
            } catch (e: Exception) {
                log.log(LogLevel.ERROR, "selector: $e")
            }
            while (true) {
                val task = tasks.poll() ?: break
                try {
                    task.run()
                } catch (e: Exception) {
                    log.log(LogLevel.ERROR, "io task failed: $e")
                }
            }
            val keys = selector.selectedKeys().iterator()
            while (keys.hasNext()) {
                val key = keys.next()
                keys.remove()
                val handler = key.attachment() as IoHandler
                try {
                    if (key.isValid) handler.onReady(key)
                } catch (e: Exception) {
                    runCatching { handler.onFailure(e) }
                }
            }
            val now = System.nanoTime()
            if (now - lastTick >= TimeUnit.MILLISECONDS.toNanos(TICK_MS)) {
                lastTick = now
                for (t in ticking.toList()) {
                    try {
                        t.tick(now)
                    } catch (e: Exception) {
                        log.log(LogLevel.ERROR, "tick failed: $e")
                    }
                }
            }
        }
        for (key in selector.keys()) runCatching { key.channel().close() }
        runCatching { selector.close() }
    }

    override fun close() {
        running = false
        selector.wakeup()
        if (Thread.currentThread() !== thread) thread.join(2000)
        timer.shutdownNow()
        blocking.shutdownNow()
    }

    companion object {
        private const val TICK_MS = 250L

        private fun daemon(name: String) = ThreadFactory { r -> Thread(r, name).apply { isDaemon = true } }
    }
}
