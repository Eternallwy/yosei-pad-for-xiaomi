package app.yosei.pad.protocol

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Private, evictable JPEGs only. No host names, keys or remote paths on disk. */
internal class WallpaperStore(private val root: () -> File) {
    private fun directory() = File(root(), "space-wallpapers-v1")
    private fun id(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }

    private fun file(mac: String, hash: String) = File(directory(), "${id(mac)}-${id(hash)}.jpg")

    fun read(mac: String, hash: String): ByteArray? = try {
        val target = file(mac, hash)
        if (target.length() !in 1L..MAX_BYTES ||
            System.currentTimeMillis() - target.lastModified() > MAX_AGE_MS
        ) {
            target.delete()
            null
        } else {
            target.readBytes().also { target.setLastModified(System.currentTimeMillis()) }
        }
    } catch (_: IOException) {
        null
    }

    fun save(mac: String, hash: String, jpeg: ByteArray): Boolean {
        if (jpeg.size.toLong() !in 1L..MAX_BYTES) return false
        val dir = directory()
        val tmp = File(dir, "new.tmp")
        try {
            dir.mkdirs()
            tmp.writeBytes(jpeg)
            if (!tmp.renameTo(file(mac, hash))) return false
            val now = System.currentTimeMillis()
            var total = 0L
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEachIndexed { i, f ->
                total += f.length()
                if (i >= 24 || total > 24L * 1024 * 1024 || now - f.lastModified() > MAX_AGE_MS) f.delete()
            }
            return true
        } catch (_: IOException) {
            // The live session and the memory cache do not depend on free disk space.
            return false
        } finally {
            tmp.delete()
        }
    }

    fun clear(mac: String? = null) {
        val prefix = mac?.let { id(it) + "-" }.orEmpty()
        directory().listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    private companion object {
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        const val MAX_BYTES = 2L * 1024 * 1024
    }
}
