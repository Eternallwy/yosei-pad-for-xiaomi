package app.yosei.pad.protocol

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream

enum class SessionMode {
    DESKTOP,         // Full virtual display + audio + input
    KEYS_ONLY,       // Keyboard & Trackpad controller for Mac's own screen
    CONTROLLER_ONLY  // Game controller only for Mac's own screen (§2.3 & §10)
}

enum class AudioDestination(val wireValue: String) {
    DEVICE("device"),
    MAC("mac"),
    BOTH("both");

    companion object {
        fun fromWire(s: String?): AudioDestination =
            entries.firstOrNull { it.wireValue == s } ?: DEVICE
    }
}

enum class QualityMode(val wireValue: String) {
    AUTOMATIC("automatic"),
    LOW_DATA("low")
}

object YoseiWire {
    const val DEFAULT_PORT = 7700
    const val WIRE_VERSION: Byte = 0x02

    const val TAG_VIDEO_FRAME: Byte = 0x01
    const val TAG_VIDEO_PARAM_SETS: Byte = 0x02
    const val TAG_AUDIO_PACKET: Byte = 0x03
    const val TAG_MIC_PACKET: Byte = 0x04
    const val TAG_CLIPBOARD_ITEM: Byte = 0x05
    const val TAG_CAMERA_PARAM_SETS: Byte = 0x06
    const val TAG_CAMERA_FRAME: Byte = 0x07
    const val TAG_CLIPBOARD_CHUNK: Byte = 0x08
    const val TAG_WALLPAPER: Byte = 0x09
    const val TAG_CONTROL: Byte = 0x10
    const val TAG_HANDSHAKE: Byte = 0x30
    const val TAG_AUTH: Byte = 0x31

    // Mac Yosei v0.9.29 Framing.ClipboardType rawValues (1-based: 1=text, 2=image, 3=file)
    const val CLIPBOARD_TEXT: Byte = 0x01
    const val CLIPBOARD_IMAGE: Byte = 0x02
    const val CLIPBOARD_FILE: Byte = 0x03

    // Mac Yosei v0.9.29 ClipboardTransfer (TAG_CLIPBOARD_CHUNK = 0x08) subtags & bounds:
    // - DATA (0x00): [0x08, 0x00, transferId: BE u64, offset: BE u32, total: BE u32, slice (1..16384B)]
    // - ACK  (0x01): [0x08, 0x01, transferId: BE u64, ackedOffset: BE u32] (0xFFFFFFFF = cancel)
    const val CLIPBOARD_CHUNK_DATA: Byte = 0x00
    const val CLIPBOARD_CHUNK_ACK: Byte = 0x01
    const val CLIPBOARD_CHUNK_MAX_PAYLOAD = 16 * 1024
    const val CLIPBOARD_MAX_TOTAL_BYTES = 32 * 1024 * 1024 + 259
    const val CLIPBOARD_ACK_CANCEL = -1

    private const val MAX_FRAME_BYTES = 32 * 1024 * 1024

    const val FULL_CAPABILITIES =
        "apps/1,apps.activateWindow/1,apps.windowPreviews/2,audioOutput/1," +
            "controllerOnly/1,controllerSwitch/1,inputDatagrams/1,keysOnly/1," +
            "keysSwitch/1,lowData/1,mainDisplay/1,media/1,pad/1,pan/1," +
            "screenEdge/1,screenEdgeState/1,screenEdgeToggle/1,spaces/1,unlock/1,windows/1"

    // Keep the 0.9.29 comma-separated entries intact. The 0.9.32 desktop
    // receiver looks for an exact, space-delimited token in Control.knows.
    private const val UDP_VIDEO_CAPABILITIES = "$FULL_CAPABILITIES, udpStaleDrop frameParity"

    private val sbTL = ThreadLocal.withInitial { StringBuilder(160) }

    fun readFrame(input: DataInputStream): ByteArray {
        val len = input.readInt()
        if (len < 0 || len > MAX_FRAME_BYTES) {
            throw IllegalStateException("Invalid frame length: $len")
        }
        val buf = ByteArray(len)
        input.readFully(buf)
        return buf
    }

    fun writeFrame(output: DataOutputStream, payload: ByteArray) {
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    fun encodeHandshakeFrame(noiseMessage: ByteArray): ByteArray {
        val out = ByteArray(2 + noiseMessage.size)
        out[0] = TAG_HANDSHAKE
        out[1] = WIRE_VERSION
        System.arraycopy(noiseMessage, 0, out, 2, noiseMessage.size)
        return out
    }

    fun encodeAuthMessage(json: JSONObject): ByteArray =
        encodeTaggedAsciiFast(TAG_AUTH, json.toString())

    fun encodeControl(json: JSONObject): ByteArray =
        encodeTaggedAsciiFast(TAG_CONTROL, json.toString())

    /** Encodes raw UTF-8 JSON bytes as a TCP TAG_CONTROL frame. */
    fun wrapControlBytes(jsonBytes: ByteArray): ByteArray {
        val out = ByteArray(1 + jsonBytes.size)
        out[0] = TAG_CONTROL
        System.arraycopy(jsonBytes, 0, out, 1, jsonBytes.size)
        return out
    }

    private fun safeFinite(v: Double): Double = if (v.isFinite()) v else 0.0

    /**
     * Mac Yosei's UDP `0x56 0x09` `onInput` handler ONLY dispatches:
     * 1. Unbuttoned, non-pen `t == "pointer"` with `kind == "move"` (and `p == nil`), OR
     * 2. `t == "fingers"`.
     * All other input events (`pointer drag`, `pointer down`/`up`, `scroll`, `magnify`, `key`,
     * stylus pen/pressure events) MUST travel over reliable TCP so they are neither dropped by
     * Mac's UDP fast-path filter nor reordered around button/key transitions.
     */
    fun isUdpInputEligible(
        kind: String,
        button: Int = 0,
        pen: Boolean = false,
        pressure: Double? = null
    ): Boolean = kind == "move" && !pen && pressure == null && button == 0

    fun isUdpInputEligible(json: JSONObject): Boolean {
        val t = json.optString("t", "")
        if (t == "fingers") return true
        if (t != "pointer") return false
        if (json.optString("kind", "") != "move") return false
        if (json.has("pen") || json.has("p")) return false
        return json.optInt("button", 0) == 0
    }

    /**
     * Control message types that participate in Mac Yosei's `q` / `r` input ordering state.
     * Reliable TCP input messages carry monotonically increasing `q`; UDP input datagrams carry
     * both `q` and `r` (the last reliable TCP `q` sent before them).
     */
    fun isOrderedInputControlType(t: String): Boolean =
        t == "pointer" ||
            t == "scroll" ||
            t == "magnify" ||
            t == "key" ||
            t == "text" ||
            t == "fingers" ||
            t == "smartMagnify"

    /**
     * Stamps `"q":<seq>` (and optional `"r":<reliableSeq>`) into a pre-encoded UTF-8 ASCII JSON
     * object byte array without allocating a JSONObject.
     */
    fun appendInputSeqToJsonBytes(
        jsonBytes: ByteArray,
        seq: Long,
        reliableSeq: Long? = null
    ): ByteArray {
        val closeIdx = jsonBytes.lastIndexOf('}'.code.toByte())
        if (closeIdx <= 0) return jsonBytes
        val sb = sbTL.get()!!
        sb.setLength(0)
        sb.append(",\"q\":").append(seq)
        if (reliableSeq != null) {
            sb.append(",\"r\":").append(reliableSeq)
        }
        sb.append('}')
        val suffixLen = sb.length
        val out = ByteArray(closeIdx + suffixLen)
        System.arraycopy(jsonBytes, 0, out, 0, closeIdx)
        for (i in 0 until suffixLen) {
            out[closeIdx + i] = sb[i].code.toByte()
        }
        return out
    }

    /**
     * Direct zero-JSONObject encoder for high-frequency pointer events (120-240Hz).
     * Emits the exact same JSON schema as [buildPointerControl] directly into UTF-8 ASCII bytes.
     */
    fun encodePointerJsonBytes(
        kind: String,
        x: Double,
        y: Double,
        button: Int = 0,
        mods: Long = 0L,
        pen: Boolean = false,
        pressure: Double? = null,
        tilt: Double? = null,
        azimuth: Double? = null,
        seq: Long? = null,
        reliableSeq: Long? = null
    ): ByteArray {
        val sb = sbTL.get()!!
        sb.setLength(0)
        sb.append("{\"t\":\"pointer\",\"kind\":\"").append(kind)
            .append("\",\"x\":").append(safeFinite(x).coerceIn(0.0, 1.0))
            .append(",\"y\":").append(safeFinite(y).coerceIn(0.0, 1.0))
        if (kind == "down" || kind == "up" || kind == "drag") {
            sb.append(",\"button\":").append(button)
        }
        if (mods != 0L) {
            sb.append(",\"mods\":").append(mods)
        }
        if (pen) {
            sb.append(",\"pen\":1")
            if (pressure != null) sb.append(",\"p\":").append(safeFinite(pressure))
            if (tilt != null) sb.append(",\"tilt\":").append(safeFinite(tilt))
            if (azimuth != null) sb.append(",\"az\":").append(safeFinite(azimuth))
        }
        if (seq != null) {
            sb.append(",\"q\":").append(seq)
        }
        if (reliableSeq != null) {
            sb.append(",\"r\":").append(reliableSeq)
        }
        sb.append('}')
        return asciiStringBuilderToBytes(sb)
    }

    /** Direct zero-JSONObject encoder for high-frequency scroll events. */
    fun encodeScrollJsonBytes(
        x: Double,
        y: Double,
        dx: Double,
        dy: Double,
        kind: String = "change",
        seq: Long? = null
    ): ByteArray {
        val sb = sbTL.get()!!
        sb.setLength(0)
        sb.append("{\"t\":\"scroll\",\"kind\":\"").append(kind)
            .append("\",\"x\":").append(safeFinite(x).coerceIn(0.0, 1.0))
            .append(",\"y\":").append(safeFinite(y).coerceIn(0.0, 1.0))
            .append(",\"dx\":").append(safeFinite(dx))
            .append(",\"dy\":").append(safeFinite(dy))
        if (seq != null) {
            sb.append(",\"q\":").append(seq)
        }
        sb.append('}')
        return asciiStringBuilderToBytes(sb)
    }

    /** Direct zero-JSONObject encoder for high-frequency magnify events. */
    fun encodeMagnifyJsonBytes(
        kind: String,
        x: Double,
        y: Double,
        delta: Double,
        seq: Long? = null
    ): ByteArray {
        val sb = sbTL.get()!!
        sb.setLength(0)
        sb.append("{\"t\":\"magnify\",\"kind\":\"").append(kind)
            .append("\",\"x\":").append(safeFinite(x).coerceIn(0.0, 1.0))
            .append(",\"y\":").append(safeFinite(y).coerceIn(0.0, 1.0))
            .append(",\"dx\":").append(safeFinite(delta))
        if (seq != null) {
            sb.append(",\"q\":").append(seq)
        }
        sb.append('}')
        return asciiStringBuilderToBytes(sb)
    }

    /** Direct zero-JSONObject encoder for high-frequency key events. */
    fun encodeKeyJsonBytes(
        macKeyCode: Int,
        down: Boolean,
        mods: Long = 0L,
        seq: Long? = null
    ): ByteArray {
        val sb = sbTL.get()!!
        sb.setLength(0)
        sb.append("{\"t\":\"key\",\"code\":").append(macKeyCode)
            .append(",\"down\":").append(down)
            .append(",\"mods\":").append(mods)
        if (seq != null) {
            sb.append(",\"q\":").append(seq)
        }
        sb.append('}')
        return asciiStringBuilderToBytes(sb)
    }

    internal fun encodeTaggedAsciiFast(tag: Byte, text: String): ByteArray {
        val n = text.length
        val out = ByteArray(1 + n)
        out[0] = tag
        for (i in 0 until n) {
            val c = text[i].code
            if (c >= 0x80) {
                val utf8 = text.toByteArray(Charsets.UTF_8)
                val fallback = ByteArray(1 + utf8.size)
                fallback[0] = tag
                System.arraycopy(utf8, 0, fallback, 1, utf8.size)
                return fallback
            }
            out[1 + i] = c.toByte()
        }
        return out
    }

    internal fun encodeThreeByteTaggedAsciiFast(tag0: Byte, tag1: Byte, tag2: Byte, text: String): ByteArray {
        val n = text.length
        val out = ByteArray(3 + n)
        out[0] = tag0
        out[1] = tag1
        out[2] = tag2
        for (i in 0 until n) {
            val c = text[i].code
            if (c >= 0x80) {
                val utf8 = text.toByteArray(Charsets.UTF_8)
                val fallback = ByteArray(3 + utf8.size)
                fallback[0] = tag0
                fallback[1] = tag1
                fallback[2] = tag2
                System.arraycopy(utf8, 0, fallback, 3, utf8.size)
                return fallback
            }
            out[3 + i] = c.toByte()
        }
        return out
    }

    private fun asciiStringBuilderToBytes(sb: StringBuilder): ByteArray {
        val n = sb.length
        val out = ByteArray(n)
        for (i in 0 until n) {
            out[i] = sb[i].code.toByte()
        }
        return out
    }

    fun encodeMicPacket(ptsMicros: Long, opusBytes: ByteArray): ByteArray {
        val out = ByteArray(9 + opusBytes.size)
        out[0] = TAG_MIC_PACKET
        putBigEndianLong(out, 1, ptsMicros)
        System.arraycopy(opusBytes, 0, out, 9, opusBytes.size)
        return out
    }

    fun encodeClipboardText(text: String): ByteArray {
        val data = text.toByteArray(Charsets.UTF_8)
        val out = ByteArray(4 + data.size)
        out[0] = TAG_CLIPBOARD_ITEM
        out[1] = CLIPBOARD_TEXT
        out[2] = 0
        out[3] = 0
        System.arraycopy(data, 0, out, 4, data.size)
        return out
    }

    fun encodeClipboardImage(pngBytes: ByteArray, name: String = "image.png"): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val out = ByteArray(4 + nameBytes.size + pngBytes.size)
        out[0] = TAG_CLIPBOARD_ITEM
        out[1] = CLIPBOARD_IMAGE
        out[2] = ((nameBytes.size ushr 8) and 0xff).toByte()
        out[3] = (nameBytes.size and 0xff).toByte()
        System.arraycopy(nameBytes, 0, out, 4, nameBytes.size)
        System.arraycopy(pngBytes, 0, out, 4 + nameBytes.size, pngBytes.size)
        return out
    }

    data class DecodedVideoFrame(
        val keyframe: Boolean,
        val still: Boolean,
        val ptsMicros: Long,
        val sendMicros: Long,
        val hvccData: ByteArray,
        val paramSets: List<ByteArray> = emptyList()
    ) {
        // Local monotonic time attached before handoff. Never part of the wire format.
        internal var udpRecoveredUs: Long? = null
    }

    data class DecodedAudioPacket(
        val ptsMicros: Long,
        val opusData: ByteArray
    )

    data class DecodedClipboardItem(
        val type: Byte,
        val name: String,
        val data: ByteArray
    )

    fun decodeVideoParamSets(payload: ByteArray): List<ByteArray> =
        decodeVideoParamSetsSlice(payload, 0, payload.size, expectTag = true)

    /**
     * Decodes HEVC parameter sets directly from a slice of [payload] with zero intermediate copies.
     * Supports both tagged ([TAG_VIDEO_PARAM_SETS, count, ...]) and untagged ([count, ...]) inline blobs.
     */
    internal fun decodeVideoParamSetsSlice(
        payload: ByteArray,
        offset: Int,
        length: Int,
        expectTag: Boolean = false
    ): List<ByteArray> {
        if (length < 2) return emptyList()
        val end = offset + length
        fun parseFrom(start: Int): Pair<List<ByteArray>, Int> {
            if (start >= end) return emptyList<ByteArray>() to start
            var pos = start
            val count = payload[pos].toInt() and 0xff
            pos++
            if (count == 0) return emptyList<ByteArray>() to pos
            val result = ArrayList<ByteArray>(count)
            for (i in 0 until count) {
                if (pos + 2 > end) return emptyList<ByteArray>() to pos
                val nalLen = ((payload[pos].toInt() and 0xff) shl 8) or (payload[pos + 1].toInt() and 0xff)
                pos += 2
                if (nalLen <= 0 || pos + nalLen > end) return emptyList<ByteArray>() to pos
                result.add(payload.copyOfRange(pos, pos + nalLen))
                pos += nalLen
            }
            return result to pos
        }

        if (expectTag) {
            if (payload[offset] != TAG_VIDEO_PARAM_SETS) return emptyList()
            return parseFrom(offset + 1).first
        }

        if (payload[offset] == TAG_VIDEO_PARAM_SETS) {
            // Distinguish tagged [0x02, count, ...] from untagged [count=2, len0, ...]
            val (tagged, taggedEnd) = parseFrom(offset + 1)
            if (tagged.isNotEmpty() && taggedEnd == end) return tagged
            val (untagged, untaggedEnd) = parseFrom(offset)
            if (untagged.isNotEmpty() && untaggedEnd == end) return untagged
            return if (tagged.isNotEmpty()) tagged else untagged
        }
        return parseFrom(offset).first
    }

    fun decodeVideoFrame(payload: ByteArray): DecodedVideoFrame? {
        if (payload.size < 18 || payload[0] != TAG_VIDEO_FRAME) return null
        val flags = payload[1].toInt() and 0xff
        val ptsMicros = getBigEndianLong(payload, 2)
        val sendMicros = getBigEndianLong(payload, 10)
        val hvcc = payload.copyOfRange(18, payload.size)
        return DecodedVideoFrame(
            keyframe = (flags and 0x01) != 0,
            still = (flags and 0x02) != 0,
            ptsMicros = ptsMicros,
            sendMicros = sendMicros,
            hvccData = hvcc
        )
    }

    fun decodeAudioPacket(payload: ByteArray): DecodedAudioPacket? {
        if (payload.size < 10 || payload[0] != TAG_AUDIO_PACKET) return null
        val ptsMicros = getBigEndianLong(payload, 1)
        return DecodedAudioPacket(
            ptsMicros = ptsMicros,
            opusData = payload.copyOfRange(9, payload.size)
        )
    }

    fun decodeClipboardItem(payload: ByteArray): DecodedClipboardItem? {
        if (payload.size < 4 || payload[0] != TAG_CLIPBOARD_ITEM) return null
        val type = payload[1]
        val nameLen = ((payload[2].toInt() and 0xff) shl 8) or (payload[3].toInt() and 0xff)
        if (4 + nameLen > payload.size) return null
        val name = String(payload, 4, nameLen, Charsets.UTF_8)
        val data = payload.copyOfRange(4 + nameLen, payload.size)
        return DecodedClipboardItem(type, name, data)
    }

    fun encodeClipboardChunkData(
        transferId: Long,
        offset: Int,
        total: Int,
        source: ByteArray,
        sliceOffset: Int = 0,
        sliceLength: Int = source.size - sliceOffset
    ): ByteArray {
        val out = ByteArray(18 + sliceLength)
        out[0] = TAG_CLIPBOARD_CHUNK
        out[1] = CLIPBOARD_CHUNK_DATA
        putBigEndianLong(out, 2, transferId)
        putBigEndianInt(out, 10, offset)
        putBigEndianInt(out, 14, total)
        System.arraycopy(source, sliceOffset, out, 18, sliceLength)
        return out
    }

    fun encodeClipboardChunkAck(transferId: Long, ackedOffset: Int): ByteArray {
        val out = ByteArray(14)
        out[0] = TAG_CLIPBOARD_CHUNK
        out[1] = CLIPBOARD_CHUNK_ACK
        putBigEndianLong(out, 2, transferId)
        putBigEndianInt(out, 10, ackedOffset)
        return out
    }

    sealed class DecodedClipboardChunkPacket {
        data class Data(
            val transferId: Long,
            val offset: Int,
            val total: Int,
            val data: ByteArray
        ) : DecodedClipboardChunkPacket()

        data class Ack(
            val transferId: Long,
            val ackedOffset: Int
        ) : DecodedClipboardChunkPacket()
    }

    fun decodeClipboardChunk(payload: ByteArray): DecodedClipboardChunkPacket? {
        if (payload.size < 14 || payload[0] != TAG_CLIPBOARD_CHUNK) return null
        val subtag = payload[1]
        val transferId = getBigEndianLong(payload, 2)
        val field10 = getBigEndianInt(payload, 10)
        return when (subtag) {
            CLIPBOARD_CHUNK_ACK -> {
                if (payload.size != 14) return null
                DecodedClipboardChunkPacket.Ack(transferId = transferId, ackedOffset = field10)
            }
            CLIPBOARD_CHUNK_DATA -> {
                if (payload.size < 19 || payload.size > 18 + CLIPBOARD_CHUNK_MAX_PAYLOAD) return null
                val total = getBigEndianInt(payload, 14)
                val sliceLen = payload.size - 18
                if (total < 4 || total > CLIPBOARD_MAX_TOTAL_BYTES) return null
                if (field10 < 0 || field10 > total || sliceLen > total - field10) return null
                DecodedClipboardChunkPacket.Data(
                    transferId = transferId,
                    offset = field10,
                    total = total,
                    data = payload.copyOfRange(18, payload.size)
                )
            }
            else -> null
        }
    }

    internal fun putBigEndianInt(dst: ByteArray, offset: Int, v: Int) {
        dst[offset] = (v ushr 24).toByte()
        dst[offset + 1] = (v ushr 16).toByte()
        dst[offset + 2] = (v ushr 8).toByte()
        dst[offset + 3] = v.toByte()
    }

    internal fun putBigEndianLong(dst: ByteArray, offset: Int, v: Long) {
        dst[offset] = (v ushr 56).toByte()
        dst[offset + 1] = (v ushr 48).toByte()
        dst[offset + 2] = (v ushr 40).toByte()
        dst[offset + 3] = (v ushr 32).toByte()
        dst[offset + 4] = (v ushr 24).toByte()
        dst[offset + 5] = (v ushr 16).toByte()
        dst[offset + 6] = (v ushr 8).toByte()
        dst[offset + 7] = v.toByte()
    }

    internal fun getBigEndianInt(src: ByteArray, offset: Int): Int =
        ((src[offset].toInt() and 0xff) shl 24) or
            ((src[offset + 1].toInt() and 0xff) shl 16) or
            ((src[offset + 2].toInt() and 0xff) shl 8) or
            (src[offset + 3].toInt() and 0xff)

    internal fun getBigEndianLong(src: ByteArray, offset: Int): Long =
        ((src[offset].toLong() and 0xffL) shl 56) or
            ((src[offset + 1].toLong() and 0xffL) shl 48) or
            ((src[offset + 2].toLong() and 0xffL) shl 40) or
            ((src[offset + 3].toLong() and 0xffL) shl 32) or
            ((src[offset + 4].toLong() and 0xffL) shl 24) or
            ((src[offset + 5].toLong() and 0xffL) shl 16) or
            ((src[offset + 6].toLong() and 0xffL) shl 8) or
            (src[offset + 7].toLong() and 0xffL)

    // --- Handshake & Control JSON builders ---

    fun buildHandshakePayload(
        deviceName: String,
        knowsHost: Boolean,
        privateVPN: Boolean = false
    ): ByteArray {
        val json = JSONObject().apply {
            put("name", deviceName)
            put("knows", knowsHost)
            put("clipboardChunks", true)
            if (privateVPN) put("privateVPN", true)
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun buildBuiltInSignInControl(): JSONObject = JSONObject().apply {
        put("t", "builtInSignIn")
    }

    fun buildBuiltInJoinControl(authUrl: String): JSONObject = JSONObject().apply {
        put("t", "builtInJoin")
        put("msg", authUrl)
    }

    fun buildHelloControl(
        widthPoints: Int,
        heightPoints: Int,
        scale: Double,
        hz: Int,
        deviceName: String,
        modelName: String,
        beside: Boolean,
        audioEnabled: Boolean,
        udpEnabled: Boolean,
        qualityMode: QualityMode,
        sessionMode: SessionMode
    ): JSONObject = JSONObject().apply {
        put(
            "t",
            when (sessionMode) {
                SessionMode.DESKTOP -> "hello"
                SessionMode.KEYS_ONLY -> "keys"
                SessionMode.CONTROLLER_ONLY -> "controller"
            }
        )
        put("w", widthPoints)
        put("h", heightPoints)
        put("scale", scale.toInt().coerceIn(1, 3))
        put("hz", hz)
        put("fps", hz.toDouble())
        put("device", deviceName)
        put("model", modelName)
        put("icon", "ipad")
        put("beside", beside)
        put("muted", !audioEnabled)
        put("udp", if (udpEnabled) 1 else 0)
        put("v", WIRE_VERSION.toInt())
        put("knows", if (udpEnabled && sessionMode == SessionMode.DESKTOP) {
            UDP_VIDEO_CAPABILITIES
        } else {
            FULL_CAPABILITIES
        })
    }

    fun buildCanvasControl(
        widthPoints: Int,
        heightPoints: Int,
        scale: Double,
        hz: Int
    ): JSONObject = JSONObject().apply {
        put("t", "canvas")
        put("w", widthPoints)
        put("h", heightPoints)
        put("scale", scale.toInt().coerceIn(1, 3))
        put("hz", hz)
        put("fps", hz.toDouble())
    }

    fun buildScreensControl(beside: Boolean): JSONObject = JSONObject().apply {
        put("t", "screens")
        put("kind", if (beside) "beside" else "only")
        put("beside", beside)
    }

    fun buildVideoQualityControl(qualityMode: QualityMode): JSONObject = JSONObject().apply {
        // Mac Yosei handleControl (0x10027cf1c): listens on t="data" with kind="low"|"saver" for Low Data Mode.
        put("t", "data")
        put("kind", qualityMode.wireValue)
    }

    fun buildAppsListControl(): JSONObject = JSONObject().apply {
        put("t", "apps")
        put("kind", "list")
    }

    fun buildActivateAppControl(bundleId: String): JSONObject = JSONObject().apply {
        put("t", "apps")
        put("kind", "activate")
        put("msg", bundleId)
    }

    fun buildAppWindowsListControl(bundleId: String): JSONObject = JSONObject().apply {
        put("t", "appWindows")
        put("kind", "list")
        put("msg", bundleId)
    }

    fun buildActivateWindowControl(windowId: Int, bundleId: String? = null): JSONObject = JSONObject().apply {
        // Mac Yosei handleControl (0x10027ee84): raising a specific app window uses kind="raise" + msg=bundleId + code=windowId.
        put("t", "appWindows")
        put("kind", "raise")
        put("code", windowId)
        if (!bundleId.isNullOrBlank()) put("msg", bundleId)
    }

    fun buildWindowsListControl(): JSONObject = JSONObject().apply {
        put("t", "windows")
        put("kind", "list")
    }

    fun buildBringWindowControl(windowId: Int? = null): JSONObject = JSONObject().apply {
        put("t", "windows")
        put("kind", "bring")
        if (windowId != null) put("code", windowId)
    }

    fun buildScreenEdgeControl(edge: String, action: String): JSONObject = JSONObject().apply {
        put("t", "screenEdge")
        put("kind", edge)   // "menuBar" | "dock"
        put("msg", action)  // "reveal" | "toggle" | "hide" | "edgeTap" (3497 with screenEdgeState)
    }

    fun buildAudioDestinationControl(dest: AudioDestination): JSONObject = JSONObject().apply {
        put("t", "audioOutput")
        put("kind", dest.wireValue) // "mac" | "device" | "both"
    }

    fun buildSetVolumeControl(volume: Double): JSONObject = JSONObject().apply {
        // Mac Yosei handleControl (0x10027e590): media setVolume reads Control.x (Double in 0.0..1.0).
        put("t", "media")
        put("kind", "setVolume")
        put("x", safeFinite(volume).coerceIn(0.0, 1.0))
    }

    fun buildMicControl(enabled: Boolean): JSONObject = JSONObject().apply {
        put("t", "mic")
        put("kind", if (enabled) "on" else "off")
    }

    fun buildDictateControl(): JSONObject = JSONObject().apply {
        put("t", "dictate")
    }

    fun buildAgentControl(action: String, agentId: String? = null): JSONObject = JSONObject().apply {
        // Mac Yosei handleControl (0x10027ce40): agent stop reads target identifier from Control.msg.
        put("t", "agent")
        put("kind", action) // "pause" | "resume" | "takeover" | "stop" | "stopAll"
        if (!agentId.isNullOrBlank()) {
            put("msg", agentId)
            put("agent", agentId)
        }
    }

    fun buildAgentAskReply(requestId: String, allow: Boolean, alwaysAllow: Boolean = false): JSONObject =
        JSONObject().apply {
            put("t", "agentAsk")
            put("kind", if (allow) "allow" else "deny")
            put("msg", requestId)
            if (alwaysAllow) put("v", 1)
        }

    fun buildAgentLogRequest(): JSONObject = JSONObject().apply {
        put("t", "agentLog")
        put("kind", "list")
    }

    /**
     * Mac Yosei InputInjector.spaces (0x1004a1c14) expects gesture phases ("begin" | "change" | "end" | "cancel")
     * with normalized progress [dx] and velocity [vx].
     */
    fun buildSpacesGestureControl(
        kind: String,
        dx: Double? = null,
        vx: Double? = null
    ): JSONObject = JSONObject().apply {
        put("t", "spaces")
        put("kind", kind)
        if (dx != null) put("dx", safeFinite(dx))
        if (vx != null) put("vx", safeFinite(vx))
    }

    /**
     * Builds the 3-step spaces gesture sequence ("begin" -> "change" -> "end") that satisfies
     * Mac Yosei's commit threshold (|dx| >= 0.5 and matching velocity sign).
     */
    fun buildSpacesSwitchSequence(direction: String): List<JSONObject> {
        val sign = if (direction == "left") 1.0 else -1.0
        val dx = 0.65 * sign
        val vx = 1.5 * sign
        return listOf(
            buildSpacesGestureControl("begin"),
            buildSpacesGestureControl("change", dx = dx),
            buildSpacesGestureControl("end", dx = dx, vx = vx)
        )
    }

    fun buildSpacesControl(direction: String): JSONObject =
        buildSpacesGestureControl(
            kind = "end",
            dx = if (direction == "left") 0.65 else -0.65,
            vx = if (direction == "left") 1.5 else -1.5
        )

    fun buildExposeControl(bundleId: String? = null): JSONObject = JSONObject().apply {
        // Mac Yosei handleControl (0x10027f900): t="expose" requires msg=bundleId (returns no-op if msg is empty).
        put("t", "expose")
        if (!bundleId.isNullOrBlank()) put("msg", bundleId)
    }

    internal fun normalizePadModel(model: String): String = when (model.lowercase()) {
        "xbox" -> "xbox"
        "dualsense", "ps5", "playstation" -> "dualSense"
        else -> model
    }

    fun buildPadEnableControl(enabled: Boolean, model: String = "dualSense"): JSONObject = JSONObject().apply {
        // Mac Yosei pad.model enum (0x100639418) is case-sensitive: "xbox" | "dualSense".
        put("t", "pad")
        put("kind", if (enabled) "on" else "off")
        put("model", normalizePadModel(model))
    }

    /**
     * Mac Yosei v0.9.29 handleControl (0x100278400): t="follow" accepts comma-separated tokens from
     * {"fill", "caret", "context", "menuBar", "barSlide"} (0x10062b7d8). Including "fill" makes Mac
     * automatically resize windows to fit the virtual display resolution on connect and app switch.
     */
    fun buildFillWindowsControl(enabled: Boolean): JSONObject = JSONObject().apply {
        put("t", "follow")
        put("kind", if (enabled) "fill,caret,context" else "caret,context")
    }

    fun buildSmartZoomControl(x: Double, y: Double): JSONObject = JSONObject().apply {
        put("t", "smartMagnify")
        put("x", x.coerceIn(0.0, 1.0))
        put("y", y.coerceIn(0.0, 1.0))
    }

    fun buildPointerControl(
        kind: String,
        x: Double,
        y: Double,
        button: Int = 0,
        mods: Long = 0L,
        pen: Boolean = false,
        pressure: Double? = null,
        tilt: Double? = null,
        azimuth: Double? = null
    ): JSONObject = JSONObject().apply {
        put("t", "pointer")
        put("kind", kind)
        put("x", x.coerceIn(0.0, 1.0))
        put("y", y.coerceIn(0.0, 1.0))
        if (kind == "down" || kind == "up" || kind == "drag") {
            put("button", button)
        }
        if (mods != 0L) put("mods", mods)
        if (pen) {
            put("pen", 1)
            if (pressure != null) put("p", pressure)
            if (tilt != null) put("tilt", tilt)
            if (azimuth != null) put("az", azimuth)
        }
    }

    fun buildScrollControl(
        x: Double,
        y: Double,
        dx: Double,
        dy: Double,
        kind: String = "change"
    ): JSONObject = JSONObject().apply {
        put("t", "scroll")
        put("kind", kind)
        put("x", x.coerceIn(0.0, 1.0))
        put("y", y.coerceIn(0.0, 1.0))
        put("dx", dx)
        put("dy", dy)
    }

    fun buildMagnifyControl(
        kind: String,
        x: Double,
        y: Double,
        delta: Double
    ): JSONObject = JSONObject().apply {
        put("t", "magnify")
        put("kind", kind)
        put("x", x.coerceIn(0.0, 1.0))
        put("y", y.coerceIn(0.0, 1.0))
        put("dx", delta)
    }

    fun buildKeyControl(
        macKeyCode: Int,
        down: Boolean,
        mods: Long = 0L
    ): JSONObject = JSONObject().apply {
        put("t", "key")
        put("code", macKeyCode)
        put("down", down)
        put("mods", mods)
    }

    fun buildTextControl(text: String): JSONObject = JSONObject().apply {
        put("t", "text")
        put("msg", text)
    }

    fun buildMediaControl(kind: String): JSONObject = JSONObject().apply {
        put("t", "media")
        put("kind", kind)
    }

    fun buildKeyframeRequest(udpLoss: Boolean = false): JSONObject = JSONObject().apply {
        put("t", "keyframe")
        // Mac 3500 +336c30 reads Control.msg. "loss" checks liveAtomic;
        // surface/decoder/probe requests must remain unqualified.
        if (udpLoss) put("msg", "loss")
    }

    fun buildPingControl(t0Micros: Long): JSONObject = JSONObject().apply {
        put("t", "ping")
        put("t0", t0Micros)
    }

    internal fun buildRefreshControl(): JSONObject = JSONObject().put("t", "refresh")

    fun buildByeControl(): JSONObject = JSONObject().apply {
        put("t", "bye")
    }

    // -------------------------------------------------------------------------
    // Native Mac Yosei `unlock/1` (`FaceUnlockWire` / `yosei.unlock.v1`)
    // -------------------------------------------------------------------------

    data class UnlockHostState(
        val locked: Boolean = false,
        val setUp: Boolean = false,
        val why: String? = null,
        val account: String? = null,
        val away: Boolean = false,
        val reportedLock: Boolean? = null
    )

    data class UnlockWireResult(
        val ok: Boolean,
        val why: String? = null,
        val keyBase64: String? = null,
        val version: Int = 0
    )

    fun buildUnlockHelloControl(): JSONObject = JSONObject().apply {
        put("t", "unlock")
        put("kind", "hello")
    }

    fun buildUnlockSetUpControl(
        password: String,
        signingKeyX963Base64: String,
        biometry: String = "faceID"
    ): JSONObject = JSONObject().apply {
        // Mac Yosei v0.9.29 FaceUnlockWire.SetUp.password is Swift `Data` (Base64-encoded UTF-8 bytes)
        val passwordB64 = java.util.Base64.getEncoder()
            .encodeToString(password.toByteArray(Charsets.UTF_8))
        val payload = JSONObject().apply {
            put("password", passwordB64)
            put("signingKey", signingKeyX963Base64)
            if (biometry.isNotBlank()) put("biometry", biometry)
        }
        put("t", "unlock")
        put("kind", "setUp")
        put("msg", payload.toString())
    }

    fun buildUnlockBeginControl(): JSONObject = JSONObject().apply {
        put("t", "unlock")
        put("kind", "begin")
    }

    fun buildUnlockApproveControl(
        nonceBase64: String,
        signatureDerBase64: String,
        keyBase64: String,
        version: Int
    ): JSONObject = JSONObject().apply {
        val payload = JSONObject().apply {
            put("nonce", nonceBase64)
            put("signature", signatureDerBase64)
            put("key", keyBase64)
            put("version", version)
        }
        put("t", "unlock")
        put("kind", "approve")
        put("msg", payload.toString())
    }

    fun buildUnlockForgetControl(): JSONObject = JSONObject().apply {
        put("t", "unlock")
        put("kind", "forget")
    }

    fun buildUnlockAwayControl(enabled: Boolean): JSONObject = JSONObject().apply {
        put("t", "unlock")
        put("kind", "away")
        put("code", if (enabled) 1 else 0)
    }

    fun parseUnlockState(msg: String?): UnlockHostState? {
        if (msg.isNullOrBlank()) return null
        return try {
            val o = JSONObject(msg)
            UnlockHostState(
                locked = o.optBoolean("locked", false),
                setUp = o.optBoolean("setUp", false),
                why = o.optString("why", "").takeIf { it.isNotBlank() },
                account = o.optString("account", "").takeIf { it.isNotBlank() },
                away = o.optBoolean("away", false),
                reportedLock = o.opt("locked") as? Boolean
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseUnlockChallengeNonce(msg: String?): String? {
        if (msg.isNullOrBlank()) return null
        return try {
            JSONObject(msg).optString("nonce", "").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun parseUnlockResult(msg: String?): UnlockWireResult? {
        if (msg.isNullOrBlank()) return null
        return try {
            val o = JSONObject(msg)
            UnlockWireResult(
                ok = o.optBoolean("ok", false),
                why = o.optString("why", "").takeIf { it.isNotBlank() },
                keyBase64 = o.optString("key", "").takeIf { it.isNotBlank() },
                version = o.optInt("version", 0)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun localizeUnlockRefusal(why: String?, isZh: Boolean): String = when (why) {
        "wrongPassword" -> if (isZh) "Mac 登录密码不正确" else "Incorrect Mac login password"
        "passwordChanged" -> if (isZh) "Mac 密码已更改，请重新配置自动解锁" else "Mac password changed; please set up unlock again"
        "awayOff" -> if (isZh) "Mac 尚未允许通过 Tailscale 远程解锁，请在局域网开启「允许远程解锁」" else "Remote unlock over Tailscale is off on this Mac"
        "away" -> if (isZh) "请在局域网连接 Mac 时进行首次设置" else "Please set up unlock on your local network first"
        "notDark" -> if (isZh) "远程解锁需先开启 Mac 暗屏（黑屏）模式" else "Remote unlock requires Mac screen curtain mode"
        "notLocked" -> if (isZh) "Mac 已处于解锁状态" else "Mac is already unlocked"
        "notSetUp" -> if (isZh) "此 Mac 尚未配置自动解锁" else "Auto-unlock is not set up on this Mac"
        "paused" -> if (isZh) "自动解锁已暂停，请先手动解锁一次 Mac 后自动恢复" else "Auto-unlock paused; unlock Mac manually once to resume"
        "busy" -> if (isZh) "Mac 正在执行解锁，请稍候" else "Mac is already unlocking"
        "viewOnly" -> if (isZh) "当前会话为仅查看模式，无法解锁" else "Session is view-only"
        "expired" -> if (isZh) "解锁挑战已过期，请重试" else "Unlock challenge expired"
        "badSignature", "wrongKey" -> if (isZh) "密钥校验失败，请重新配置自动解锁" else "Key verification failed; please set up unlock again"
        "noField" -> if (isZh) "未检测到锁屏密码框，请手动输入或唤醒屏幕后重试" else "No lock-screen password field detected"
        "interrupted" -> if (isZh) "检测到本机键盘干预，已取消自动输入" else "Cancelled because local Mac keyboard input was detected"
        "tooManyTries" -> if (isZh) "尝试次数过多，请稍后再试" else "Too many attempts; please try again later"
        "locked" -> if (isZh) "请先解锁 Mac 后再进行首次设置" else "Unlock your Mac first before setting up auto-unlock"
        "unavailable" -> if (isZh) "当前 Mac 暂不可用自动解锁" else "Auto-unlock is unavailable on this Mac"
        else -> if (isZh) "自动解锁未完成${if (why.isNullOrBlank()) "" else " ($why)"}" else "Auto-unlock failed${if (why.isNullOrBlank()) "" else " ($why)"}"
    }
}
