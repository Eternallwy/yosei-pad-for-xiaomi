package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class WallpaperProtocolTest {
    private val hash = "c0ffee".repeat(4)
    private val meta = JSONObject()
        .put("space", "桌面一")
        .put("hash", hash)
        .put("w", 2560)
        .put("h", 1600)
        .put("top", org.json.JSONArray("[0.0,0.5,1.0]"))
        .put("bottom", org.json.JSONArray("[1,0,0]"))
    private val image = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())

    private fun announcement(body: String) = JSONObject().put("t", "wallpaperMeta").put("msg", body)

    private fun frame(body: String, bytes: ByteArray = image): ByteArray {
        val json = body.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(3 + json.size + bytes.size)
            .put(0x09.toByte()).putShort(json.size.toShort()).put(json).put(bytes).array()
    }

    @Test
    fun announcementAndRequestUseMsg() {
        val decoded = WallpaperProtocol.decodeControl(announcement(meta.toString()))
        assertEquals(
            WallpaperProtocol.Metadata("桌面一", hash, 2560, 1600, 0xff0080ff.toInt(), 0xffff0000.toInt()),
            decoded
        )
        val request = WallpaperProtocol.request(hash)
        assertEquals("wantWallpaper", request.getString("t"))
        assertEquals(hash, request.getString("msg"))
    }

    @Test
    fun phaseEndsWhenKindIsOmittedAndClearIsExplicit() {
        val command = JSONObject().put("t", "wallpaper")
        assertSame(WallpaperProtocol.Hold, WallpaperProtocol.decodeControl(command.put("kind", "hold")))
        assertSame(WallpaperProtocol.Fade, WallpaperProtocol.decodeControl(command.put("kind", "fade")))
        assertNull(WallpaperProtocol.decodeControl(command.put("kind", "future")))
        command.remove("kind")
        assertSame(WallpaperProtocol.End, WallpaperProtocol.decodeControl(command))
        command.put("t", "wallpaperMeta")
        assertNull(WallpaperProtocol.decodeControl(command))
        assertSame(WallpaperProtocol.Clear, WallpaperProtocol.decodeControl(command.put("kind", "clear")))
        assertNull(WallpaperProtocol.decodeControl(command.put("t", "spacesTransition")))
    }

    @Test
    fun binaryUsesUnsignedBigEndianByteCountAndRetainsExactJpegBytes() {
        val json = meta.put("extra", "x".repeat(32768)).toString()
        val result = requireNotNull(WallpaperProtocol.decodeFrame(frame(json)))
        assertEquals(WallpaperProtocol.decodeControl(announcement(json)), result.metadata)
        assertArrayEquals(image, result.bytes)
    }

    @Test
    fun optionalSpaceAndMissingColorsDoNotPreventCaching() {
        meta.remove("space")
        meta.remove("top")
        meta.put("bottom", org.json.JSONArray("[1,2]"))
        assertEquals(
            WallpaperProtocol.Metadata(null, hash, 2560, 1600, null, null),
            WallpaperProtocol.decodeControl(announcement(meta.toString()))
        )
    }

    @Test
    fun frameDiagnosticsNeverIncludeContentAndBomIsTolerated() {
        val reasons = mutableListOf<String>()
        val payload = frame("\uFEFF$meta")
        assertArrayEquals(image, WallpaperProtocol.decodeFrame(payload) { reasons.add(it) }?.bytes)
        for (bad in listOf(byteArrayOf(9), byteArrayOf(9, 1, 1, 5), frame("private"), frame(meta.toString(), ByteArray(2097153)))) {
            assertNull(WallpaperProtocol.decodeFrame(bad) { reasons.add(it) })
        }
        assertEquals(listOf("header", "metadata length", "metadata fields", "payload length"), reasons)
    }

    @Test
    fun invalidMetadataOrFrameIsIgnored() {
        val body = meta.toString()
        assertNull(WallpaperProtocol.decodeFrame(byteArrayOf(9, 0)))
        assertNull(WallpaperProtocol.decodeFrame(frame(body).apply { this[0] = 8 }))
        assertNull(WallpaperProtocol.decodeFrame(frame(body).apply { this[1] = -1 }))
        assertNull(WallpaperProtocol.decodeFrame(frame("")))
        assertNull(WallpaperProtocol.decodeFrame(frame("{broken")))
        assertNull(WallpaperProtocol.decodeFrame(frame(body, byteArrayOf())))
        assertNull(WallpaperProtocol.decodeFrame(frame(body, ByteArray(2 * 1024 * 1024 + 1))))
        assertNotNull(WallpaperProtocol.decodeFrame(frame(body, ByteArray(2 * 1024 * 1024))))
        for (bad in listOf("", " ", 32, "a".repeat(65))) {
            assertNull(WallpaperProtocol.decodeControl(announcement(JSONObject(body).put("hash", bad).toString())))
        }
        for (bad in listOf(-1, 0, 0.5, 4294967297L)) {
            assertNull(WallpaperProtocol.decodeFrame(frame(JSONObject(body).put("w", bad).toString())))
        }
    }
}
