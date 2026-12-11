package io.github.myungjoo.atether.relay

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The session's output queue: control frames first, then stream frames round-robin across streams
 * (one frame per stream per turn), so a bulk transfer does not delay other flows (FR-U10).
 *
 * Frames are offered with the session epoch they belong to; after [reset] frames of older epochs are
 * dropped, so nothing from a previous session reaches a new one.
 */
class OutQueue {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val control = ArrayDeque<ByteArray>()
    private val streams = HashMap<Int, ArrayDeque<ByteArray>>()
    private val ring = ArrayDeque<Int>()
    private var epoch = 0
    private var closed = false

    fun control(epoch: Int, frame: ByteArray) = lock.withLock {
        if (closed || epoch != this.epoch) return
        control.addLast(frame)
        notEmpty.signal()
    }

    /** Queues a stream frame. With [dropAbove] set, drops the frame when that many are already queued (UDP). */
    fun stream(epoch: Int, id: Int, frame: ByteArray, dropAbove: Int = Int.MAX_VALUE): Boolean = lock.withLock {
        if (closed || epoch != this.epoch) return false
        val q = streams.getOrPut(id) { ArrayDeque() }
        if (q.size >= dropAbove) return false
        if (q.isEmpty()) ring.addLast(id)
        q.addLast(frame)
        notEmpty.signal()
        true
    }

    /** Discards frames queued for a stream that was reset. */
    fun dropStream(epoch: Int, id: Int) = lock.withLock {
        if (epoch != this.epoch) return
        if (streams.remove(id) != null) ring.remove(id)
    }

    /** Starts a new epoch, discarding everything queued. */
    fun reset(newEpoch: Int) = lock.withLock {
        epoch = newEpoch
        control.clear()
        streams.clear()
        ring.clear()
    }

    fun close() = lock.withLock {
        closed = true
        notEmpty.signalAll()
    }

    /**
     * Blocks until frames are queued, then moves whole frames into [sink] up to [maxBytes] (at least one
     * frame). Returns false once the queue is closed.
     */
    fun drainTo(sink: ByteSink, maxBytes: Int): Boolean = lock.withLock {
        while (!closed && control.isEmpty() && ring.isEmpty()) notEmpty.await()
        if (closed) return false
        sink.clear()
        while (control.isNotEmpty()) {
            val f = control.first()
            if (sink.size > 0 && sink.size + f.size > maxBytes) return true
            sink.append(control.removeFirst())
        }
        while (ring.isNotEmpty()) {
            val id = ring.first()
            val q = streams.getValue(id)
            val f = q.first()
            if (sink.size > 0 && sink.size + f.size > maxBytes) return true
            ring.removeFirst()
            q.removeFirst()
            sink.append(f)
            if (q.isEmpty()) streams.remove(id) else ring.addLast(id)
        }
        true
    }
}

/** A growable byte buffer that keeps [SPARE] bytes free at the end (room for a PAD frame). */
class ByteSink(initial: Int = 1 shl 17) {
    var array = ByteArray(initial)
        private set
    var size = 0
        private set

    fun clear() {
        size = 0
    }

    fun append(bytes: ByteArray) {
        ensure(size + bytes.size + SPARE)
        System.arraycopy(bytes, 0, array, size, bytes.size)
        size += bytes.size
    }

    private fun ensure(capacity: Int) {
        if (capacity > array.size) array = array.copyOf(maxOf(capacity, array.size * 2))
    }

    companion object {
        const val SPARE = 8
    }
}
