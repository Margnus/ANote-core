package dev.notecore.app

import android.content.ContentResolver
import android.database.sqlite.SQLiteException
import android.net.Uri
import dev.notecore.app.storage.UnifiedPreviewDatabase
import dev.notecore.canvas.prototype.*
import dev.notecore.document.*
import dev.notecore.storage.DocumentMetadataMutationResult
import dev.notecore.storage.FolderFilter
import dev.notecore.storage.FolderMutationResult
import dev.notecore.storage.FolderRowSummary
import dev.notecore.storage.FolderTreeTrashResult
import dev.notecore.storage.LibraryDocumentSort
import dev.notecore.storage.LibraryOrgFailure
import dev.notecore.storage.ReadingPositionReadResult
import dev.notecore.storage.ReadingPositionWriteResult
import dev.notecore.storage.StorageFailure
import dev.notecore.storage.TrashPurgeResult
import dev.notecore.storage.TrashPurgeSnapshot
import dev.notecore.storage.TrashedFolderGroupSummary
import dev.notecore.storage.UnifiedStorageException
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.CharacterCodingException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

/** Platform filename policy only; canonical document IDs retain their broader Unicode contract. */
internal fun isLocalPreviewDocumentId(id: String): Boolean = id.length in 1..128 &&
    id.all { it == '-' || it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' }

internal class CatalogCapacityRefusal : RuntimeException()

// The directory also holds SQLite and its sidecars. This bounds enumeration of unrelated entries;
// the separately enforced total visible-note limit remains PreviewCatalogBudget.maxDiskRows.
internal val maxPreviewDirectoryEntries = PreviewCatalogBudget.maxDiskRows + 16
internal enum class PreviewWriteBoundary {
    PREFIX_WRITTEN_BEFORE_SYNC, SYNCED_BEFORE_REPLACE, LEGACY_BACKUP_BEFORE_REMOVAL, VERIFIED_BEFORE_RETURN
}
internal enum class ReadingPositionWriteBoundary {
    BEFORE_SAVE, AFTER_SAVE
}
internal sealed interface ReadingPositionIoRead {
    data class Result(val value: ReadingPositionReadResult) : ReadingPositionIoRead
    data object Failed : ReadingPositionIoRead
}

/** Platform-local read result; no mutable document or secondary storage ownership. */
internal enum class LocalReadFailure(val message: String) {
    INVALID_FORMAT("笔记格式无效或版本不支持，原文件已保留"),
    UNSUPPORTED_CONTENT("当前预览不支持此笔记内容，原文件已保留"),
    CHARACTER_CAPACITY("笔记内容超过预览容量，原文件已保留"),
    BYTE_CAPACITY("笔记文件超过预览读取容量，原文件已保留"),
    INVALID_UTF8("笔记文本编码无效，原文件已保留"),
    WRONG_DOCUMENT("笔记身份与文件不一致，原文件已保留"),
    INVALID_LOCAL_IDENTITY("笔记身份不适用于本机文件，原文件已保留"),
    IO_FAILURE("笔记文件读取失败，请检查文件后重试"),
    DATABASE_FAILURE("本地资料库读写失败，原笔记仍保留；请重试或导出备份"),
    TRASHED("笔记在回收站中，请先恢复到笔记列表")
}
internal sealed interface LocalRecoveryRead {
    data class Opened(val snapshot: PagedPreviewSnapshot) : LocalRecoveryRead
    data class Refused(val reason: LocalReadFailure) : LocalRecoveryRead
}
internal sealed interface LocalImportResult {
    data class Imported(val root: DocumentRoot) : LocalImportResult
    data class Refused(val reason: LocalReadFailure) : LocalImportResult
}
internal class ReadRefused(val reason: LocalReadFailure) : IOException(reason.name)
private fun PreviewReadFailure.localReason(): LocalReadFailure = when (this) {
    PreviewReadFailure.CHARACTER_CAPACITY -> LocalReadFailure.CHARACTER_CAPACITY
    PreviewReadFailure.INVALID_OR_UNSUPPORTED_FORMAT -> LocalReadFailure.INVALID_FORMAT
    PreviewReadFailure.UNSUPPORTED_PREVIEW_CONTENT -> LocalReadFailure.UNSUPPORTED_CONTENT
}

/** Serial worker capability. Contains immutable filesystem/resolver handles, no UI or owner ledger. */
internal class PreviewFileIO(private val directory: File, private val resolver: ContentResolver, private val beforeRead: () -> Unit = {},
    private val observeWriteBoundary: ((PreviewWriteBoundary) -> Unit)? = null,
    private val sqlite: AlphaNoteDatabase? = null,
    private val unifiedSqlite: UnifiedPreviewDatabase? = null,
    private val observeReadingPositionWrite: ((ReadingPositionWriteBoundary) -> Unit)? = null) {
    private val hasSqlite: Boolean get() = sqlite != null || unifiedSqlite != null
    private fun sqliteContains(id: String): Boolean = unifiedSqlite?.contains(id) ?: checkNotNull(sqlite).contains(id)
    private fun sqliteLoad(id: String): AlphaStoredNote? = unifiedSqlite?.load(id) ?: sqlite?.load(id)
    private fun sqliteLoadPrevious(id: String): AlphaBackupNote? = unifiedSqlite?.loadPrevious(id) ?: sqlite?.loadPrevious(id)
    private fun sqliteRows(scope: NoteListScope, limit: Int): List<AlphaStoredRow> = unifiedSqlite?.rows(scope, limit) ?: checkNotNull(sqlite).rows(scope, limit)
    private fun sqliteSave(id: String, title: String, revision: Long, checkpoint: ByteArray): Boolean =
        unifiedSqlite?.save(id, title, revision, checkpoint) ?: checkNotNull(sqlite).save(id, title, revision, checkpoint)
    private fun sqliteInsertLegacyIfAbsent(id: String, title: String, revision: Long, modifiedAt: Long, checkpoint: ByteArray): Boolean =
        unifiedSqlite?.insertLegacyIfAbsent(id, title, revision, modifiedAt, checkpoint) ?: checkNotNull(sqlite).insertLegacyIfAbsent(id, title, revision, modifiedAt, checkpoint)
    private fun sqliteSetDeleted(id: String, deleted: Boolean) {
        if (unifiedSqlite != null) unifiedSqlite.setDeleted(id, deleted) else checkNotNull(sqlite).setDeleted(id, deleted)
    }
    private fun sqliteRestorePrevious(id: String, expected: RestoreVersion?): Boolean =
        unifiedSqlite?.restorePrevious(id, expected) ?: checkNotNull(sqlite).restorePrevious(id, expected)
    fun loadReadingPositionSafely(id: String): ReadingPositionIoRead {
        val db = unifiedSqlite ?: return ReadingPositionIoRead.Result(ReadingPositionReadResult.Missing)
        return try {
            ReadingPositionIoRead.Result(db.loadReadingPosition(id))
        } catch (_: UnifiedStorageException) {
            ReadingPositionIoRead.Failed
        } catch (_: SQLiteException) {
            ReadingPositionIoRead.Failed
        } catch (_: IOException) {
            ReadingPositionIoRead.Failed
        } catch (_: RuntimeException) {
            ReadingPositionIoRead.Failed
        }
    }
    fun saveReadingPosition(id: String, recordText: String): ReadingPositionWriteResult {
        val db = checkNotNull(unifiedSqlite) { "Reading position requires unified SQLite" }
        observeReadingPositionWrite?.invoke(ReadingPositionWriteBoundary.BEFORE_SAVE)
        val result = db.saveReadingPosition(id, recordText)
        observeReadingPositionWrite?.invoke(ReadingPositionWriteBoundary.AFTER_SAVE)
        return result
    }
    private fun ensureDirectory() { check(directory.isDirectory || directory.mkdirs()) { "Storage directory unavailable" } }
    private fun file(id: String): File {
        require(isLocalPreviewDocumentId(id))
        return File(directory, "$id.ncp")
    }
    private fun checkStorageEntries(base: File) {
        for (suffix in listOf("", ".bak", ".new")) {
            val path = File(directory, base.name + suffix).toPath()
            val attributes = entryAttributes(path) ?: continue
            if (!attributes.isRegularFile) throw IOException("Unexpected preview storage entry")
        }
    }
    private fun backupFile(base: File): File = File(directory, base.name + ".bak")
    private fun stagingFile(base: File): File = File(directory, base.name + ".new")
    private fun entryAttributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null // An entry may disappear between enumeration and inspection.
    }
    fun write(snapshot: PreviewSaveSnapshot) {
        if (hasSqlite) {
            observeWriteBoundary?.invoke(PreviewWriteBoundary.PREFIX_WRITTEN_BEFORE_SYNC)
            val encoded = snapshot.encode().toByteArray(Charsets.UTF_8)
            require(encoded.size <= PagedPreviewCodec.MAX_UTF8_BYTES) { "Checkpoint exceeds the preview byte capacity" }
            sqliteSave(snapshot.documentId, snapshot.title, snapshot.version, encoded)
            observeWriteBoundary?.invoke(PreviewWriteBoundary.VERIFIED_BEFORE_RETURN)
            return
        }
        writeToFile(snapshot)
    }

    private fun writeToFile(snapshot: PreviewSaveSnapshot) {
        ensureDirectory()
        val base = file(snapshot.documentId)
        checkStorageEntries(base)
        val staging = stagingFile(base)
        Files.deleteIfExists(staging.toPath())
        val digest = MessageDigest.getInstance("SHA-256")
        var size: Int
        try {
            FileOutputStream(staging).use { stream ->
                val buffered = BufferedOutputStream(DigestOutputStream(stream, digest))
                size = writeSnapshot(buffered, snapshot as PagedPreviewSnapshot, observeWriteBoundary)
                buffered.flush()
                stream.fd.sync()
            }
            observeWriteBoundary?.invoke(PreviewWriteBoundary.SYNCED_BEFORE_REPLACE)
            Files.move(staging.toPath(), base.toPath(), ATOMIC_MOVE)
        } catch (error: Throwable) {
            try { Files.deleteIfExists(staging.toPath()) }
            catch (cleanup: IOException) { error.addSuppressed(cleanup) }
            throw error
        }
        val expected = digest.digest()
        FileInputStream(base).use { input ->
            require(input.channel.size() == size.toLong()) { "Atomic replacement was not committed" }
            val buffer = ByteArray(8192)
            var remaining = size
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                require(count > 0) { "Committed file truncated" }
                digest.update(buffer, 0, count)
                remaining -= count
            }
            require(input.read() == -1 && digest.digest().contentEquals(expected)) {
                "Committed file differs from accepted snapshot"
            }
        }
        // A legacy backup remains the prior recovery source until the replacement has been verified.
        val backup = backupFile(base).toPath()
        if (observeWriteBoundary != null && entryAttributes(backup) != null) {
            observeWriteBoundary.invoke(PreviewWriteBoundary.LEGACY_BACKUP_BEFORE_REMOVAL)
        }
        Files.deleteIfExists(backup)
        observeWriteBoundary?.invoke(PreviewWriteBoundary.VERIFIED_BEFORE_RETURN)
    }
    fun export(uri: Uri, snapshot: PagedPreviewSnapshot) {
        require(snapshot.pending == null) { "Recovery checkpoint is not an interchange export" }
        checkNotNull(resolver.openOutputStream(uri, "wt")).buffered().use { writeSnapshot(it, snapshot) }
    }
    fun importCopy(uri: Uri): LocalImportResult {
        // Only source-read failures are known refusals. A failed write may already be visible;
        // leave it to the original executor's unknown outcome instead of claiming rollback.
        val source = try {
            (resolver.openInputStream(uri) ?: throw IOException("Source unavailable")).use { input ->
                readSnapshot(input, allowRecovery = false).root
            }
        } catch (refusal: ReadRefused) { return LocalImportResult.Refused(refusal.reason) }
          catch (_: CharacterCodingException) { return LocalImportResult.Refused(LocalReadFailure.INVALID_UTF8) }
          catch (_: IOException) { return LocalImportResult.Refused(LocalReadFailure.IO_FAILURE) }
          catch (_: SecurityException) { return LocalImportResult.Refused(LocalReadFailure.IO_FAILURE) }
        val id = UUID.randomUUID().toString()
        if (hasSqlite) check(!sqliteContains(id)) else check(!file(id).exists())
        val copied = PagedPreviewCodec.copyAsNew(source, SceneId(id),
            source.pages().associate { it.id to PageId(UUID.randomUUID().toString()) },
            source.pages().associate { it.layerId to LayerId(UUID.randomUUID().toString()) },
            source.scene.objects().associate { it.id to ObjectId(UUID.randomUUID().toString()) }
        )
        write(PagedPreviewSnapshot.fromRoot(copied))
        return LocalImportResult.Imported(copied)
    }
    fun listFolders(
        parentFilter: FolderFilter = FolderFilter.Any,
        limit: Int = PreviewCatalogBudget.maxDiskRows
    ): List<FolderRowSummary> = checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }
        .listFolders(parentFilter = parentFilter, limit = limit)

    fun createFolder(id: String, name: String, parentId: String? = null): FolderMutationResult =
        checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }.createFolder(id, name, parentId)

    fun renameFolder(id: String, name: String): FolderMutationResult =
        checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }.renameFolder(id, name)

    fun moveFolder(id: String, newParentId: String?): FolderMutationResult =
        checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }.moveFolder(id, newParentId)

    fun deleteEmptyFolder(id: String): FolderMutationResult =
        checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }.deleteEmptyFolder(id)

    fun trashFolderTree(id: String): FolderTreeTrashResult =
        checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }.trashFolderTree(id)

    fun restoreFolderTree(rootFolderId: String): FolderTreeTrashResult =
        checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }.restoreFolderTree(rootFolderId)

    fun listTrashedFolderGroups(limit: Int = PreviewCatalogBudget.maxDiskRows): List<TrashedFolderGroupSummary> =
        checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }.listTrashedFolderGroups(limit)

    fun inspectTrashPurge(): TrashPurgeSnapshot =
        checkNotNull(unifiedSqlite) { "Trash purge requires unified SQLite" }.inspectTrashPurge()

    fun purgeTrash(expectedSnapshotToken: String): TrashPurgeResult =
        checkNotNull(unifiedSqlite) { "Trash purge requires unified SQLite" }.purgeTrash(expectedSnapshotToken)

    fun moveDocumentToFolder(id: String, folderId: String?): DocumentMetadataMutationResult {
        val db = checkNotNull(unifiedSqlite) { "Folder organization requires unified SQLite" }
        if (!db.contains(id)) {
            val hasLegacy = entryAttributes(file(id).toPath()) != null ||
                entryAttributes(backupFile(file(id)).toPath()) != null
            if (!hasLegacy) return DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            readRecovery(id) // Migrate legacy NCP read-only before attaching folder metadata.
        }
        return db.moveDocumentToFolder(id, folderId)
    }

    fun setFavorite(id: String, favorite: Boolean): DocumentMetadataMutationResult {
        val db = checkNotNull(unifiedSqlite) { "Favorites require unified SQLite" }
        if (!db.contains(id)) {
            val hasLegacy = entryAttributes(file(id).toPath()) != null ||
                entryAttributes(backupFile(file(id)).toPath()) != null
            if (!hasLegacy) return DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND)
            readRecovery(id) // Migrate legacy NCP read-only before attaching favorite metadata.
        }
        return db.setFavorite(id, favorite)
    }

    fun catalog(
        scope: NoteListScope = NoteListScope.ACTIVE,
        folderFilter: FolderFilter = FolderFilter.Any,
        favoritesOnly: Boolean = false,
        sort: LibraryDocumentSort = LibraryDocumentSort.UPDATED_DESC,
    ): List<NoteSummary> {
        val comparator = when (sort) {
            LibraryDocumentSort.UPDATED_DESC -> if (scope == NoteListScope.TRASH) {
                compareByDescending<NoteSummary> { it.deletedAt ?: it.modified }.thenBy { it.id }
            } else {
                compareByDescending<NoteSummary> { it.modified }.thenBy { it.id }
            }
            LibraryDocumentSort.TITLE_ASC -> compareBy<NoteSummary>({ it.title }, { it.id })
        }
        if (!hasSqlite) {
            require(scope == NoteListScope.ACTIVE) { "Trash requires the SQLite library" }
            if (folderFilter is FolderFilter.InFolder || favoritesOnly) return emptyList()
            return fileCatalog().sortedWith(comparator)
        }
        val unified = unifiedSqlite
        if (unified != null) {
            val rows = unified.listDocuments(
                scope = scope,
                folderFilter = folderFilter,
                favoritesOnly = favoritesOnly,
                sort = sort,
                limit = PreviewCatalogBudget.maxDiskRows + 1,
            )
            if (rows.size > PreviewCatalogBudget.maxDiskRows) throw CatalogCapacityRefusal()
            val stored = rows.map {
                NoteSummary(
                    id = it.id,
                    title = it.title,
                    modified = it.modifiedAt,
                    deletedAt = it.deletedAt,
                    hasPrevious = it.hasAppBackup || it.hasAlphaV1Backup,
                    revision = it.revision,
                    folderId = it.folderId,
                    favorite = it.favorite,
                )
            }
            if (scope == NoteListScope.TRASH) return stored
            val legacy = if (folderFilter !is FolderFilter.InFolder && !favoritesOnly) legacyCatalog() else emptyList()
            if (stored.size + legacy.size > PreviewCatalogBudget.maxDiskRows) throw CatalogCapacityRefusal()
            return (stored + legacy).sortedWith(comparator)
        }
        val rows = sqliteRows(scope, PreviewCatalogBudget.maxDiskRows + 1)
        if (rows.size > PreviewCatalogBudget.maxDiskRows) throw CatalogCapacityRefusal()
        val stored = rows.map {
            NoteSummary(it.id, it.title, it.modifiedAt, it.deletedAt, it.hasPrevious, revision = it.revision)
        }
        if (scope == NoteListScope.TRASH) return stored
        if (folderFilter is FolderFilter.InFolder || favoritesOnly) return emptyList()
        // Every directory candidate counts before database exclusion; a large set of DB-owned files
        // cannot make enumeration or the exclusion set unbounded. Each lookup uses the primary key.
        val legacy = legacyCatalog()
        if (stored.size + legacy.size > PreviewCatalogBudget.maxDiskRows) throw CatalogCapacityRefusal()
        return (stored + legacy).sortedWith(comparator)
    }

    private fun fileCatalog(): List<NoteSummary> {
        ensureDirectory()
        val ids = linkedSetOf<String>()
        Files.newDirectoryStream(directory.toPath()).use { stream ->
            var entries = 0
            for (path in stream) {
                if (++entries > maxPreviewDirectoryEntries) throw CatalogCapacityRefusal()
                val name = path.fileName.toString()
                if (name.endsWith(".ncp.new")) {
                    // A process can leave a first write behind before the document has a visible ID.
                    val id = name.removeSuffix(".ncp.new")
                    if (isLocalPreviewDocumentId(id) && entryAttributes(path)?.isRegularFile == true &&
                        entryAttributes(file(id).toPath()) == null &&
                        entryAttributes(File(directory, "$id.ncp.bak").toPath()) == null) {
                        try { Files.deleteIfExists(path) } catch (_: IOException) { /* Retry on a later scan. */ }
                    }
                    continue
                }
                if (!name.endsWith(".ncp") && !name.endsWith(".ncp.bak")) continue
                val id = name.removeSuffix(".bak").removeSuffix(".ncp")
                if (!isLocalPreviewDocumentId(id) ||
                    entryAttributes(path)?.isRegularFile != true) continue
                ids.add(id)
                if (ids.size > PreviewCatalogBudget.maxDiskRows) throw CatalogCapacityRefusal()
            }
        }
        return ids.map { id ->
            val title = try { readHeader(id).title }
                catch (_: IOException) { "待恢复的笔记" }
                catch (_: IllegalArgumentException) { "待恢复的笔记" }
            NoteSummary(id, title, file(id).lastModified())
        }
    }

    /** SQLite migration enumeration is deliberately read-only: no orphan staging cleanup or .bak move. */
    private fun legacyCatalog(): List<NoteSummary> {
        if (!directory.isDirectory) return emptyList() // The database alone is authoritative once opened.
        val ids = linkedSetOf<String>()
        Files.newDirectoryStream(directory.toPath()).use { stream ->
            var entries = 0
            for (path in stream) {
                if (++entries > maxPreviewDirectoryEntries) throw CatalogCapacityRefusal()
                val name = path.fileName.toString()
                if (!name.endsWith(".ncp") && !name.endsWith(".ncp.bak")) continue
                val id = name.removeSuffix(".bak").removeSuffix(".ncp")
                if (!isLocalPreviewDocumentId(id) || entryAttributes(path)?.isRegularFile != true) continue
                ids.add(id)
                if (ids.size > PreviewCatalogBudget.maxDiskRows) throw CatalogCapacityRefusal()
            }
        }
        return ids.filterNot { sqliteContains(it) }.map { id ->
            val title = try { readHeader(id).title }
                catch (_: IOException) { "待恢复的笔记" }
                catch (_: IllegalArgumentException) { "待恢复的笔记" }
            NoteSummary(id, title, file(id).lastModified())
        }
    }

    private fun readHeader(id: String): PagedPreviewHeader {
        val base = file(id)
        checkStorageEntries(base)
        val source = backupFile(base).takeIf { entryAttributes(it.toPath()) != null } ?: base
        return FileInputStream(source).use(::readHeader).also { require(it.documentId == id) }
    }

    private fun readHeader(stream: FileInputStream): PagedPreviewHeader {
        val input = stream.buffered(256); val bytes = java.io.ByteArrayOutputStream(1024); var newlines = 0
        while (newlines < 2) {
            require(bytes.size() < 4096) { "Invalid catalog header" }
            val value = input.read(); require(value >= 0) { "Invalid catalog header" }
            bytes.write(value); if (value == 10) newlines++
        }
        return PreviewRecoveryCodec.header(decode(bytes.toByteArray()))
    }
    private fun decode(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    fun read(id: String): DocumentRoot = readRecovery(id).let {
        require(it.pending == null) { "Pending recovery requires the original owner" }; it.root
    }
    fun readRecovery(id: String): PagedPreviewSnapshot {
        if (hasSqlite) return readSqliteRecovery(id)
        return readFileRecovery(id)
    }

    private fun readFileRecovery(id: String): PagedPreviewSnapshot {
        val base = file(id)
        checkStorageEntries(base)
        val backup = backupFile(base).takeIf { entryAttributes(it.toPath()) != null }
        val snapshot = FileInputStream(backup ?: base).use { stream ->
            if (stream.channel.size() > PagedPreviewCodec.MAX_UTF8_BYTES.toLong()) throw ReadRefused(LocalReadFailure.BYTE_CAPACITY)
            readSnapshot(stream, allowRecovery = true)
        }
        if (snapshot.documentId != id) throw ReadRefused(LocalReadFailure.WRONG_DOCUMENT)
        if (backup != null) Files.move(backup.toPath(), base.toPath(), ATOMIC_MOVE)
        Files.deleteIfExists(stagingFile(base).toPath())
        return snapshot
    }

    private fun decodeStoredCheckpoint(bytes: ByteArray, id: String): PagedPreviewSnapshot {
        if (bytes.size > PagedPreviewCodec.MAX_UTF8_BYTES) throw ReadRefused(LocalReadFailure.BYTE_CAPACITY)
        val snapshot = readSnapshot(ByteArrayInputStream(bytes), allowRecovery = true)
        if (snapshot.documentId != id) throw ReadRefused(LocalReadFailure.WRONG_DOCUMENT)
        return snapshot
    }

    private fun readLegacyBytesForMigration(id: String): Pair<ByteArray, Long> {
        val base = file(id)
        checkStorageEntries(base)
        val source = backupFile(base).takeIf { entryAttributes(it.toPath()) != null } ?: base
        val bytes = FileInputStream(source).use { input ->
            if (input.channel.size() > PagedPreviewCodec.MAX_UTF8_BYTES.toLong()) {
                throw ReadRefused(LocalReadFailure.BYTE_CAPACITY)
            }
            BoundedPreviewInput(input).readBytes()
        }
        return bytes to base.lastModified()
    }

    private fun readSqliteRecovery(id: String): PagedPreviewSnapshot {
        check(hasSqlite)
        sqliteLoad(id)?.let { current ->
            if (current.deletedAt != null) throw ReadRefused(LocalReadFailure.TRASHED)
            return decodeStoredCheckpoint(current.checkpoint, id)
        }
        val (legacyBytes, modifiedAt) = readLegacyBytesForMigration(id)
        val migrated = decodeStoredCheckpoint(legacyBytes, id)
        if (sqliteInsertLegacyIfAbsent(id, migrated.title, migrated.version, modifiedAt, legacyBytes)) return migrated
        val current = sqliteLoad(id) ?: throw IOException("Legacy migration lost a database race")
        return decodeStoredCheckpoint(current.checkpoint, id)
    }

    fun acceptRecovery(snapshot: PagedPreviewSnapshot, id: String): LocalRecoveryRead {
        val content = PreviewDocumentReader.accept(snapshot.root)
        val reason = content.failure
        if (reason != null) return LocalRecoveryRead.Refused(when (reason) {
            PreviewReadFailure.CHARACTER_CAPACITY -> LocalReadFailure.CHARACTER_CAPACITY
            PreviewReadFailure.INVALID_OR_UNSUPPORTED_FORMAT -> LocalReadFailure.INVALID_FORMAT
            PreviewReadFailure.UNSUPPORTED_PREVIEW_CONTENT -> LocalReadFailure.UNSUPPORTED_CONTENT
        })
        return if (snapshot.documentId == id) LocalRecoveryRead.Opened(snapshot) else LocalRecoveryRead.Refused(LocalReadFailure.WRONG_DOCUMENT)
    }
    fun readOutcome(id: String): LocalRecoveryRead {
        if (!isLocalPreviewDocumentId(id)) return LocalRecoveryRead.Refused(LocalReadFailure.INVALID_LOCAL_IDENTITY)
        return try {
            beforeRead()
            LocalRecoveryRead.Opened(readRecovery(id))
        } catch (refusal: ReadRefused) { LocalRecoveryRead.Refused(refusal.reason) }
          catch (_: UnifiedStorageException) { LocalRecoveryRead.Refused(LocalReadFailure.DATABASE_FAILURE) }
          catch (_: SQLiteException) { LocalRecoveryRead.Refused(LocalReadFailure.DATABASE_FAILURE) }
          catch (_: IOException) { LocalRecoveryRead.Refused(LocalReadFailure.IO_FAILURE) }
    }
    fun readOutcomeWithPosition(id: String): Pair<LocalRecoveryRead, ReadingPositionIoRead?> {
        val outcome = readOutcome(id)
        val position = if (outcome is LocalRecoveryRead.Opened && unifiedSqlite != null) {
            loadReadingPositionSafely(id)
        } else null
        return outcome to position
    }

    fun setTrashed(id: String, trashed: Boolean) {
        check(hasSqlite) { "Trash requires SQLite" }
        if (!sqliteContains(id)) readRecovery(id) // Copy a legacy document before hiding it.
        sqliteSetDeleted(id, trashed)
    }

    internal data class SetTrashedResult(val refusal: String?)

    internal fun setTrashedWithOutcome(id: String, trashed: Boolean): SetTrashedResult = try {
        setTrashed(id, trashed)
        SetTrashedResult(null)
    } catch (error: UnifiedStorageException) {
        if (!trashed && error.failure == StorageFailure.OPERATION_CONFLICT &&
            error.message?.contains("GROUPED_NOTE") == true
        ) {
            SetTrashedResult("该笔记随所属目录一起在回收站中，请整体恢复目录")
        } else {
            throw error
        }
    }

    internal data class RenameStoredResult(val refusal: String?)

    fun renameStored(id: String, title: String, budget: DocumentBudget): RenameStoredResult {
        check(hasSqlite) { "Library rename requires SQLite" }
        val renamed: PagedPreviewSnapshot
        try {
            val current = readRecovery(id)
            if (current.pending != null) {
                return RenameStoredResult("当前笔记含待恢复的未提交笔迹，请先打开笔记完成提交后再重命名")
            }
            val opened = PagedPreviewNotebook.openRecovery(current, UUID.randomUUID().toString(), budget)
            val note = opened.notebook
                ?: return RenameStoredResult(LocalReadFailure.UNSUPPORTED_CONTENT.message)
            if (!note.rename(title)) {
                val refusal = note.lastFailure.previewMessage()
                note.retire()
                return RenameStoredResult(refusal)
            }
            renamed = note.capture()
            check(note.retire())
        } catch (refusal: ReadRefused) {
            return RenameStoredResult(refusal.reason.message)
        } catch (_: UnifiedStorageException) {
            return RenameStoredResult(LocalReadFailure.DATABASE_FAILURE.message)
        } catch (_: SQLiteException) {
            return RenameStoredResult(LocalReadFailure.DATABASE_FAILURE.message)
        } catch (_: IOException) {
            return RenameStoredResult(LocalReadFailure.IO_FAILURE.message)
        } catch (_: Exception) {
            // No rename write has been invoked in this section. Keep failures before write distinct
            // from exceptions thrown by write itself, whose commit outcome may be unknown.
            return RenameStoredResult("重命名未执行，请刷新列表确认后重试")
        }
        write(renamed)
        return RenameStoredResult(null)
    }

    internal data class PreviousRestoreResult(val refusal: String?)

    /** A known safe refusal; a null refusal means the generation swap committed. */
    fun restorePrevious(id: String, expected: RestoreVersion? = null): PreviousRestoreResult {
        check(hasSqlite) { "Previous-version restore requires SQLite" }
        var readingPrevious = false
        try {
            val current = readRecovery(id)
            if (current.pending != null) {
                return PreviousRestoreResult("当前笔记含已持久化但尚未提交的笔迹；恢复上一版本可能覆盖该恢复记录，请先打开当前笔记完成提交")
            }
            readingPrevious = true
            val previous = sqliteLoadPrevious(id)
                ?: return PreviousRestoreResult("没有可恢复的上一版本，当前版本与上一版本未交换")
            // A pending previous generation is allowed to become current: opening it adopts the exact
            // recovery command, and the same current-pending guard then prevents another swap.
            decodeStoredCheckpoint(previous.checkpoint, id)
        } catch (refusal: ReadRefused) {
            val source = if (readingPrevious) "上一版本无法读取" else "当前笔记无法读取"
            return PreviousRestoreResult("$source，当前版本与上一版本未交换：${refusal.reason.message}")
        } catch (_: UnifiedStorageException) {
            val source = if (readingPrevious) "上一版本无法读取" else "当前笔记无法读取"
            return PreviousRestoreResult("$source，当前版本与上一版本未交换：${LocalReadFailure.DATABASE_FAILURE.message}")
        } catch (_: SQLiteException) {
            val source = if (readingPrevious) "上一版本无法读取" else "当前笔记无法读取"
            return PreviousRestoreResult("$source，当前版本与上一版本未交换：${LocalReadFailure.DATABASE_FAILURE.message}")
        } catch (_: IOException) {
            val source = if (readingPrevious) "上一版本无法读取" else "当前笔记无法读取"
            return PreviousRestoreResult("$source，当前版本与上一版本未交换：${LocalReadFailure.IO_FAILURE.message}")
        } catch (_: Exception) {
            // No generation swap has been invoked in this section. Keep these preflight failures
            // separate from exceptions thrown by restorePrevious itself, whose outcome is unknown.
            val source = if (readingPrevious) "上一版本无法读取" else "当前笔记无法读取"
            return PreviousRestoreResult("$source，当前版本与上一版本未交换，请刷新列表确认后重试")
        }
        if (!sqliteRestorePrevious(id, expected)) {
            return PreviousRestoreResult("列表中的保存版本已变化，请刷新后再恢复；本次未再次交换版本")
        }
        return PreviousRestoreResult(null)
    }

    fun close() {
        sqlite?.close()
        unifiedSqlite?.close()
    }

}

/** Counts actual bytes, including on providers without a reliable length. */
internal class BoundedPreviewInput(private val source: InputStream) : FilterInputStream(source) {
    private var remaining = PagedPreviewCodec.MAX_UTF8_BYTES

    override fun read(): Int {
        val value = source.read()
        if (value >= 0 && --remaining < 0) throw ReadRefused(LocalReadFailure.BYTE_CAPACITY)
        return value
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = source.read(bytes, offset, minOf(length, remaining + 1))
        if (count == 0) throw IOException("Preview input stream made no progress")
        if (count > remaining) throw ReadRefused(LocalReadFailure.BYTE_CAPACITY)
        if (count > 0) remaining -= count
        return count
    }
}

private fun readSnapshot(input: InputStream, allowRecovery: Boolean): PagedPreviewSnapshot {
    val bytes = BoundedPreviewInput(input)
    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val reader = InputStreamReader(bytes, decoder)
    val result = try {
        if (allowRecovery) AndroidPreviewTextCodec.readCheckpoint(reader) else AndroidPreviewTextCodec.readDocument(reader)
    } catch (_: CharacterCodingException) {
        // Byte capacity takes precedence even when a provider contains invalid UTF-8 before the limit.
        val buffer = ByteArray(8192)
        while (bytes.read(buffer) >= 0) Unit
        throw ReadRefused(LocalReadFailure.INVALID_UTF8)
    }
    return result.snapshot ?: throw ReadRefused(checkNotNull(result.failure).localReason())
}

private fun writeSnapshot(output: OutputStream, snapshot: PagedPreviewSnapshot,
                          observe: ((PreviewWriteBoundary) -> Unit)? = null): Int {
    var count = 0
    var prefix = 0
    val beforeWrite: ((Int) -> Unit)? = if (observe != null) { size -> prefix = size / 2 } else null
    AndroidPreviewTextCodec.write(snapshot, beforeWrite) { line ->
        val bytes = line.toByteArray(Charsets.UTF_8)
        if (observe != null && prefix > count && prefix <= count + bytes.size) {
            val partial = prefix - count
            output.write(bytes, 0, partial)
            output.flush()
            observe(PreviewWriteBoundary.PREFIX_WRITTEN_BEFORE_SYNC)
            output.write(bytes, partial, bytes.size - partial)
        } else output.write(bytes)
        count += bytes.size
    }
    return count
}
