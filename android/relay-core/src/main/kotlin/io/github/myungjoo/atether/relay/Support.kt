package io.github.myungjoo.atether.relay

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Byte counters. "up" is host to internet (written upstream), "down" is internet to host (read from upstream). */
class TrafficCounter(private val parent: TrafficCounter? = null) {
    private val up = AtomicLong()
    private val down = AtomicLong()

    val upBytes: Long get() = up.get()
    val downBytes: Long get() = down.get()

    fun add(upDelta: Long, downDelta: Long) {
        if (upDelta != 0L) up.addAndGet(upDelta)
        if (downDelta != 0L) down.addAndGet(downDelta)
        parent?.add(upDelta, downDelta)
    }
}

/** Counts of relayed flows for the diagnostics log, without any addresses. Thread-safe. */
class FlowStats {
    private val opened = AtomicLong()
    private val open = AtomicLong()
    private val failed = ConcurrentHashMap<String, AtomicLong>()

    fun opened() {
        opened.incrementAndGet()
        open.incrementAndGet()
    }

    fun closed() {
        open.decrementAndGet()
    }

    fun failed(reason: String) {
        failed.computeIfAbsent(reason) { AtomicLong() }.incrementAndGet()
    }

    /** What happened since the last call, for example "flows 12 open, 40 new, failed: 2 refused, 1 dns". */
    fun report(): String {
        val failures = failed.entries.mapNotNull { (reason, n) -> n.getAndSet(0).takeIf { it > 0 }?.let { "$it $reason" } }
        val tail = if (failures.isEmpty()) "" else ", failed: ${failures.sorted().joinToString(", ")}"
        return "flows ${open.get()} open, ${opened.getAndSet(0)} new$tail"
    }
}

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

fun interface RelayLog {
    fun log(level: LogLevel, message: String)

    companion object {
        val STDERR = RelayLog { level, message -> System.err.println("[$level] $message") }
    }
}

/** A host client asking to be paired, shown to the user for approval. */
class PairingRequest(val clientId: ByteArray, val name: String, val code: String, val linkName: String)

/** Paired host clients (client id to secret), and the user's approval of new ones. */
interface PairingStore {
    fun secretFor(clientId: ByteArray): ByteArray?

    /** Asks the user; calls [decide] at most once with the decision. */
    fun requestApproval(request: PairingRequest, decide: (Boolean) -> Unit)

    /** The session gave up waiting (timeout or session reset). */
    fun cancelApproval(request: PairingRequest)

    fun store(clientId: ByteArray, name: String, secret: ByteArray)
}

/** In-memory store; with [autoApprove] every pairing request is accepted (dev server, tests). */
class MemoryPairingStore(private val autoApprove: Boolean) : PairingStore {
    private val secrets = ConcurrentHashMap<String, ByteArray>()

    override fun secretFor(clientId: ByteArray): ByteArray? = secrets[clientId.key()]

    override fun requestApproval(request: PairingRequest, decide: (Boolean) -> Unit) {
        if (autoApprove) decide(true)
    }

    override fun cancelApproval(request: PairingRequest) = Unit

    override fun store(clientId: ByteArray, name: String, secret: ByteArray) {
        secrets[clientId.key()] = secret.copyOf()
    }

    private fun ByteArray.key(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/** Settings shared by all sessions of one relay. */
class RelayConfig(
    val serverName: String,
    val pairing: PairingStore,
    val log: RelayLog,
    val total: TrafficCounter = TrafficCounter(),
) {
    /** When false, logs carry no destination addresses or names (FR-C12). */
    @Volatile
    var verbose: Boolean = false
}
