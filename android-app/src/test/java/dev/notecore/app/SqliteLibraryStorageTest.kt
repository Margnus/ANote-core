package dev.notecore.app

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import dev.notecore.document.PagedPreviewCodec
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PagedPreviewSnapshot
import java.io.File
import java.nio.file.Files
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SqliteLibraryStorageTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private fun snapshot(id: String, title: String, session: String, renamed: String? = null): PagedPreviewSnapshot {
        val note = PagedPreviewNotebook.create(id, title, session)
        if (renamed != null) assertTrue(note.rename(renamed))
        return note.capture()
    }

    private fun io(directory: File, database: AlphaNoteDatabase): PreviewFileIO =
        PreviewFileIO(directory, context.contentResolver, sqlite = database)

    @Test fun corruptLibraryRefusesOpenWithoutRecreatingOrMigratingLegacyOverIt() {
        val directory = Files.createTempDirectory("sqlite-corrupt-open-").toFile()
        val file = File(directory, "library.sqlite")
        val database = AlphaNoteDatabase(file)
        val id = "corrupt-open"
        try {
            val storage = io(directory, database)
            val legacy = File(directory, "$id.ncp")
            val original = snapshot(id, "Older", "legacy").encode().toByteArray()
            legacy.writeBytes(original)
            storage.write(snapshot(id, "First", "first"))
            storage.write(snapshot(id, "First", "second", "Latest"))
            database.close()
            java.io.RandomAccessFile(file, "rw").use { it.writeByte(0) }
            val damaged = file.readBytes()
            repeat(2) {
                val outcome = assertIs<LocalRecoveryRead.Refused>(storage.readOutcome(id))
                assertEquals(LocalReadFailure.DATABASE_FAILURE, outcome.reason)
                assertContentEquals(damaged, file.readBytes())
                assertContentEquals(original, legacy.readBytes())
            }
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun checkpointRetryAndReopenPreserveOnePreviousGenerationAndTrash() {
        val directory = Files.createTempDirectory("sqlite-library-").toFile()
        val databaseFile = File(directory, "library.sqlite")
        var time = 1_700_000_000_000L
        var database = AlphaNoteDatabase(databaseFile) { time }
        val id = "alpha-note"
        try {
            val first = snapshot(id, "First", "session-one")
            val second = snapshot(id, "First", "session-two", "Second")
            val storage = io(directory, database)
            storage.write(first)
            time += 1_000
            storage.write(second)
            time += 1_000
            storage.write(second) // Unknown-result retry after a committed write.

            val listed = storage.catalog().single()
            assertEquals("Second", listed.title)
            assertTrue(listed.hasPrevious)
            assertTrue(!File(directory, "$id.ncp").exists())

            database.close()
            database = AlphaNoteDatabase(databaseFile) { time }
            val reopened = io(directory, database)
            assertEquals("Second", reopened.readRecovery(id).title)
            reopened.restorePrevious(id)
            assertEquals("First", reopened.readRecovery(id).title)
            assertEquals(0L, reopened.readRecovery(id).version)
            assertTrue(reopened.catalog().single().hasPrevious)

            reopened.setTrashed(id, true)
            assertTrue(reopened.catalog().isEmpty())
            assertEquals("First", reopened.catalog(NoteListScope.TRASH).single().title)
            reopened.setTrashed(id, false)
            assertEquals("First", reopened.catalog().single().title)
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun staleListCannotRestoreAfterRevisionReuseEvenWithFrozenClock() {
        val directory = Files.createTempDirectory("restore-aba-").toFile()
        val file = File(directory, "library.sqlite")
        val database = AlphaNoteDatabase(file) { 100L }
        val id = "restore-aba"
        try {
            val storage = io(directory, database)
            storage.write(snapshot(id, "A", "first"))
            storage.write(snapshot(id, "A", "second", "B"))
            val stale = storage.catalog().single()
            assertNull(storage.restorePrevious(id, RestoreVersion(assertNotNull(stale.revision), stale.modified)).refusal)
            val edited = snapshot(id, "A", "third", "C")
            storage.write(edited)
            database.close()
            val fresh = storage.catalog().single()
            assertEquals(stale.revision, fresh.revision)
            assertEquals("C", fresh.title)
            val current = assertNotNull(database.load(id)).checkpoint
            val backup = assertNotNull(database.loadPrevious(id)).checkpoint
            assertTrue(storage.restorePrevious(id, RestoreVersion(assertNotNull(stale.revision), stale.modified)).refusal.orEmpty().contains("保存版本已变化"))
            assertContentEquals(current, assertNotNull(database.load(id)).checkpoint)
            assertContentEquals(backup, assertNotNull(database.loadPrevious(id)).checkpoint)
            storage.write(edited)
            assertNull(storage.restorePrevious(id, RestoreVersion(assertNotNull(fresh.revision), fresh.modified)).refusal)
            assertEquals("A", storage.readRecovery(id).title)
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun repeatedRestoreWithListRevisionDoesNotSwapGenerationsTwice() {
        val directory = Files.createTempDirectory("sqlite-restore-cas-").toFile()
        val database = AlphaNoteDatabase(File(directory, "library.sqlite"))
        val id = "restore-cas"
        try {
            val storage = io(directory, database)
            storage.write(snapshot(id, "First", "restore-first"))
            storage.write(snapshot(id, "Second", "restore-second", "Renamed"))
            val listed = storage.catalog().single()
            val expected = RestoreVersion(assertNotNull(listed.revision), listed.modified)
            assertTrue(listed.hasPrevious)

            assertNull(storage.restorePrevious(id, expected).refusal)
            val restoredCurrent = assertNotNull(database.load(id)).checkpoint
            val restoredPrevious = assertNotNull(database.loadPrevious(id)).checkpoint
            assertEquals(0L, assertNotNull(database.load(id)).revision)

            val repeated = storage.restorePrevious(id, expected)
            assertTrue(repeated.refusal.orEmpty().contains("保存版本已变化"))
            assertContentEquals(restoredCurrent, assertNotNull(database.load(id)).checkpoint)
            assertContentEquals(restoredPrevious, assertNotNull(database.loadPrevious(id)).checkpoint)
            assertEquals(0L, storage.catalog().single().revision)
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun legacyBackupIsCopiedWithoutMovingOrModifyingEitherSource() {
        val directory = Files.createTempDirectory("sqlite-legacy-").toFile()
        val databaseFile = File(directory, "library.sqlite")
        var database = AlphaNoteDatabase(databaseFile)
        val id = "legacy-note"
        try {
            val base = snapshot(id, "Base", "legacy-base").encode().toByteArray(Charsets.UTF_8)
            val backup = snapshot(id, "Base", "legacy-backup", "Backup title").encode().toByteArray(Charsets.UTF_8)
            val baseFile = File(directory, "$id.ncp").apply { writeBytes(base); setLastModified(1_234L) }
            val backupFile = File(directory, "$id.ncp.bak").apply { writeBytes(backup); setLastModified(2_345L) }
            val baseBefore = baseFile.readBytes()
            val backupBefore = backupFile.readBytes()

            val storage = io(directory, database)
            assertEquals("Backup title", storage.catalog().single().title)
            val opened = assertIs<LocalRecoveryRead.Opened>(storage.readOutcome(id)).snapshot
            assertEquals("Backup title", opened.title)
            assertEquals(1, opened.root.revision)
            assertContentEquals(baseBefore, baseFile.readBytes())
            assertContentEquals(backupBefore, backupFile.readBytes())
            assertTrue(!File(directory, "$id.ncp.new").exists())

            storage.setTrashed(id, true)
            assertTrue(storage.catalog().isEmpty(), "Trashed legacy source must not reappear in active library")
            assertEquals("Backup title", storage.catalog(NoteListScope.TRASH).single().title)
            assertEquals(LocalReadFailure.TRASHED,
                assertIs<LocalRecoveryRead.Refused>(storage.readOutcome(id)).reason)
            assertContentEquals(baseBefore, baseFile.readBytes())
            assertContentEquals(backupBefore, backupFile.readBytes())

            database.close()
            check(baseFile.renameTo(File(directory.parentFile, "$id.removed-ncp")))
            check(backupFile.renameTo(File(directory.parentFile, "$id.removed-bak")))
            database = AlphaNoteDatabase(databaseFile)
            val reopened = io(directory, database)
            assertTrue(reopened.catalog().isEmpty())
            assertEquals(1, reopened.catalog(NoteListScope.TRASH).size)
            reopened.setTrashed(id, false)
            assertEquals("Backup title", reopened.readRecovery(id).title)
            assertEquals(1, reopened.catalog().size)
        } finally {
            database.close()
            File(directory.parentFile, "$id.removed-ncp").delete()
            File(directory.parentFile, "$id.removed-bak").delete()
            directory.deleteRecursively()
        }
    }

    @Test fun largeCheckpointDoesNotCrossCursorWindowAndBackupRestorePreservesBytes() {
        val directory = Files.createTempDirectory("sqlite-large-checkpoint-").toFile()
        val databaseFile = File(directory, "library.sqlite")
        var database = AlphaNoteDatabase(databaseFile)
        val id = "large-checkpoint"
        try {
            val first = ByteArray(17 * 1024 * 1024) { index -> (index * 31 + 7).toByte() }
            val second = first.copyOf().also { it[it.size - 1] = 0x51 }
            assertTrue(database.save(id, "Large", 1, first))
            assertContentEquals(first, checkNotNull(database.load(id)).checkpoint)
            assertTrue(database.save(id, "Large renamed", 2, second))
            assertTrue(!database.save(id, "Large renamed", 2, second), "Identical retry must be idempotent")
            database.close()
            database = AlphaNoteDatabase(databaseFile)
            val reopened = checkNotNull(database.load(id))
            assertEquals(2L, reopened.revision)
            assertContentEquals(second, reopened.checkpoint)
            assertContentEquals(first, checkNotNull(database.loadPrevious(id)).checkpoint)
            database.restorePrevious(id)
            val restored = checkNotNull(database.load(id))
            assertEquals(1L, restored.revision)
            assertContentEquals(first, restored.checkpoint)
            assertTrue(database.loadPrevious(id)?.checkpoint?.contentEquals(second) == true)
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun trashedAppRowSuppressesSameIdLegacyFileInActiveCatalog() {
        val directory = Files.createTempDirectory("sqlite-id-collision-").toFile()
        val database = AlphaNoteDatabase(File(directory, "library.sqlite"))
        val id = "same-id"
        try {
            val legacy = snapshot(id, "Legacy file", "legacy-session")
            val source = legacy.encode().toByteArray(Charsets.UTF_8)
            val file = File(directory, "$id.ncp").apply { writeBytes(source) }
            val storage = io(directory, database)
            storage.write(snapshot(id, "Database app row", "app-session"))
            storage.setTrashed(id, true)

            assertTrue(storage.catalog().isEmpty())
            assertEquals("Database app row", storage.catalog(NoteListScope.TRASH).single().title)
            assertEquals(LocalReadFailure.TRASHED,
                assertIs<LocalRecoveryRead.Refused>(storage.readOutcome(id)).reason)
            assertContentEquals(source, file.readBytes())
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun directoryEnumerationStopsAtIndependentTotalEntryLimit() {
        val directory = Files.createTempDirectory("sqlite-directory-capacity-").toFile()
        val database = AlphaNoteDatabase(File(directory, "library.sqlite"))
        try {
            val storage = io(directory, database)
            repeat(maxPreviewDirectoryEntries + 1) { index ->
                assertTrue(File(directory, "unrelated-$index.tmp").createNewFile())
            }
            assertFailsWith<CatalogCapacityRefusal> { storage.catalog() }
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun oversizedStoredBlobIsRefusedBeforeCheckpointAllocation() {
        val directory = Files.createTempDirectory("sqlite-oversized-row-").toFile()
        val databaseFile = File(directory, "library.sqlite")
        val database = AlphaNoteDatabase(databaseFile)
        val id = "oversized-row"
        try {
            val checkpoint = snapshot(id, "Small first", "small-session").encode().toByteArray()
            database.save(id, "Small first", 0, checkpoint)
            SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("UPDATE note_document SET checkpoint = zeroblob(?) WHERE id = ?",
                    arrayOf<Any?>(PagedPreviewCodec.MAX_UTF8_BYTES + 1, id))
            }
            val refused = assertFailsWith<ReadRefused> { database.load(id) }
            assertEquals(LocalReadFailure.BYTE_CAPACITY, refused.reason)
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }

    @Test fun invalidLegacyRemainsVisibleAndCannotBeHiddenByTrashMigration() {
        val directory = Files.createTempDirectory("sqlite-invalid-legacy-").toFile()
        val database = AlphaNoteDatabase(File(directory, "library.sqlite"))
        val id = "broken-note"
        try {
            val source = File(directory, "$id.ncp").apply { writeText("not a preview", Charsets.UTF_8) }
            val before = source.readBytes()
            val storage = io(directory, database)
            assertEquals("待恢复的笔记", storage.catalog().single().title)
            val refusal = assertIs<LocalRecoveryRead.Refused>(storage.readOutcome(id))
            assertEquals(LocalReadFailure.INVALID_FORMAT, refusal.reason)
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { storage.setTrashed(id, true) }
            assertTrue(storage.catalog().single().deletedAt == null)
            assertContentEquals(before, source.readBytes())
            assertEquals(null, database.load(id))
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }
}
