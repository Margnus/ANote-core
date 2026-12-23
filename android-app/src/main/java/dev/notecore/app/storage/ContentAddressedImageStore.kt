package dev.notecore.app.storage

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import dev.notecore.document.ImageFormatKind
import dev.notecore.document.ImageOrderSessionFacade
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

internal data class StoredImageMeta(
    val sha256: String,
    val byteCount: Long,
    val format: ImageFormatKind,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val exifOrientation: Int,
)

/**
 * Immutable content-addressed PNG/JPEG store under `<directory>/resources/<sha256>.bin`.
 *
 * Validates magic bytes, computes SHA-256, syncs staging before atomic rename, extracts JPEG
 * EXIF orientation (tag 0x0112) without extra dependencies, and decodes subsampled bitmaps
 * strictly in raw source orientation (so `ImageSceneObject.transform` applies EXIF once).
 */
internal class ContentAddressedImageStore(
    baseDirectory: File,
    private val maxEncodedBytes: Long = 20L * 1024L * 1024L,
) {
    private val resourcesDir = File(baseDirectory, "resources")
    private val hex = "0123456789abcdef".toCharArray()
    private val bitmapCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun resourceFile(sha256: String): File {
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid sha256" }
        return File(resourcesDir, "$sha256.bin")
    }

    fun importFromUri(resolver: ContentResolver, uri: Uri): StoredImageMeta {
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxEncodedBytes) throw IOException("图片超过 20 MB 上限，未导入")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IOException("无法读取图片文件")
        return importBytes(bytes)
    }

    fun importBytes(bytes: ByteArray): StoredImageMeta {
        require(bytes.isNotEmpty() && bytes.size.toLong() <= maxEncodedBytes) { "图片大小无效或超限" }
        val format = detectFormat(bytes) ?: throw IllegalArgumentException("仅支持 PNG 或 JPEG 图片")
        val sha256 = sha256Hex(bytes)
        val exif = if (format == ImageFormatKind.JPEG) parseJpegExifOrientation(bytes) else 1
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) throw IllegalArgumentException("无法解析图片尺寸")

        if (!resourcesDir.isDirectory && !resourcesDir.mkdirs()) {
            throw IOException("资源目录不可用")
        }
        val target = resourceFile(sha256)
        if (target.isFile) {
            val existingSha = sha256Hex(target.readBytes())
            if (existingSha != sha256) throw IOException("已存在同名但摘要不匹配的资源文件")
        } else {
            val staging = File(resourcesDir, "$sha256.tmp")
            try {
                FileOutputStream(staging).use { stream ->
                    stream.write(bytes)
                    stream.flush()
                    stream.fd.sync()
                }
                Files.move(staging.toPath(), target.toPath(), ATOMIC_MOVE)
            } catch (error: Throwable) {
                try { Files.deleteIfExists(staging.toPath()) } catch (_: IOException) {}
                throw error
            }
        }
        return StoredImageMeta(sha256, bytes.size.toLong(), format, width, height, exif)
    }

    fun decodeSubsampled(
        sha256: String,
        pixelWidth: Int,
        pixelHeight: Int,
        exifOrientation: Int,
        requiredWidth: Int,
        requiredHeight: Int,
    ): Bitmap? {
        val sizing = ImageOrderSessionFacade.planDecodeSampleSize(
            pixelWidth = pixelWidth,
            pixelHeight = pixelHeight,
            exifOrientation = exifOrientation,
            requiredWidth = requiredWidth.coerceAtLeast(1),
            requiredHeight = requiredHeight.coerceAtLeast(1),
        ) ?: return null
        val cacheKey = "$sha256:${sizing.sampleSize}"
        bitmapCache.get(cacheKey)?.let { if (!it.isRecycled) return it }
        val file = resourceFile(sha256)
        if (!file.isFile) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sizing.sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return null
        bitmapCache.put(cacheKey, bitmap)
        return bitmap
    }

    private fun detectFormat(bytes: ByteArray): ImageFormatKind? = when {
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() && bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte() -> ImageFormatKind.PNG
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> ImageFormatKind.JPEG
        else -> null
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    companion object {
        /**
         * Minimal dependency-free JPEG APP1 EXIF Orientation (tag 0x0112) parser.
         * Returns 1 if absent, malformed, or out of 1..8.
         */
        fun parseJpegExifOrientation(bytes: ByteArray): Int {
            if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return 1
            var offset = 2
            while (offset + 4 <= bytes.size) {
                if (bytes[offset] != 0xFF.toByte()) return 1
                val marker = bytes[offset + 1].toInt() and 0xFF
                offset += 2
                if (marker == 0xDA || marker == 0xD9) break // SOS / EOI
                if (marker == 0x01 || marker in 0xD0..0xD7) continue
                if (offset + 2 > bytes.size) return 1
                val segLen = u16be(bytes, offset)
                if (segLen < 2 || offset + segLen > bytes.size) return 1
                if (marker == 0xE1 && segLen >= 16 &&
                    bytes[offset + 2] == 'E'.code.toByte() &&
                    bytes[offset + 3] == 'x'.code.toByte() &&
                    bytes[offset + 4] == 'i'.code.toByte() &&
                    bytes[offset + 5] == 'f'.code.toByte() &&
                    bytes[offset + 6] == 0.toByte() &&
                    bytes[offset + 7] == 0.toByte()
                ) {
                    val tiff = offset + 8
                    val littleEndian = when {
                        bytes[tiff] == 'I'.code.toByte() && bytes[tiff + 1] == 'I'.code.toByte() -> true
                        bytes[tiff] == 'M'.code.toByte() && bytes[tiff + 1] == 'M'.code.toByte() -> false
                        else -> return 1
                    }
                    fun u16(pos: Int) = if (littleEndian) u16le(bytes, pos) else u16be(bytes, pos)
                    fun u32(pos: Int) = if (littleEndian) u32le(bytes, pos) else u32be(bytes, pos)
                    val end = offset + segLen
                    if (tiff + 8 > end || u16(tiff + 2) != 0x002A) return 1
                    val ifdOffset = u32(tiff + 4).toInt()
                    val ifd = tiff + ifdOffset
                    if (ifd < tiff || ifd + 2 > end) return 1
                    val count = u16(ifd)
                    for (i in 0 until count) {
                        val entry = ifd + 2 + i * 12
                        if (entry + 12 > end) return 1
                        if (u16(entry) == 0x0112) {
                            val value = u16(entry + 8)
                            return if (value in 1..8) value else 1
                        }
                    }
                    return 1
                }
                offset += segLen
            }
            return 1
        }

        private fun u16be(b: ByteArray, p: Int): Int =
            ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)

        private fun u16le(b: ByteArray, p: Int): Int =
            (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)

        private fun u32be(b: ByteArray, p: Int): Long =
            ((b[p].toLong() and 0xFF) shl 24) or ((b[p + 1].toLong() and 0xFF) shl 16) or
                ((b[p + 2].toLong() and 0xFF) shl 8) or (b[p + 3].toLong() and 0xFF)

        private fun u32le(b: ByteArray, p: Int): Long =
            (b[p].toLong() and 0xFF) or ((b[p + 1].toLong() and 0xFF) shl 8) or
                ((b[p + 2].toLong() and 0xFF) shl 16) or ((b[p + 3].toLong() and 0xFF) shl 24)
    }
}
