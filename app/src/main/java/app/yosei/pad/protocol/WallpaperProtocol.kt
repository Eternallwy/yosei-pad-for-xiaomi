package app.yosei.pad.protocol

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToInt

/** Mac 0.9.35 advertises the still separately from the transient resize phases. */
internal object WallpaperProtocol {
    const val CAPABILITY = "wallpaperPhase"
    const val TAG: Byte = YoseiWire.TAG_WALLPAPER
    private const val HEADER_BYTES = 3
    private const val MAX_META_BYTES = 0xffff
    private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

    sealed interface Event
    data class Metadata(
        val space: String?,
        val hash: String,
        val width: Int,
        val height: Int,
        val top: Int?,
        val bottom: Int?
    ) : Event
    data object Clear : Event
    data object Hold : Event
    data object Fade : Event
    data object End : Event

    // Keep a slice of the reader's immutable frame until the request has
    // been matched. Do not copy large, late or unsolicited frames on TCP.
    class Image(val metadata: Metadata, private val frame: ByteArray, private val start: Int) {
        val size: Int get() = frame.size - start
        val bytes: ByteArray get() = frame.copyOfRange(start, frame.size)
    }

    fun request(hash: String): JSONObject {
        require(validHash(hash))
        return JSONObject().put("t", "wantWallpaper").put("msg", hash)
    }

    fun decodeControl(json: JSONObject): Event? = when (json.opt("t")) {
        "wallpaperMeta" -> if (json.opt("kind") == "clear") {
            Clear
        } else {
            (json.opt("msg") as? String)?.let(::parseMetadata)
        }
        "wallpaper" -> when {
            // A legacy host can send a phase-less signal. Release any overlay
            // instead of starting a hold that will never receive a fade.
            json.isNull("kind") -> End
            json.opt("kind") == "hold" -> Hold
            json.opt("kind") == "fade" -> Fade
            else -> null
        }
        else -> null
    }

    /** Full TCP payload: 0x09, UInt16 big-endian JSON byte count, UTF-8 metadata, JPEG. */
    fun decodeFrame(frame: ByteArray, rejected: (String) -> Unit = {}): Image? {
        fun reject(reason: String): Image? {
            rejected(reason)
            return null
        }
        if (frame.size <= HEADER_BYTES || frame[0] != TAG) return reject("header")
        val count = ((frame[1].toInt() and 0xff) shl 8) or (frame[2].toInt() and 0xff)
        val offset = HEADER_BYTES + count
        if (count == 0 || offset >= frame.size) return reject("metadata length")
        if (frame.size - offset > MAX_IMAGE_BYTES) return reject("payload length")
        val metadata = parseMetadata(String(frame, HEADER_BYTES, count, Charsets.UTF_8))
            ?: return reject("metadata fields")
        return Image(metadata, frame, offset)
    }

    private fun validHash(value: String): Boolean =
        value.length in 1..64 && value.none { it.isWhitespace() || it.isISOControl() }

    private fun parseMetadata(raw: String): Metadata? {
        if (raw.length !in 1..MAX_META_BYTES || '\uFFFD' in raw) return null
        // The same UTF-8 metadata is carried as msg and in the binary prefix.
        val obj = try {
            JSONObject(raw.removePrefix("\uFEFF"))
        } catch (_: JSONException) {
            return null
        }
        val hash = obj.opt("hash") as? String ?: return null
        val space = obj.opt("space") as? String
        if (space != null && space.length > 256) return null
        if (!validHash(hash)) return null
        return Metadata(
            space = space,
            hash = hash,
            width = dimension(obj.opt("w")) ?: return null,
            height = dimension(obj.opt("h")) ?: return null,
            top = color(obj.optJSONArray("top")),
            bottom = color(obj.optJSONArray("bottom"))
        )
    }

    private fun dimension(value: Any?): Int? {
        val number = (value as? Number)?.toDouble() ?: return null
        return number.toInt().takeIf { it > 0 && it.toDouble() == number }
    }

    private fun color(rgb: JSONArray?): Int? {
        if (rgb == null || rgb.length() != 3) return null
        var result = 0xff
        for (index in 0..2) {
            val component = (rgb.opt(index) as? Number)?.toDouble() ?: return null
            if (component !in 0.0..1.0) return null
            result = (result shl 8) or (component * 255.0).roundToInt()
        }
        return result
    }
}
