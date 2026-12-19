package dev.notecore.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.graphics.pdf.PdfRenderer
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal data class PdfDocumentRecord(
    val id: String,
    val title: String,
    val sha256: String,
    val pageCount: Int,
    val byteCount: Long,
    val importedAt: Long,
)

internal enum class PdfImportFailure { SOURCE_UNAVAILABLE, IO, TOO_LARGE, ENCRYPTED, INVALID }

internal class PdfImportException(val failure: PdfImportFailure) : IOException(failure.name)

/** Internal preview-only PDF copy store. This is not the production resource transaction. */
internal class PdfLibraryStore(
    context: Context,
    private val directory: File = File(context.filesDir, "pdf-library"),
) {
    private val resolver: ContentResolver = context.contentResolver

    fun list(): List<PdfDocumentRecord> {
        ensureDirectory()
        return directory.listFiles { file ->
            file.isFile && file.name.endsWith(".json") &&
                isLocalId(file.name.removeSuffix(".json"))
        }
            ?.map { readMetadata(it) }
            ?.sortedByDescending { it.importedAt }
            ?: emptyList()
    }

    fun get(id: String): PdfDocumentRecord {
        require(isLocalId(id)) { "Invalid PDF identity" }
        val record = readMetadata(metadataFile(id))
        require(pdfFile(id).isFile) { "PDF copy is missing" }
        return record
    }

    fun file(id: String): File {
        val record = get(id)
        return pdfFile(record.id)
    }

    fun import(uri: Uri, displayName: String?): PdfDocumentRecord {
        ensureDirectory()
        val id = UUID.randomUUID().toString()
        val staging = File(directory, "$id.import")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            val input = try {
                resolver.openInputStream(uri)
            } catch (_: SecurityException) {
                throw PdfImportException(PdfImportFailure.SOURCE_UNAVAILABLE)
            } catch (_: IOException) {
                throw PdfImportException(PdfImportFailure.SOURCE_UNAVAILABLE)
            } ?: throw PdfImportException(PdfImportFailure.SOURCE_UNAVAILABLE)
            input.use { source ->
                FileOutputStream(staging).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        size += count.toLong()
                        if (size > MAX_IMPORT_BYTES) throw PdfImportException(PdfImportFailure.TOO_LARGE)
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (size == 0L) throw PdfImportException(PdfImportFailure.INVALID)
            val pageCount = inspectFirstPage(staging)
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val target = pdfFile(id)
            java.nio.file.Files.move(staging.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            val record = PdfDocumentRecord(
                id = id,
                title = cleanTitle(displayName),
                sha256 = hash,
                pageCount = pageCount,
                byteCount = size,
                importedAt = System.currentTimeMillis(),
            )
            try {
                writeMetadata(record)
            } catch (failure: Throwable) {
                // No index row is visible for an unpublished import. Best-effort compensation;
                // this preview store does not provide crash-safe resource GC.
                target.delete()
                throw failure
            }
            return record
        } catch (failure: PdfImportException) {
            throw failure
        } catch (_: SecurityException) {
            throw PdfImportException(PdfImportFailure.IO)
        } catch (_: IOException) {
            throw PdfImportException(PdfImportFailure.IO)
        } finally {
            staging.delete()
        }
    }

    private fun inspectFirstPage(file: File): Int {
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    if (renderer.pageCount <= 0) throw PdfImportException(PdfImportFailure.INVALID)
                    renderer.openPage(0).use { page ->
                        require(page.width > 0 && page.height > 0)
                    }
                    return renderer.pageCount
                }
            }
        } catch (failure: PdfImportException) {
            throw failure
        } catch (_: SecurityException) {
            throw PdfImportException(PdfImportFailure.ENCRYPTED)
        } catch (_: Exception) {
            throw PdfImportException(PdfImportFailure.INVALID)
        }
    }

    private fun writeMetadata(record: PdfDocumentRecord) {
        val json = JSONObject().apply {
            put("schema", 1)
            put("id", record.id)
            put("title", record.title)
            put("sha256", record.sha256)
            put("pageCount", record.pageCount)
            put("byteCount", record.byteCount)
            put("importedAt", record.importedAt)
        }
        val staging = File(directory, "${record.id}.json.tmp")
        try {
            FileOutputStream(staging).use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
            java.nio.file.Files.move(staging.toPath(), metadataFile(record.id).toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            staging.delete()
        }
    }

    private fun readMetadata(file: File): PdfDocumentRecord {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        if (json.optInt("schema") != 1) throw IOException("Unsupported PDF metadata")
        val id = json.getString("id")
        if (!isLocalId(id) || file != metadataFile(id)) throw IOException("Invalid PDF identity")
        val title = json.getString("title")
        val hash = json.getString("sha256")
        val pageCount = json.getInt("pageCount")
        val byteCount = json.getLong("byteCount")
        val importedAt = json.getLong("importedAt")
        if (title.isBlank() || title.length > 120 || !hash.matches(Regex("[0-9a-f]{64}")) ||
            pageCount <= 0 || byteCount <= 0 || importedAt < 0 || !pdfFile(id).isFile) {
            throw IOException("Invalid PDF metadata")
        }
        return PdfDocumentRecord(id, title, hash, pageCount, byteCount, importedAt)
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Cannot create PDF library")
        }
    }

    private fun pdfFile(id: String) = File(directory, "$id.pdf")
    private fun metadataFile(id: String) = File(directory, "$id.json")

    private fun cleanTitle(value: String?): String {
        val name = value?.substringAfterLast('/').orEmpty()
        val base = name.substringBeforeLast('.', missingDelimiterValue = name)
            .replace(Regex("[\\p{Cntrl}]"), " ").trim()
        return (if (base.isBlank()) "PDF 笔记" else base).take(120)
    }

    companion object {
        internal const val MAX_IMPORT_BYTES = 256L * 1024L * 1024L
        internal fun isLocalId(id: String): Boolean =
            id.length == 36 && id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))

        internal fun message(failure: PdfImportFailure): String = when (failure) {
            PdfImportFailure.SOURCE_UNAVAILABLE -> "无法读取所选 PDF，原文件未修改"
            PdfImportFailure.TOO_LARGE -> "PDF 超过 internal 预览的 256 MiB 导入上限，原文件未修改"
            PdfImportFailure.ENCRYPTED -> "PDF 已加密或需要密码，当前预览不支持解锁；原文件未修改"
            PdfImportFailure.INVALID -> "PDF 已损坏、页数无效或不受支持，原文件未修改"
            PdfImportFailure.IO -> "PDF 复制或校验失败，原文件未修改，请重试"
        }
    }
}
