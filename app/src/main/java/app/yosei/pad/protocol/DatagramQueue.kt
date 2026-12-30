package app.yosei.pad.protocol

import java.util.concurrent.LinkedBlockingQueue

/** One socket generation, one consumer. Only absolute native moves supersede each other. */
internal class DatagramQueue<T : Any>(capacity: Int, private val isMotion: (T) -> Boolean) {
    private val queue = LinkedBlockingQueue<T>(capacity)
    private var pending: T? = null
    private var closed = false

    @Synchronized
    fun offer(item: T): Boolean {
        if (closed) return false
        if (isMotion(item)) {
            retireMotion()
            // Never evict a repair, audio or control packet for a movement.
            if (!queue.offer(item)) return false
            pending = item
            return true
        }
        if (queue.remainingCapacity() == 0) {
            retireMotion()
            if (queue.remainingCapacity() == 0) queue.poll()
        }
        return queue.offer(item)
    }

    @Synchronized
    fun retireMotion() {
        pending?.let { queue.remove(it) }
        pending = null
    }

    fun take(): T {
        while (true) {
            val item = queue.take()
            if (!isMotion(item)) return item
            // A release/replacement may have won the race after take().
            synchronized(this) {
                if (pending === item) {
                    pending = null
                    return item
                }
            }
        }
    }

    @Synchronized
    fun close(end: T) {
        closed = true
        pending = null
        queue.clear()
        queue.offer(end)
    }
}
