package app.yosei.pad.protocol

import android.os.FileObserver
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** Optional USB inbox inside the app's external cache. Called only on the serial wallpaper IO lane. */
internal class WallpaperImports(
    private val root: () -> File?,
    private val onArrival: ((String) -> Unit)? = null
) {
    private val contentId = Regex("[0-9a-f]{16}")
    private val inbox get() = root()?.let { File(it, "yosei-wallpaper-import-v1") }
    private var watcher: FileObserver? = null

    fun stopWatching() {
        watcher?.stopWatching()
        watcher = null
    }

    private fun <T> access(block: (File) -> T?): T? = try {
        inbox?.let(block)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    // No Mac names, pairing material, thumbnails or screenshots are exchanged.
    // A temporary upload is invisible until the helper atomically renames it.
    fun prepare(enabled: Boolean) {
        if (!enabled) stopWatching()
        access { dir ->
            if (enabled) dir.mkdirs()
            val arrival = onArrival
            if (enabled && dir.isDirectory && watcher == null && arrival != null) {
                // The helper publishes with a single rename. The usual metadata
                // and resize paths also check disk if Android drops the event.
                watcher = object : FileObserver(dir, FileObserver.MOVED_TO) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == null || !path.endsWith(".jpg")) return
                        val hash = path.removeSuffix(".jpg")
                        if (contentId.matches(hash)) arrival(hash)
                    }
                }.also { it.startWatching() }
            }
            val now = System.currentTimeMillis()
            var total = 0L
            var count = 0
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { file ->
                if (!file.isFile) return@forEach
                val old = now - file.lastModified() !in 0..MAX_AGE_MS
                if (!enabled || old) {
                    file.delete()
                } else if (file.extension == "jpg") {
                    val bytes = file.length()
                    if (!contentId.matches(file.nameWithoutExtension) || bytes !in 4L..MAX_BYTES ||
                        count >= 24 || total + bytes > 24L * 1024 * 1024
                    ) file.delete() else {
                        total += bytes
                        count++
                    }
                }
            }
            if (!enabled) dir.delete()
        }
    }

    /** Only called with a live, authenticated announcement, never with a path supplied by the host. */
    fun matching(hash: String): ByteArray? {
        if (!contentId.matches(hash)) return null
        return access { dir ->
            val file = File(dir, "$hash.jpg")
            if (!file.isFile || file.canonicalFile.parentFile != dir.canonicalFile) return@access null
            val size = file.length()
            if (size !in 4L..MAX_BYTES || System.currentTimeMillis() - file.lastModified() !in 0..MAX_AGE_MS) {
                file.delete()
                return@access null
            }
            val bytes = ByteArray(size.toInt())
            DataInputStream(file.inputStream()).use { input ->
                input.readFully(bytes)
                if (input.read() != -1) return@access null
            }
            // The 0.9.35 shelf indexes JPEGs by the first eight bytes of their SHA-256.
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
                .take(8).joinToString("") { "%02x".format(Locale.ROOT, it) }
            if (hash != actual || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte() ||
                bytes[2] != 0xff.toByte()
            ) {
                file.delete()
                return@access null
            }
            bytes
        }
    }

    fun discard(hash: String) {
        if (contentId.matches(hash)) access { File(it, "$hash.jpg").delete() }
    }

    private companion object {
        const val MAX_AGE_MS = 24L * 60 * 60 * 1000
        const val MAX_BYTES = 2L * 1024 * 1024
    }
}
