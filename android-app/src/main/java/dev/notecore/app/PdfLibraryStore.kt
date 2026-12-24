package dev.notecore.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.graphics.pdf.PdfRenderer
import dev.notecore.app.storage.AndroidUnifiedSqlDatabase
import dev.notecore.app.storage.AndroidUnifiedStoreFactory
import dev.notecore.storage.*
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

/** Private PDF files are immutable. Only the SQLite head publishes an import or an edit. */
internal class PdfLibraryStore(
    context: Context,
    private val directory: File = File(context.filesDir, "pdf-library"),
    private val notes: File = File(context.filesDir, "preview-notes"),
) {
    private val resolver: ContentResolver = context.contentResolver
    val codec = PdfAnnotationStore(directory)
    private val validator = PdfAnnotationValidator { meta, text ->
        codec.decode(meta.id, meta.sha256, meta.pages, text)
    }

    private fun <T> database(block: (UnifiedStoreCoordinator) -> T): T {
        val conn = AndroidUnifiedSqlDatabase(File(notes, UnifiedStorageSchema.DATABASE_FILE_NAME))
        try {
            val db = UnifiedStoreCoordinator(conn, AndroidUnifiedStoreFactory.sha256, StorageClock(System::currentTimeMillis))
            db.openAndInitialize()
            db.ensureWorkspace("local")
            return block(db)
        } finally {
            conn.close()
        }
    }

    private fun PdfDocumentRecord.metadata() = PdfMetadata(id, title, sha256, byteCount, pageCount, importedAt)

    fun list(): List<PdfDocumentRecord> = database { db ->
        ensureDirectory()
        val records = db.listDocuments("local", limit = Int.MAX_VALUE, kind = DocumentKind.PDF).associate { row ->
            val m = db.pdfMetadata("local", row.id)
            require(isLocalId(m.id) && pdfFile(m.id).isFile)
            m.id to PdfDocumentRecord(m.id, m.title, m.sha256, m.pages, m.bytes, m.importedAt)
        }
        val files = directory.listFiles() ?: throw IOException("Cannot enumerate PDF library")
        val legacy = files.filter { file ->
            val id = file.name.removeSuffix(".json")
            file.isFile && file.name.endsWith(".json") && isLocalId(id) && id !in records
        }.map { readMetadata(it.readBytes(), it) }
        (records.values + legacy).sortedByDescending { it.importedAt }
    }

    fun file(id: String): File {
        require(isLocalId(id))
        return pdfFile(id).also { require(it.isFile) }
    }

    private fun inspect(id: String, expected: String): PdfInspection {
        val source = file(id)
        require(source.length() in 1..MAX_IMPORT_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        val count = source.inputStream().use { input ->
            java.security.DigestInputStream(input, digest).use { stream ->
                val buffer = ByteArray(65536)
                var size = 0L
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    size += n
                    require(size <= MAX_IMPORT_BYTES)
                }
                size
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        require(hash == expected)
        return PdfInspection(hash, count, inspectFirstPage(source))
    }

    fun open(id: String, sha256: String, pages: Int): StoredPdf {
        val source = inspect(id, sha256)
        require(source.sha256 == sha256 && source.pages == pages)
        return database { db ->
            db.loadPdf("local", id, source, validator) ?: run {
                val file = metadataFile(id)
                val raw = file.readBytes()
                val meta = readMetadata(raw, file).metadata()
                meta.verify(source)
                val legacy = codec.file(id)
                val json = if (legacy.exists()) legacy.readBytes().decodeToString(throwOnInvalidSequence = true)
                    else codec.encode(id, sha256, pages, List(pages) { emptyList() })
                db.savePdf("local", -1, PdfCheckpoint(meta, json), source, validator, raw)
                requireNotNull(db.loadPdf("local", id, source, validator))
            }
        }
    }

    fun save(base: StoredPdf, pages: List<List<PdfInkStroke>>): StoredPdf {
        val m = base.checkpoint.metadata
        val next = PdfCheckpoint(m, codec.encode(m.id, m.sha256, m.pages, pages))
        val source = inspect(m.id, m.sha256)
        return database { db ->
            val receipt = db.savePdf("local", base.revision, next, source, validator)
            StoredPdf(next, receipt.revision)
        }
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
            // On Oreo a failed native renderer construction can also break subsequent opens
            // in this process. Reject missing EOF and classic encrypted trailers before it.
            if (android.os.Build.VERSION.SDK_INT <= 27) {
                java.io.RandomAccessFile(staging, "r").use { input ->
                    val tail = ByteArray(minOf(65536L, size).toInt())
                    input.seek(size - tail.size)
                    input.readFully(tail)
                    val text = tail.toString(Charsets.ISO_8859_1)
                    if ("%%EOF" !in text) throw PdfImportException(PdfImportFailure.INVALID)
                    val trailer = text.substringAfterLast("trailer", "").substringBefore("startxref")
                    if (Regex("""/Encrypt\s+[0-9]+\s+[0-9]+\s+R\b""").containsMatchIn(trailer)) {
                        throw PdfImportException(PdfImportFailure.ENCRYPTED)
                    }
                }
            }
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
            val json = codec.encode(id, hash, pageCount, List(pageCount) { emptyList() })
            val actual = inspect(id, hash)
            // Keep the published file even on ambiguous COMMIT failure.
            database { it.savePdf("local", -1, PdfCheckpoint(record.metadata(), json), actual, validator) }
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
        } catch (failure: Exception) {
            throw PdfImportException(PdfImportFailure.INVALID).also { it.initCause(failure) }
        }
    }

    private fun readMetadata(raw: ByteArray, file: File): PdfDocumentRecord {
        val json = codec.parseObject(raw.decodeToString(throwOnInvalidSequence = true))
        for (key in listOf("schema", "pageCount", "byteCount", "importedAt")) {
            require(json.get(key) is Int || json.get(key) is Long)
        }
        require(json.getLong("schema") == 1L && json.getLong("pageCount") in 1..Int.MAX_VALUE.toLong())
        require(json.get("id") is String && json.get("title") is String && json.get("sha256") is String)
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
