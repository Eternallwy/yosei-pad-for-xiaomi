package app.yosei.pad.media

import java.util.concurrent.atomic.AtomicReference

/** Correlate one recovered key with its actual codec output, never with a nearby P frame. */
internal class RecoveryOutput(private val clockUs: () -> Long = { System.nanoTime() / 1000L }) {
    private class Pending(val codec: Any, val pts: Long, val completeUs: Long, val submitUs: Long)
    private val pending = AtomicReference<Pending?>()

    fun submit(codec: Any, pts: Long, completeUs: Long?) {
        pending.set(completeUs?.let { Pending(codec, pts, it, clockUs()) })
    }

    fun take(codec: Any, pts: Long): String? {
        val key = pending.get() ?: return null
        if (key.codec !== codec || key.pts != pts || !pending.compareAndSet(key, null)) return null
        val outputUs = clockUs()
        return "UDP decoded sample=${key.completeUs} toCodecUs=${key.submitUs - key.completeUs} " +
            "codecUs=${outputUs - key.submitUs} afterAssemblyUs=${outputUs - key.completeUs}"
    }

    fun clear() { pending.set(null) }
}
