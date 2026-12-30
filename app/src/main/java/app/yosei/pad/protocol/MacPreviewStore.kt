package app.yosei.pad.protocol

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import androidx.core.content.edit
import java.io.File
import java.io.FileOutputStream

data class MacPreviewSnapshot(
    val bitmap: Bitmap,
    val savedAtMs: Long,
    val pinned: Boolean = false
)

/**
 * Stores the last session frame per Mac on-device so the Home "电脑" card displays
 * the real last screen with relative timestamp ("刚刚" / "2 天前"), matching Yosei §2.2 & §8.5.
 */
class MacPreviewStore(context: Context) {
    private val dir = File(context.filesDir, "mac_previews").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("yosei_preview_meta", Context.MODE_PRIVATE)

    private fun safeKey(macId: String): String =
        macId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    private fun cover(macId: String): AtomicFile {
        val id = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(macId.toByteArray())
        return AtomicFile(File(dir, "cover-$id.jpg"))
    }

    /** Uses the existing app-private preview directory. All access is on the serial preview worker. */
    fun saveCover(macId: String, bitmap: Bitmap): Boolean {
        if (macId.isBlank() || macId.length > 100) return false
        val file = cover(macId)
        val stream = try { file.startWrite() } catch (_: Exception) { return false }
        return try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, stream))
            file.finishWrite(stream)
            file.baseFile.length() > 0L
        } catch (_: Exception) {
            file.failWrite(stream)
            false
        }
    }

    fun clearCover(macId: String) = cover(macId).delete()

    fun savePreview(macId: String, bitmap: Bitmap): Boolean {
        if (cover(macId).baseFile.exists()) return false
        val key = safeKey(macId)
        val file = File(dir, "$key.jpg")
        try {
            FileOutputStream(file).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) return false
            }
            prefs.edit().putLong("ts_$key", System.currentTimeMillis()).apply()
            return true
        } catch (_: Exception) {
            return false
        }
    }

    fun loadPreview(macId: String): MacPreviewSnapshot? {
        val custom = cover(macId)
        if (custom.baseFile.exists()) {
            val image = runCatching { custom.openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()
            if (image != null) return MacPreviewSnapshot(image, custom.baseFile.lastModified(), pinned = true)
            clearCover(macId)
        }
        val key = safeKey(macId)
        val file = File(dir, "$key.jpg")
        if (!file.exists()) return null
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        val ts = prefs.getLong("ts_$key", file.lastModified())
        return MacPreviewSnapshot(bmp, ts)
    }

    fun removePreview(macId: String) {
        clearCover(macId)
        val key = safeKey(macId)
        File(dir, "$key.jpg").delete()
        prefs.edit { remove("ts_$key") }
    }

    fun clearAll() {
        dir.listFiles()?.forEach { it.delete() }
        prefs.edit().clear().apply()
    }

    companion object {
        fun formatRelativeTime(savedAtMs: Long, isZh: Boolean): String {
            val diffSec = ((System.currentTimeMillis() - savedAtMs) / 1000L).coerceAtLeast(0L)
            return when {
                diffSec < 60 -> if (isZh) "刚刚" else "Just now"
                diffSec < 3600 -> if (isZh) "${diffSec / 60} 分钟前" else "${diffSec / 60} min ago"
                diffSec < 86400 -> if (isZh) "${diffSec / 3600} 小时前" else "${diffSec / 3600} hr ago"
                else -> if (isZh) "${diffSec / 86400} 天前" else "${diffSec / 86400} days ago"
            }
        }
    }
}
