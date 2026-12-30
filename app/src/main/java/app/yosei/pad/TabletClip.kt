package app.yosei.pad

import android.content.ClipData
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import app.yosei.pad.protocol.YoseiWire
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** The current Mac integration supports actual text and decoded pictures. Do not coerce a file into a path. */
internal object TabletClip {
    enum class Kind { TEXT, IMAGE, LINK, UNSUPPORTED }
    const val MAX_SOURCE = 32 * 1024 * 1024

    fun classify(
        scheme: String?, mime: String?, imageHint: Boolean, hasText: Boolean, hasUri: Boolean
    ): Kind = when {
        !hasUri -> if (hasText) Kind.TEXT else Kind.UNSUPPORTED
        scheme == "http" || scheme == "https" -> Kind.LINK
        scheme != "content" -> Kind.UNSUPPORTED
        mime?.startsWith("image/", true) == true -> Kind.IMAGE
        (mime.isNullOrBlank() || mime == "application/octet-stream") && imageHint -> Kind.IMAGE
        else -> Kind.UNSUPPORTED
    }

    data class Payload(val frame: ByteArray, val text: String? = null, val image: ByteArray? = null)

    /** Call only on IO, and after obtaining the drop grant for cross-app content. */
    fun prepare(resolver: ContentResolver, clip: ClipData): Payload? {
        if (clip.itemCount != 1) return null
        val item = clip.getItemAt(0)
        val uri = item.uri
        val mime = uri?.let { runCatching { resolver.getType(it) }.getOrNull() }
        val extension = uri?.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
        val hint = clip.description.hasMimeType("image/*") ||
            extension in setOf("png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "bmp")
        return when (classify(uri?.scheme, mime, hint, !item.text.isNullOrEmpty(), uri != null)) {
            Kind.TEXT, Kind.LINK -> {
                val text = if (uri == null) item.text.toString() else uri.toString()
                if (text.length > MAX_SOURCE || text.toByteArray(Charsets.UTF_8).size > MAX_SOURCE) return null
                Payload(YoseiWire.encodeClipboardText(text), text = text)
            }
            Kind.IMAGE -> {
                val png = readImage(resolver, uri ?: return null) ?: return null
                Payload(YoseiWire.encodeClipboardImage(png, "image.png"), image = png)
            }
            Kind.UNSUPPORTED -> null
        }
    }

    fun readBounded(input: InputStream, max: Int = MAX_SOURCE): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0 || count > max - out.size()) return null
            out.write(buffer, 0, count)
        }
        return if (out.size() == 0) null else out.toByteArray()
    }

    private fun readImage(resolver: ContentResolver, uri: Uri): ByteArray? {
        val raw = runCatching { resolver.openInputStream(uri) }.getOrNull()?.use {
            readBounded(it) ?: return null
        } ?: resolver.openTypedAssetFileDescriptor(uri, "image/*", null)?.use { descriptor ->
            descriptor.createInputStream().use { readBounded(it) }
        } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide.toLong() > 4096L * sample) sample *= 2
        // Check that the provider really supplied a decodable image before any focus click.
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        }) ?: return null
        return try {
            if (sample == 1 && bounds.outMimeType == "image/png" && raw.size <= 16 * 1024 * 1024) raw
            else {
                val out = ByteArrayOutputStream()
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out) || out.size() !in 1..MAX_SOURCE) null
                else out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }
}
