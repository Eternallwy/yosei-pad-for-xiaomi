package app.yosei.pad.protocol

/**
 * Mac 3500 (+2570bc) protects plaintext video payloads, including any inline
 * parameter sets. Only the UDP loop's authenticated V/08 messages enter here.
 * One stripe covers g, g + groups, ... . The sender can change groups per frame.
 */
internal class VideoParity private constructor(
    val id: Int,
    val count: Int,
    val firstFlags: Int,
    val pts: Long,
    val sent: Long,
    private val groups: Int
) {
    // Borrow the reassembler's storage. No second copy of the data frame.
    interface Parts {
        fun present(index: Int): Boolean
        fun xorInto(index: Int, dest: ByteArray, offset: Int): Int
    }

    private val pending = arrayOfNulls<ByteArray>(groups)

    private fun sameHeader(packet: ByteArray): Boolean =
        groups == u16(packet, 8) && count == u16(packet, 10) && firstFlags == packet[12].toInt() &&
            id == YoseiWire.getBigEndianInt(packet, 2) && pts == YoseiWire.getBigEndianLong(packet, 13) &&
            sent == YoseiWire.getBigEndianLong(packet, 21)

    fun receive(packet: ByteArray, length: Int, parts: Parts?): ByteArray? {
        if (!validLength(length) || length > packet.size) return null
        val group = u16(packet, 6)
        if (group >= groups || !sameHeader(packet)) return null
        // The receive buffer is reused immediately. Keep at most one copy per
        // unresolved stripe. A duplicate never replaces an earlier equation.
        if (pending[group] == null) pending[group] = packet.copyOf(length)
        return restore(group, parts)
    }

    fun afterData(index: Int, parts: Parts): ByteArray? = restore(index % groups, parts)

    private fun restore(group: Int, parts: Parts?): ByteArray? {
        val packet = pending[group] ?: return null
        var missing = -1
        for (i in group until count step groups) {
            if (parts?.present(i) != true) {
                if (missing >= 0) return null // wait for data or normal retransmission
                missing = i
            }
        }
        pending[group] = null
        if (missing < 0) return null

        // The length field is also XORed. It is not the length of this datagram.
        var size = u16(packet, 29)
        var longest = 0
        for (i in group until count step groups) {
            if (i == missing) continue
            val n = parts?.xorInto(i, packet, HEADER) ?: return null
            if (n <= 0) return null
            longest = maxOf(longest, n)
            size = size xor n
        }
        if (size !in 1..MAX_BODY || maxOf(longest, size) != packet.size - HEADER) return null
        for (i in HEADER + size until packet.size) if (packet[i].toInt() != 0) return null

        // Return to the original V/01 parser for ordering, HEVC, reports and delivery.
        val data = ByteArray(27 + size)
        packet.copyInto(data, 0, 0, 6)
        data[1] = YoseiUdpTransport.SUB_VIDEO_CHUNK
        data[6] = (missing ushr 8).toByte()
        data[7] = missing.toByte()
        packet.copyInto(data, 8, 10, 29)
        if (missing != 0) data[10] = (firstFlags and 2.inv()).toByte()
        packet.copyInto(data, 27, HEADER, HEADER + size)
        return data
    }

    companion object {
        private const val HEADER = 31
        const val MAX_BODY = 1175 // Mac 3500 +69c968
        private fun u16(b: ByteArray, p: Int): Int =
            ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255)

        fun validLength(n: Int): Boolean = n in (HEADER + 1)..(HEADER + MAX_BODY)

        fun parse(packet: ByteArray, length: Int, separate: Boolean = false): VideoParity? {
            if (length > packet.size || !validLength(length)) return null
            val count = u16(packet, 10)
            val groups = u16(packet, 8)
            val flags = packet[12].toInt()
            if (count !in 1..4096 || groups !in 1..minOf(64, count) || u16(packet, 6) >= groups) return null
            // Keep separate color-refinement stripes out of the motion assembler.
            if ((flags and 3) == 2) return null
            if (separate) {
                val id = YoseiWire.getBigEndianInt(packet, 2)
                if (id < 0) {
                    if (flags != 9 && flags != 11) return null
                } else if (id and 0x40000000 == 0 || flags and 0x10 == 0 || flags and 0x33 != flags) return null
            } else if ((flags and 0x0b) != flags) return null
            return VideoParity(YoseiWire.getBigEndianInt(packet, 2), count, flags,
                YoseiWire.getBigEndianLong(packet, 13), YoseiWire.getBigEndianLong(packet, 21), groups)
        }
    }
}
