package app.yosei.pad.protocol

import app.yosei.pad.media.VideoStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/** Exercise USB staging through authenticated desktop announcements and the private cache. */
class WallpaperImportTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val lock = Any()
    private val probes = LinkedBlockingQueue<Pair<Long, String>>()
    private lateinit var privateRoot: File
    private lateinit var staging: File
    private lateinit var wallpaper: SessionWallpaper<BufferedImage>

    @Before fun setup() {
        privateRoot = temp.newFolder("private")
        val externalRoot = temp.newFolder("external")
        staging = File(externalRoot, "yosei-wallpaper-import-v1")
        wallpaper = SessionWallpaper(
            lock, scope, { privateRoot }, true, {},
            { gen, message ->
                check(message.getString("t") == "wantWallpaper")
                probes.offer(gen to message.getString("msg"))
            },
            { bytes -> ImageIO.read(MemoryCacheImageInputStream(bytes.inputStream())) },
            retryMs = 40, revisitMs = 150, importRoot = { externalRoot }
        )
        connect(1, "first")
        await { staging.isDirectory }
    }

    @After fun tearDown() {
        if (::wallpaper.isInitialized) synchronized(lock) { wallpaper.reset() }
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
    }

    private fun connect(gen: Long, host: String) = synchronized(lock) {
        wallpaper.reset()
        wallpaper.start(gen, host)
        wallpaper.configureHello(DisplayConfig(1706, 1066, 2.0, 120).hello("Tablet", "Xiaomi"), true)
        wallpaper.hostInfo(gen, "0.9.35", "3497")
    }

    private fun announce(hash: String) = synchronized(lock) {
        val meta = JSONObject().put("hash", hash).put("space", "A").put("w", 1706).put("h", 1066)
        wallpaper.control(JSONObject().put("t", "wallpaperMeta").put("msg", meta.toString()))
    }

    private fun await(predicate: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!predicate()) delay(10) }
    }

    private fun visible(hash: String) = runBlocking {
        withTimeout(5_000) {
            requireNotNull(wallpaper.view.first { it.meta?.hash == hash && it.bitmap != null }.bitmap)
        }
    }

    private fun jpeg(width: Int = 96): ByteArray = ByteArrayOutputStream().use { bytes ->
        check(ImageIO.write(BufferedImage(width, 60, BufferedImage.TYPE_INT_RGB), "jpeg", bytes))
        bytes.toByteArray()
    }

    private fun id(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .take(8).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun stage(bytes: ByteArray, hash: String = id(bytes)) =
        File(staging, "$hash.jpg").apply { writeBytes(bytes) }

    private fun expectProbe(gen: Long, hash: String) {
        assertTrue(probes.poll(5, TimeUnit.SECONDS) == (gen to hash))
    }

    @Test fun matchingJpegBecomesPrivateAndSurvivesReconnectOnlyOnTheSameMac() {
        // For an optional local replay, use just the bytes and derive the ID independently.
        val bytes = System.getenv("YOSEI_TEST_WALLPAPER")?.takeIf { it.isNotBlank() }?.let {
            val file = File(it)
            require(file.length() in 1L..2_097_152L)
            file.readBytes()
        } ?: jpeg()
        val hash = id(bytes)
        val source = stage(bytes)
        assertNull(wallpaper.view.value.bitmap)
        announce(hash)
        val first = visible(hash)
        await { !source.exists() && privateRoot.walk().any { it.extension == "jpg" } }
        assertTrue(bytes.contentEquals(WallpaperStore { privateRoot }.read("first", hash)))
        connect(2, "first")
        announce(hash)
        val reloaded = visible(hash)
        assertNotSame(first, reloaded)
        assertEquals(first.width, reloaded.width)
        assertEquals(first.height, reloaded.height)
        assertTrue(probes.isEmpty())
        connect(3, "second")
        announce(hash)
        expectProbe(3, hash)
        assertNull(wallpaper.view.value.bitmap)
    }

    @Test fun silentHostGetsOneProbeAndAReannouncementFindsALaterTransfer() {
        val bytes = jpeg()
        val hash = id(bytes)
        announce(hash)
        expectProbe(1, hash)
        assertNull(probes.poll(260, TimeUnit.MILLISECONDS))
        stage(bytes)
        repeat(3) { announce(hash) }
        assertEquals(96, visible(hash).width)
        assertTrue(probes.isEmpty())
    }

    @Test fun aRealResizeAlsoFindsAnUploadWithoutAnotherAnnouncement() {
        val bytes = jpeg()
        val hash = id(bytes)
        announce(hash)
        expectProbe(1, hash)
        stage(bytes)
        synchronized(lock) { wallpaper.canvas(1280, 800, VideoStats(width = 3412, height = 2132)) }
        assertEquals(96, visible(hash).width)
        assertTrue(probes.isEmpty())
    }

    @Test fun uploadDuringConnectionCanPopulateTheNextTransitionWithoutReconnecting() {
        val bytes = jpeg()
        val hash = id(bytes)
        announce(hash)
        expectProbe(1, hash)
        val source = stage(bytes)
        wallpaper.importArrived("not-the-announced-image")
        assertTrue(source.isFile)
        wallpaper.importArrived(hash)
        val loaded = visible(hash)
        await { !source.exists() }
        synchronized(lock) { wallpaper.canvas(1280, 800, VideoStats(width = 3412, height = 2132)) }
        assertSame(loaded, wallpaper.view.value.poster)
        assertEquals(ResizeBackdrop.IMAGE, wallpaper.view.value.backdrop)
        assertTrue(probes.isEmpty())
    }

    @Test fun wrongDigestBrokenImageAndOversizedFileCannotPopulateTheCache() {
        val original = jpeg()
        val broken = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        val oversized = original.copyOf(2 * 1024 * 1024 + 1)
        for ((bytes, hash) in listOf(jpeg(104) to id(original), broken to id(broken), oversized to id(oversized))) {
            stage(bytes, hash)
            announce(hash)
            expectProbe(1, hash)
            assertNull(wallpaper.view.value.bitmap)
        }
        assertFalse(privateRoot.walk().any { it.extension == "jpg" })
    }

    @Test fun pathLikeHashCannotReadOrDeleteAnImageOutsideStaging() {
        val bytes = jpeg()
        val outside = File(staging.parentFile, "${id(bytes)}.jpg").apply { writeBytes(bytes) }
        announce("../${id(bytes)}")
        expectProbe(1, "../${id(bytes)}")
        assertNull(wallpaper.view.value.bitmap)
        assertTrue(bytes.contentEquals(outside.readBytes()))
    }

    @Test fun lockedSessionIgnoresImportsAndDisablingPreviewsCleansUnclaimedFiles() {
        val bytes = jpeg()
        val source = stage(bytes)
        wallpaper.setLocked(1, true)
        announce(id(bytes))
        assertNull(wallpaper.view.value.meta)
        assertTrue(source.exists())
        wallpaper.setEnabled(false)
        await { !source.exists() }
        wallpaper.setLocked(1, false)
        announce(id(bytes))
        assertTrue(probes.isEmpty())
        assertNull(wallpaper.view.value.bitmap)
        assertFalse(privateRoot.walk().any { it.extension == "jpg" })
    }
}
