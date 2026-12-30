package app.yosei.pad.protocol

import app.yosei.pad.crypto.NoiseCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/** Exercise the actual framed TCP path in both directions, including a reply larger than 64 KiB. */
class WallpaperLoopbackTest {
    @get:Rule val cache = TemporaryFolder()

    private fun jpeg(): ByteArray {
        // Optional local replay. Only the image bytes are used, never the filename or host metadata.
        System.getenv("YOSEI_TEST_WALLPAPER")?.takeIf { it.isNotBlank() }?.let {
            val file = File(it)
            require(file.length() in 65_537L..2_097_152L)
            return file.readBytes()
        }
        val pixels = BufferedImage(768, 480, BufferedImage.TYPE_INT_RGB)
        val random = Random(12)
        val row = IntArray(pixels.width)
        repeat(pixels.height) { y ->
            for (x in row.indices) row[x] = random.nextInt()
            pixels.setRGB(0, y, pixels.width, 1, row, 0, pixels.width)
        }
        return ByteArrayOutputStream().use {
            check(ImageIO.write(pixels, "jpeg", it))
            it.toByteArray()
        }
    }

    @Test fun largeReplyReachesDiskAndReconnectDoesNotRequestItAgain() {
        val address = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, address).use { listener ->
            Socket(address, listener.localPort).use { pad ->
                listener.accept().use { mac -> exchange(pad, mac) }
            }
        }
    }

    private fun exchange(pad: Socket, mac: Socket) {
        val image = jpeg()
        assertTrue(image.size in 65_537..2_097_152)
        val hash = "00abcdef01234567"
        val meta = JSONObject().put("hash", hash).put("space", "桌面一")
            .put("w", 1706).put("h", 1066).toString()
        val announcement = JSONObject().put("t", "wallpaperMeta").put("msg", meta)
        val header = meta.toByteArray(Charsets.UTF_8)
        val response = ByteBuffer.allocate(3 + header.size + image.size)
            .put(0x09.toByte()).putShort(header.size.toShort()).put(header).put(image).array()
        val outbound = ByteArray(32) { it.toByte() }
        val inbound = ByteArray(32) { (it + 32).toByte() }
        pad.soTimeout = 5_000
        mac.soTimeout = 5_000
        val padIn = DataInputStream(pad.getInputStream())
        val macIn = DataInputStream(mac.getInputStream())
        val padRx = NoiseCipher(inbound)
        val macRx = NoiseCipher(outbound)
        val writer = SessionWriter(pad, DataOutputStream(pad.getOutputStream()), NoiseCipher(outbound))
        val host = SessionWriter(mac, DataOutputStream(mac.getOutputStream()), NoiseCipher(inbound))
        val lock = Any()
        val scope = CoroutineScope(Dispatchers.Default)
        val requests = AtomicInteger()
        val wallpaper = SessionWallpaper<BufferedImage>(
            lock, scope, { cache.root }, true, {},
            { _, control ->
                requests.incrementAndGet()
                writer.enqueueOptional(YoseiWire.encodeControl(control))
            },
            // ImageIO.read closes the ImageInputStream itself after successful decoding.
            { bytes -> ImageIO.read(MemoryCacheImageInputStream(bytes.inputStream())) },
            retryMs = 10_000
        )
        fun control(bytes: ByteArray): JSONObject {
            assertEquals(YoseiWire.TAG_CONTROL, bytes[0])
            return JSONObject(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
        }
        fun announce(gen: Long) {
            assertTrue(host.enqueue(YoseiWire.encodeControl(announcement)))
            val event = control(padRx.decrypt(YoseiWire.readFrame(padIn)))
            synchronized(lock) {
                wallpaper.reset()
                wallpaper.start(gen, "paired-host")
                wallpaper.configureHello(DisplayConfig(1706, 1066, 2.0, 60).hello("Tablet", "Xiaomi"), true)
                wallpaper.control(event)
            }
        }
        fun visible() = runBlocking {
            withTimeout(5_000) {
                requireNotNull(wallpaper.view.first { it.meta?.hash == hash && it.bitmap != null }.bitmap)
            }
        }
        try {
            announce(1)
            val request = control(macRx.decrypt(YoseiWire.readFrame(macIn)))
            assertEquals("wantWallpaper", request.getString("t"))
            assertEquals(hash, request.getString("msg"))
            assertTrue(host.enqueue(response))
            val received = padRx.decrypt(YoseiWire.readFrame(padIn))
            assertTrue(wallpaper.dispatchBinary(1, received))
            val first = visible()
            runBlocking {
                withTimeout(5_000) {
                    while (cache.root.walk().none { it.extension == "jpg" }) delay(10)
                }
            }
            announce(2)
            val second = visible()
            assertNotSame(first, second)
            assertEquals(first.width, second.width)
            assertEquals(first.height, second.height)
            assertEquals(1, requests.get())
            assertTrue(image.contentEquals(cache.root.walk().single { it.extension == "jpg" }.readBytes()))
        } finally {
            synchronized(lock) { wallpaper.reset() }
            runBlocking {
                scope.coroutineContext.job.cancelAndJoin()
                withTimeout(5_000) {
                    writer.finish(graceful = false).join()
                    host.finish(graceful = false).join()
                }
            }
        }
    }
}
