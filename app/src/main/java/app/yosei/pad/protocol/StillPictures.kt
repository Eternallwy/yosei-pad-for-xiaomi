package app.yosei.pad.protocol

/** An auxiliary HEVC picture must never advance the motion ID, decoder, UDP proof or canvas. */
data class StillPicture(
    val frame: YoseiWire.DecodedVideoFrame,
    val bands: Boolean,
    val final: Boolean
)

/**
 * Mac 0.9.36/3500: +69c42c sets bit 31 for a separate still (flag 08).
 * +69de88 uses bit 30 for the calm encoder (flag 10), +69e514 adds 20
 * on the final pass. These are successively painted full HEVC pictures,
 * not independently positioned image rectangles (+5d840c, +69fd5c).
 *
 * Confined to one authenticated receive loop. Repair never consumes or
 * releases a slot on the foreground chain. An intact IDR starts a new chain.
 */
internal class StillPictures(
    private val deliver: (StillPicture) -> Unit,
    private val nack: (Int, List<Int>) -> Unit
) {
    private class Parts(
        val id: Int, val count: Int, val flags: Int, val pts: Long, val sent: Long, val first: Long
    ) : VideoParity.Parts {
        val key get() = flags and 1 != 0
        val bands get() = id >= 0
        val pieces = arrayOfNulls<ByteArray>(count)
        var received = 0
        var last = first
        var lastRequest = first
        var requests = 0
        var highest = -1
        var inline = false
        var parity: VideoParity? = null
        var picture: StillPicture? = null
        override fun present(index: Int) = pieces[index] != null
        override fun xorInto(index: Int, dest: ByteArray, offset: Int): Int {
            val part = pieces[index] ?: return -1
            if (offset + part.size > dest.size) return -1
            for (i in part.indices) dest[offset + i] = (dest[offset + i].toInt() xor part[i].toInt()).toByte()
            return part.size
        }

        fun assemble(): StillPicture? {
            val zero = pieces[0] ?: return null
            var skip = 0
            val sets = if (inline) {
                if (zero.size < 3) return null
                val size = short(zero, 0)
                if (size <= 0 || size > zero.size - 2) return null
                skip = 2 + size
                YoseiWire.decodeVideoParamSetsSlice(zero, 2, size).ifEmpty { return null }
            } else emptyList()
            val size = pieces.sumOf { it!!.size } - skip
            if (size <= 0) return null
            val data = ByteArray(size)
            var cursor = 0
            for (part in pieces) {
                part!!.copyInto(data, cursor, skip)
                cursor += part.size - skip
                skip = 0
            }
            return StillPicture(YoseiWire.DecodedVideoFrame(key, true, pts, sent, data, sets),
                bands, !bands || flags and FINAL != 0)
        }
    }

    private val pending = LinkedHashMap<Int, Parts>()
    private var reserved = 0
    private var bandId: Int? = null
    private var stillId: Int? = null
    private var bandTime = 0L
    private var stillTime = 0L
    private var lastNack = Long.MIN_VALUE
    var restored = 0
        private set
    var full = 0
        private set
    var passes = 0
        private set
    var complete = 0
        private set
    var repairs = 0
        private set

    fun reset() {
        pending.clear()
        reserved = 0
        bandId = null
        stillId = null
        bandTime = 0
        stillTime = 0
        lastNack = Long.MIN_VALUE
    }

    private fun remove(id: Int) {
        val parts = pending.remove(id) ?: return
        reserved -= parts.count
    }

    /** Receives the original authenticated bytes, before the socket buffer is reused. */
    fun accept(buf: ByteArray, n: Int, now: Long, feedback: VideoReceiveFeedback? = null) {
        if (n !in 28..buf.size || buf[0] != YoseiUdpTransport.MAGIC_V) return
        val id = YoseiWire.getBigEndianInt(buf, 2)
        val parity = buf[1] == YoseiUdpTransport.SUB_VIDEO_PARITY
        if (!parity && buf[1] != YoseiUdpTransport.SUB_VIDEO_CHUNK) return
        if (parity && !VideoParity.validLength(n) || !parity && n > 27 + VideoParity.MAX_BODY) return
        val off = if (parity) 2 else 0
        val count = short(buf, 8 + off)
        val index = short(buf, 6)
        val rawFlags = buf[10 + off].toInt() and 255
        val flags = rawFlags and 2.inv()
        val inline = rawFlags and 2 != 0
        val pts = YoseiWire.getBigEndianLong(buf, 11 + off)
        val sent = YoseiWire.getBigEndianLong(buf, 19 + off)
        if (count !in 1..4096 || index >= count || pts <= 0 || sent <= 0) return
        if (inline && (flags and 1 == 0 || (!parity && index != 0))) return
        val band = id >= 0
        if (band) {
            if (id and CALM_ID == 0 || flags and BAND == 0 || flags and 0x31 != flags) return
        } else if (flags != (STILL or 1)) return
        val last = if (band) bandId else stillId
        val time = if (band) bandTime else stillTime
        if (sent < time || last != null && id <= last) return
        val prior = pending[id]
        if (prior != null && (prior.count != count || prior.pts != pts || prior.sent != sent ||
                prior.flags != flags || prior.picture != null)) return
        val stripe = if (parity) prior?.parity ?: VideoParity.parse(buf, n, separate = true) ?: return else null
        val parts = prior ?: run {
            while (pending.size >= MAX_PENDING || reserved + count > MAX_PIECES) remove(pending.keys.first())
            reserved += count
            Parts(id, count, flags, pts, sent, now).also { pending[id] = it }
        }
        if (stripe != null) {
            if (parts.present(0) && inline != parts.inline) return
            parts.parity = stripe
            val restoredData = stripe.receive(buf, n, parts) ?: return
            insert(parts, restoredData, restoredData.size, true, now, feedback)
        } else {
            if (index == 0 && parts.parity?.let { it.firstFlags != rawFlags } == true) parts.parity = null
            insert(parts, buf, n, false, now, feedback)
        }
    }

    private fun insert(p: Parts, buf: ByteArray, length: Int, recovered: Boolean,
                       now: Long, feedback: VideoReceiveFeedback?) {
        val index = short(buf, 6)
        if (p.present(index)) return
        p.pieces[index] = buf.copyOfRange(27, length)
        p.received++
        p.highest = maxOf(index, p.highest)
        p.last = now
        if (index == 0) p.inline = buf[10].toInt() and 2 != 0
        if (recovered) restored++
        if (p.received != p.count) {
            if (!recovered) p.parity?.afterData(index, p)?.let { insert(p, it, it.size, true, now, feedback) }
            return
        }
        val picture = p.assemble() ?: run { remove(p.id); return }
        p.picture = picture
        p.pieces.fill(null)
        p.parity = null
        feedback?.frame(p.id, p.first, now, p.sent, picture.frame.hvccData.size)
        if (!p.bands) {
            full++
            stillId = p.id
            stillTime = p.sent
            discardThrough(p)
            deliver(picture)
            return
        }
        // Inter pictures on the calm encoder depend on the preceding band, even
        // when the packet that completes the screen arrived first.
        if (p.key || bandId?.plus(1) == p.id) {
            var next: Parts? = p
            while (next != null) {
                val part = next
                val image = part.picture ?: break
                if (!part.bands || part.sent < bandTime) break
                bandId = part.id
                bandTime = part.sent
                passes++
                if (image.final) complete++
                discardThrough(part)
                deliver(image)
                next = pending[part.id + 1]
            }
        }
    }

    private fun discardThrough(p: Parts) {
        val iterator = pending.values.iterator()
        while (iterator.hasNext()) {
            val old = iterator.next()
            if (old.bands == p.bands && old.id <= p.id) {
                reserved -= old.count
                iterator.remove()
            }
        }
    }

    /** Missing quiet data is expendable. No main-stream keyframe request or low-rate penalty. */
    fun tick(now: Long, rttMs: Int) {
        if (pending.isEmpty()) return
        val retry = (rttMs * 1_000L + 25_000L).coerceIn(48_000L, 200_000L)
        val it = pending.values.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (now - p.first >= 2_000_000L || now - p.last >= 650_000L) {
                reserved -= p.count
                it.remove()
                continue
            }
            if (p.picture != null || p.highest < 0 || p.requests >= 3 ||
                (lastNack != Long.MIN_VALUE && now - lastNack < 15_000L) ||
                now - p.lastRequest < (if (p.requests == 0) 20_000L else retry)) continue
            val stop = if (now - p.last >= retry) p.count else p.highest
            val missing = ArrayList<Int>()
            for (i in 0 until stop) {
                if (!p.present(i)) missing.add(i)
                if (missing.size >= 32) break
            }
            if (missing.isEmpty()) continue
            nack(p.id, missing)
            p.lastRequest = now
            p.requests++
            repairs++
            lastNack = now
        }
    }

    companion object {
        private const val MAX_PENDING = 8
        private const val MAX_PIECES = 6144
        private const val STILL = 8
        private const val BAND = 16
        private const val FINAL = 32
        private const val CALM_ID = 0x40000000
        private fun short(a: ByteArray, i: Int) = ((a[i].toInt() and 255) shl 8) or (a[i + 1].toInt() and 255)

        fun owns(packet: ByteArray, size: Int): Boolean {
            if (size !in 13..packet.size || packet[0] != YoseiUdpTransport.MAGIC_V) return false
            val flags = when (packet[1]) {
                YoseiUdpTransport.SUB_VIDEO_CHUNK -> packet[10]
                YoseiUdpTransport.SUB_VIDEO_PARITY -> packet[12]
                else -> return false
            }.toInt()
            return flags and BAND != 0 || packet[2].toInt() and 0xc0 != 0
        }
    }
}
