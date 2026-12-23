package dev.notecore.app.storage

import dev.notecore.storage.BackupOrigin
import dev.notecore.storage.SaveDocumentRequest
import dev.notecore.storage.StorageFailure
import dev.notecore.storage.UnifiedStorageException
import dev.notecore.storage.UnifiedStorageSchema
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android `SQLiteDatabase` adapter verification against real pinned `alpha-v1` fixture.
 * Executed when the Android SDK 36 platform is installed (CI / dev host).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnifiedStoreAndroidTest {
    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "fixtures/storage/alpha-v1/alpha-v1.sqlite").isFile) return dir
            dir = dir.parentFile
        }
        error("Repository root not found")
    }

    @Test
    fun androidSqliteRoundTripAndPinnedAlphaV1Migration() {
        val dir = Files.createTempDirectory("android-unified-store-").toFile()
        val alphaFile = File(repoRoot(), "fixtures/storage/alpha-v1/alpha-v1.sqlite")
        val alphaShaBefore = sha256(alphaFile)
        val conn = AndroidUnifiedSqlDatabase(File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME))
        try {
            val store = dev.notecore.storage.UnifiedStoreCoordinator(conn, AndroidUnifiedStoreFactory.sha256, { 1_700_000_000_000L })
            store.openAndInitialize()
            store.ensureWorkspace("local")

            val payload = ByteArray(UnifiedStorageSchema.CHUNK_BYTES + 2048) { (it and 0xFF).toByte() }
            val receipt = store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-android-1",
                    workspaceId = "local",
                    documentId = "doc-android",
                    title = "Android Multi-Segment",
                    expectedRevision = -1L,
                    targetRevision = 0L,
                    bodyBytes = payload
                )
            )
            assertFalse(receipt.replayed)
            assertContentEquals(payload, assertNotNull(store.loadDocument("local", "doc-android")).bodyBytes)

            val alpha = AndroidAlphaV1Reader.readAll(alphaFile)
            val report = store.migrateAlphaV1("local", alpha.currents, alpha.backups)
            assertEquals(5, report.migratedCurrentCount)
            assertEquals(5, report.migratedBackupCount)
            assertNull(store.loadDocument("local", "synthetic-backup-only-orphan", includeTrashed = true))
            assertEquals(
                9L,
                assertNotNull(store.loadBackup("local", "synthetic-backup-only-orphan", BackupOrigin.ALPHA_V1_BACKUP)).summary.revision
            )
            assertEquals(alphaShaBefore, sha256(alphaFile))
        } finally {
            conn.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun androidRefusesDamagedDatabaseWithoutRecreating() {
        val dir = Files.createTempDirectory("android-unified-corrupt-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        try {
            dbFile.writeBytes("not-a-sqlite-database".encodeToByteArray().copyOf(4096))
            val original = dbFile.readBytes()
            val conn = AndroidUnifiedSqlDatabase(dbFile)
            try {
                val store = dev.notecore.storage.UnifiedStoreCoordinator(conn, AndroidUnifiedStoreFactory.sha256, { 1_700_000_000_000L })
                val error = try {
                    store.openAndInitialize()
                    null
                } catch (e: UnifiedStorageException) {
                    e
                }
                assertNotNull(error)
                assertEquals(StorageFailure.REPAIR_REQUIRED, error.failure)
                assertContentEquals(original, dbFile.readBytes())
            } finally {
                conn.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
