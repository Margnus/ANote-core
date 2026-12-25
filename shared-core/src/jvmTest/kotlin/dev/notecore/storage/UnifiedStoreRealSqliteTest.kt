package dev.notecore.storage

import dev.notecore.canvas.preview.PreviewViewport
import dev.notecore.canvas.prototype.LayerId
import dev.notecore.canvas.prototype.SceneId
import dev.notecore.canvas.prototype.SceneSnapshot
import dev.notecore.document.DocumentRoot
import dev.notecore.document.PageDescriptor
import dev.notecore.document.PageId
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PreviewReadingPosition
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val sqliteTestPython = System.getenv("PYTHON_BIN")?.takeIf { it.isNotBlank() }
    ?: if (File.separatorChar == '/') "python3" else "python"

/**
 * End-to-end verification of [UnifiedStoreCoordinator] against a real SQLite 3.x engine
 * driven via Python's stdlib `sqlite3` module (zero extra Gradle dependencies, works offline),
 * including read-only migration of the pinned `fixtures/storage/alpha-v1/alpha-v1.sqlite`
 * and `fixtures/storage/dev041-legacy-v1.ncp` fixtures.
 */
class UnifiedStoreRealSqliteTest {
    private val json = Json { ignoreUnknownKeys = false }
    private val sha256 = Sha256Digest { bytes -> sha256Hex(bytes) }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "fixtures/storage/alpha-v1/alpha-v1.sqlite").isFile) return dir
            dir = dir.parentFile
        }
        error("Unable to locate repository root from ${File("").absolutePath}")
    }

    private fun withCoordinator(
        faultHook: (SavePhase) -> Unit = {},
        clock: () -> Long = { 1_700_000_000_000L },
        block: (File, PythonSqliteConnection, UnifiedStoreCoordinator) -> Unit
    ) {
        val dir = Files.createTempDirectory("notecore-unified-sqlite-").toFile()
        val dbFile = File(dir, UnifiedStorageSchema.DATABASE_FILE_NAME)
        val conn = PythonSqliteConnection(dbFile, json)
        try {
            val coordinator = UnifiedStoreCoordinator(conn, sha256, StorageClock(clock), faultHook)
            block(dbFile, conn, coordinator)
        } finally {
            conn.close()
            dir.deleteRecursively()
        }
    }

    private fun makeBytes(size: Int, seed: Int): ByteArray {
        val out = ByteArray(size)
        for (i in out.indices) {
            out[i] = ((i * 31 + seed * 17) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun mixedLibraryKeepsSharedPdfHistoryAcrossRetriesAndReopen() {
        var interrupt = false
        withCoordinator(faultHook = { if (interrupt && it == SavePhase.BEFORE_OPERATION) error("cut") }) { dbFile, conn, db ->
            db.openAndInitialize()
            db.ensureWorkspace("local")
            val hash = sha256Hex("shared".encodeToByteArray())
            val source = PdfInspection(hash, 6, 4)
            val codec = PdfAnnotationValidator { m, text ->
                require(Json.parseToJsonElement(text).jsonObject.getValue("id").jsonPrimitive.content == m.id)
            }
            val count = 128
            val big = "x".repeat(2 * UnifiedStorageSchema.CHUNK_BYTES)
            fun pdf(i: Int, rev: Int): PdfCheckpoint {
                val meta = PdfMetadata("pdf-$i", "PDF $i", hash, 6, 4, i.toLong())
                val ink = if (i % 32 == 0) big else "ink"
                return PdfCheckpoint(meta, """{"id":"pdf-$i","rev":$rev,"data":"$ink"}""")
            }
            repeat(count) { i ->
                db.saveDocument(SaveDocumentRequest("n-$i", "local", "note-$i", title = "Note $i",
                    expectedRevision = -1, targetRevision = 0, bodyBytes = makeBytes(512, i)))
                repeat(3) { rev ->
                    fun write() = db.savePdf("local", rev - 1L, pdf(i, rev), source, codec)
                    if (i % 32 == 0 && rev == 2) {
                        interrupt = true
                        assertFailsWith<IllegalStateException> { write() }
                        interrupt = false
                        assertEquals(pdf(i, 1), db.loadPdf("local", "pdf-$i", source, codec)?.checkpoint)
                    }
                    assertEquals(rev.toLong(), write().revision)
                    if (rev == 2) assertTrue(write().replayed)
                }
                if (i % 8 == 7) db.setTrashed("trash-$i", "local", "pdf-$i", true)
            }
            assertEquals(1L, scalar(conn, "SELECT COUNT(*) FROM resource"))
            assertEquals(384L, scalar(conn, "SELECT COUNT(*) FROM resource_manifest"))
            assertEquals(528L, scalar(conn, "SELECT COUNT(*) FROM operation"))
            val other = PythonSqliteConnection(dbFile, json)
            try {
                val fresh = UnifiedStoreCoordinator(other, sha256, StorageClock { 5000 })
                fresh.openAndInitialize()
                assertEquals(128, fresh.listDocuments("local", kind = DocumentKind.PAGED).size)
                assertEquals(112, fresh.listDocuments("local", kind = DocumentKind.PDF).size)
                assertEquals(16, fresh.listDocuments("local", trashed = true, kind = DocumentKind.PDF).size)
                repeat(count) { i ->
                    assertContentEquals(makeBytes(512, i), fresh.loadDocument("local", "note-$i")?.bodyBytes)
                    val head = fresh.loadDocument("local", "pdf-$i", includeTrashed = true)
                    assertContentEquals(pdf(i, 2).encode(), head?.bodyBytes)
                    assertContentEquals(pdf(i, 1).encode(), fresh.loadBackup("local", "pdf-$i", BackupOrigin.APP)?.bodyBytes)
                }
                fun audit() = fresh.auditResourceReferences("local", "local", hash, Long.MAX_VALUE)
                val before = audit()
                assertTrue(before.manifestsVerified)
                assertEquals(384, before.manifestRows)
                assertEquals(ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION, before.decision)
                other.executeUpdate("DELETE FROM resource_manifest WHERE document_id='pdf-127' AND revision=0", emptyList())
                assertFalse(audit().manifestsVerified)
                assertEquals(1L, scalar(other, "SELECT COUNT(*) FROM resource WHERE state='promoted'"))
            } finally {
                other.close()
            }
        }
    }

    @Test
    fun pdfAtomicImportRetryAndColdRead() {
        var fail = true
        withCoordinator(faultHook = { if (fail && it == SavePhase.BEFORE_COMMIT) error("cut") }) { file, conn, db ->
            db.openAndInitialize()
            db.ensureWorkspace("local")
            val hash = sha256Hex("source".encodeToByteArray())
            val meta = PdfMetadata("doc", "中文\nPDF", hash, 6, 2, 100)
            val actual = PdfInspection(hash, 6, 2)
            val validate = PdfAnnotationValidator { m, json ->
                require(Json.parseToJsonElement(json).jsonObject.getValue("id").jsonPrimitive.content == m.id)
            }
            val initial = PdfCheckpoint(meta, """{"id":"doc"}""")
            val legacy = "old".encodeToByteArray()
            fun migrate() = db.savePdf("local", -1, initial, actual, validate, legacy)
            assertFailsWith<IllegalStateException> { migrate() }
            for (table in listOf("resource", "resource_manifest", "document", "operation", "legacy_source_archive", "checkpoint_segment")) {
                assertEquals(0L, scalar(conn, "SELECT count(*) FROM $table"))
            }
            fail = false
            assertEquals(0L, migrate().revision)
            assertTrue(migrate().replayed)
            assertEquals(1L, scalar(conn, "SELECT count(*) FROM operation WHERE kind='import_pdf'"))
            assertEquals(1L, scalar(conn, "SELECT count(*) FROM legacy_source_archive WHERE source_kind='pdf_json'"))
            assertTrue(db.listDocuments("local", kind = DocumentKind.PAGED).isEmpty())
            val edited = initial.copy(annotations = """{"id":"doc","ink":1}""")
            fun save() = db.savePdf("local", 0, edited, actual, validate)
            fail = true
            assertFailsWith<IllegalStateException> { save() }
            assertEquals(initial, db.loadPdf("local", "doc", actual, validate)?.checkpoint)
            fail = false
            assertEquals(1L, save().revision)
            assertTrue(save().replayed)
            assertFailsWith<IllegalArgumentException> { migrate() }
            for (bad in listOf(actual.copy(pages = 1), actual.copy(bytes = 5), actual.copy(sha256 = "0".repeat(64)))) {
                assertFailsWith<IllegalArgumentException> { db.savePdf("local", 1, edited, bad, validate) }
            }
            assertFailsWith<IllegalArgumentException> {
                db.savePdf("local", 1, edited.copy(annotations = """{"id":"foreign"}"""), actual, validate)
            }
            val other = PythonSqliteConnection(file, json)
            try {
                val reopened = UnifiedStoreCoordinator(other, sha256, StorageClock { 200 })
                reopened.openAndInitialize()
                assertEquals(StoredPdf(edited, 1), reopened.loadPdf("local", "doc", actual, validate))
                assertContentEquals(initial.encode(), reopened.loadBackup("local", "doc", BackupOrigin.APP)?.bodyBytes)
                assertEquals(2L, scalar(other, "SELECT count(*) FROM operation"))
                other.executeUpdate("UPDATE resource SET state='retiring'", emptyList())
                assertFailsWith<UnifiedStorageException> { save() }
                assertFailsWith<UnifiedStorageException> { reopened.loadPdf("local", "doc", actual, validate) }
            } finally {
                other.close()
            }
        }
    }

    @Test
    fun schemaInitializationCreates13TablesAndEnforcesWalFullFk() = withCoordinator { _, conn, store ->
        store.openAndInitialize()
        assertEquals(UnifiedStorageSchema.SCHEMA_VERSION, conn.userVersion())

        val tables = mutableSetOf<String>()
        conn.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
            while (rs.next()) tables.add(rs.row.getString(0))
        }
        assertTrue(tables.containsAll(UnifiedStorageSchema.Tables.ALL))
        assertEquals(13, UnifiedStorageSchema.Tables.ALL.size)

        val journal = conn.query("PRAGMA journal_mode").use { rs -> assertTrue(rs.next()); rs.row.getString(0) }
        assertEquals("wal", journal.lowercase())
        val sync = conn.query("PRAGMA synchronous").use { rs -> assertTrue(rs.next()); rs.row.getLong(0) }
        assertEquals(2L, sync) // FULL
        val fk = conn.query("PRAGMA foreign_keys").use { rs -> assertTrue(rs.next()); rs.row.getLong(0) }
        assertEquals(1L, fk)
    }

    @Test
    fun unsupportedSchemaVersionRefusesOpenWithoutWiping() = withCoordinator { dbFile, conn, store ->
        conn.exec("CREATE TABLE sentinel (k TEXT PRIMARY KEY)")
        conn.exec("INSERT INTO sentinel VALUES ('keep')")
        conn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION + 1)
        val rawBefore = dbFile.readBytes()

        val err = assertFailsWith<UnifiedStorageException> { store.openAndInitialize() }
        assertEquals(StorageFailure.UNSUPPORTED_SCHEMA, err.failure)
        assertContentEquals(rawBefore, dbFile.readBytes())
        val count = conn.query("SELECT COUNT(*) FROM sentinel").use { rs -> assertTrue(rs.next()); rs.row.getLong(0) }
        assertEquals(1L, count)
    }

    @Test
    fun missingTableTriggersRepairRequired() {
        withCoordinator { _, conn, store ->
            conn.configurePragmas()
            for (ddl in UnifiedStorageSchema.DDL_STATEMENTS) {
                if (!ddl.contains("CREATE TABLE backup_segment")) conn.exec(ddl)
            }
            conn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION)

            val err = assertFailsWith<UnifiedStorageException> { store.openAndInitialize() }
            assertEquals(StorageFailure.REPAIR_REQUIRED, err.failure)
        }
        withCoordinator { _, conn, store ->
            conn.configurePragmas()
            for (ddl in UnifiedStorageSchema.V1_DDL_STATEMENTS) {
                conn.exec(ddl)
            }
            conn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION)

            val err = assertFailsWith<UnifiedStorageException> { store.openAndInitialize() }
            assertEquals(StorageFailure.REPAIR_REQUIRED, err.failure)
        }
    }

    private fun seedPureV1Database(conn: PythonSqliteConnection, pdfHash: String) {
        conn.configurePragmas()
        for (ddl in UnifiedStorageSchema.V1_DDL_STATEMENTS) {
            conn.exec(ddl)
        }
        conn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION_V1)
        conn.exec("INSERT INTO workspace VALUES ('local', 'local', NULL, 100)")
        val v0 = makeBytes(512, 10)
        val v1 = makeBytes(512, 11)
        val v0Desc = StorageDescriptor(v0.size.toLong(), sha256Hex(v0)).encode()
        val v1Desc = StorageDescriptor(v1.size.toLong(), sha256Hex(v1)).encode()
        val emptyManifest = UnifiedStorageSchema.EMPTY_SHA256_HEX
        conn.executeUpdate(
            "INSERT INTO document VALUES ('note-v1', 'local', NULL, 'paged', 'Title V1', 1, 1, ?, ?, 'app', 100, 110, NULL, 0)",
            listOf(SqlValue.Blob(v1Desc), SqlValue.Text(emptyManifest))
        )
        conn.executeUpdate("INSERT INTO checkpoint_segment VALUES ('note-v1', 0, ?)", listOf(SqlValue.Blob(v1)))
        conn.executeUpdate(
            "INSERT INTO document_backup VALUES ('note-v1', 'local', 'Title V0', 0, 100, ?, ?, 110, 'app')",
            listOf(SqlValue.Blob(v0Desc), SqlValue.Text(emptyManifest))
        )
        conn.executeUpdate("INSERT INTO backup_segment VALUES ('note-v1', 'app', 0, ?)", listOf(SqlValue.Blob(v0)))
        conn.executeUpdate(
            "INSERT INTO operation VALUES ('op-v1-0', 'local', 'note-v1', -1, 0, ?, ?, 'save', 'committed', '{}', 100)",
            listOf(SqlValue.Text(sha256Hex(v0)), SqlValue.Text(emptyManifest))
        )
        conn.executeUpdate(
            "INSERT INTO operation VALUES ('op-v1-1', 'local', 'note-v1', 0, 1, ?, ?, 'save', 'committed', '{}', 110)",
            listOf(SqlValue.Text(sha256Hex(v1)), SqlValue.Text(emptyManifest))
        )

        val pdfBody = "pdf-v1-checkpoint".encodeToByteArray()
        val pdfDesc = StorageDescriptor(pdfBody.size.toLong(), sha256Hex(pdfBody)).encode()
        val manifestDigest = sha256Hex("0|pdf_source|6|$pdfHash\n".encodeToByteArray())
        conn.executeUpdate(
            "INSERT INTO resource VALUES ('local', ?, 6, 'application/pdf', 'promoted', 100, 100)",
            listOf(SqlValue.Text(pdfHash))
        )
        conn.executeUpdate(
            "INSERT INTO document VALUES ('pdf-v1', 'local', NULL, 'pdf', 'PDF V1', 0, 1, ?, ?, 'pdf_import', 100, 100, NULL, 0)",
            listOf(SqlValue.Blob(pdfDesc), SqlValue.Text(manifestDigest))
        )
        conn.executeUpdate("INSERT INTO checkpoint_segment VALUES ('pdf-v1', 0, ?)", listOf(SqlValue.Blob(pdfBody)))
        conn.executeUpdate(
            "INSERT INTO resource_manifest VALUES ('pdf-v1', 0, 0, 'local', ?, 6, 'pdf_source')",
            listOf(SqlValue.Text(pdfHash))
        )
        conn.executeUpdate(
            "INSERT INTO operation VALUES ('op-pdf-0', 'local', 'pdf-v1', -1, 0, ?, ?, 'import_pdf', 'committed', '{}', 100)",
            listOf(SqlValue.Text(sha256Hex(pdfBody)), SqlValue.Text(manifestDigest))
        )
    }

    @Test
    fun v1DatabaseUpgradesAtomicallyToV2PreservingBothGenerations() = withCoordinator { dbFile, conn, store ->
        val pdfHash = sha256Hex("source".encodeToByteArray())
        seedPureV1Database(conn, pdfHash)
        assertEquals(1, conn.userVersion())

        store.openAndInitialize()
        assertEquals(UnifiedStorageSchema.SCHEMA_VERSION, conn.userVersion())
        val tables = mutableSetOf<String>()
        conn.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
            while (rs.next()) tables.add(rs.row.getString(0))
        }
        assertTrue(tables.containsAll(UnifiedStorageSchema.Tables.ALL))
        assertEquals(3L, scalar(conn, "SELECT COUNT(*) FROM operation"))
        assertEquals(1L, scalar(conn, "SELECT COUNT(*) FROM resource_manifest"))
        assertContentEquals(makeBytes(512, 11), store.loadDocument("local", "note-v1")?.bodyBytes)
        assertContentEquals(makeBytes(512, 10), store.loadBackup("local", "note-v1", BackupOrigin.APP)?.bodyBytes)
        assertEquals(1L, store.loadDocument("local", "note-v1")?.summary?.revision)
        assertEquals(110L, store.loadDocument("local", "note-v1")?.summary?.modifiedAt)
        val audit = store.auditResourceReferences("local", "local", pdfHash, Long.MAX_VALUE)
        assertTrue(audit.manifestsVerified)
        assertEquals(1, audit.manifestRows)
        assertEquals(ReadingPositionReadResult.Missing, store.loadReadingPosition("local", "note-v1"))

        val other = PythonSqliteConnection(dbFile, json)
        try {
            val reopened = UnifiedStoreCoordinator(other, sha256, StorageClock { 200 })
            reopened.openAndInitialize()
            assertEquals(2, other.userVersion())
            assertContentEquals(makeBytes(512, 11), reopened.loadDocument("local", "note-v1")?.bodyBytes)
            assertContentEquals(makeBytes(512, 10), reopened.loadBackup("local", "note-v1", BackupOrigin.APP)?.bodyBytes)
        } finally {
            other.close()
        }
    }

    @Test
    fun failedV1ToV2UpgradeRollsBackAtomicallyAndRetriesCleanly() {
        var failUpgrade = true
        withCoordinator(faultHook = { if (failUpgrade && it == SavePhase.BEFORE_UPGRADE_COMMIT) error("upgrade cut") }) { _, conn, store ->
            val pdfHash = sha256Hex("source".encodeToByteArray())
            seedPureV1Database(conn, pdfHash)

            assertFailsWith<IllegalStateException> { store.openAndInitialize() }
            assertEquals(UnifiedStorageSchema.SCHEMA_VERSION_V1, conn.userVersion())
            assertEquals(
                0L,
                scalar(conn, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'reading_position'")
            )
            assertEquals(3L, scalar(conn, "SELECT COUNT(*) FROM operation"))

            failUpgrade = false
            store.openAndInitialize()
            assertEquals(UnifiedStorageSchema.SCHEMA_VERSION, conn.userVersion())
            assertEquals(
                1L,
                scalar(conn, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'reading_position'")
            )
            assertContentEquals(makeBytes(512, 11), store.loadDocument("local", "note-v1")?.bodyBytes)
            assertContentEquals(makeBytes(512, 10), store.loadBackup("local", "note-v1", BackupOrigin.APP)?.bodyBytes)
        }
    }

    @Test
    fun incompleteOrPollutedV1DatabaseRefusesUpgrade() {
        withCoordinator { _, conn, store ->
            conn.configurePragmas()
            for (ddl in UnifiedStorageSchema.V1_DDL_STATEMENTS) {
                if (!ddl.contains("CREATE TABLE backup_segment")) conn.exec(ddl)
            }
            conn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION_V1)
            val err = assertFailsWith<UnifiedStorageException> { store.openAndInitialize() }
            assertEquals(StorageFailure.REPAIR_REQUIRED, err.failure)
            assertEquals(UnifiedStorageSchema.SCHEMA_VERSION_V1, conn.userVersion())
        }
        withCoordinator { _, conn, store ->
            conn.configurePragmas()
            for (ddl in UnifiedStorageSchema.DDL_STATEMENTS) {
                conn.exec(ddl)
            }
            conn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION_V1)
            val err = assertFailsWith<UnifiedStorageException> { store.openAndInitialize() }
            assertEquals(StorageFailure.REPAIR_REQUIRED, err.failure)
            assertEquals(UnifiedStorageSchema.SCHEMA_VERSION_V1, conn.userVersion())
        }
    }

    @Test
    fun readingPositionMonotonicWriteReplayFaultRollbackAndCorruptFailClosed() {
        var now = 1_000L
        var failPos = false
        withCoordinator(
            faultHook = { if (failPos && it == SavePhase.BEFORE_POSITION_COMMIT) error("position cut") },
            clock = { now }
        ) { dbFile, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")
            val v0 = makeBytes(512, 20)
            val v1 = makeBytes(512, 21)
            store.saveDocument(SaveDocumentRequest("op-0", "local", "doc-pos", title = "Doc", expectedRevision = -1, targetRevision = 0, bodyBytes = v0))
            store.saveDocument(SaveDocumentRequest("op-1", "local", "doc-pos", title = "Doc", expectedRevision = 0, targetRevision = 1, bodyBytes = v1))
            val opsBefore = scalar(conn, "SELECT COUNT(*) FROM operation")
            val tasksBefore = scalar(conn, "SELECT COUNT(*) FROM storage_task")
            val headBefore = store.loadDocument("local", "doc-pos")!!
            val backupBefore = store.loadBackup("local", "doc-pos", BackupOrigin.APP)!!

            val pageA = PageDescriptor(PageId("a"), LayerId("la"), 1000.0, 1400.0)
            val pageB = PageDescriptor(PageId("b"), LayerId("lb"), 1000.0, 1400.0)
            val note = PagedPreviewNotebook(DocumentRoot.compose("Doc", SceneSnapshot.empty(SceneId("doc-pos")), listOf(pageA, pageB)), "s1")
            val view = PreviewViewport().apply { resize(1000.0, 1400.0) }

            assertEquals(ReadingPositionReadResult.Missing, store.loadReadingPosition("local", "doc-pos"))

            val rec1 = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = null))
            assertTrue(note.selectPage(pageB.id))
            view.gesture(500.0, 700.0, 200.0, 400.0, 2.5)
            val rec2 = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = rec1))
            view.gesture(500.0, 700.0, 300.0, 300.0, 3.0)
            val rec3 = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = rec2))
            val rec2Alt = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = rec1))
            val foreignDocNote = PagedPreviewNotebook(DocumentRoot.compose("Other", SceneSnapshot.empty(SceneId("doc-other")), listOf(pageA)), "s2")
            val foreignRec = assertNotNull(PreviewReadingPosition.capture("local", foreignDocNote, PreviewViewport().apply { resize(1000.0, 1400.0) }, previous = null))

            // Initial write rejects seq=2, invalid string, and foreign document record.
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE, null),
                store.saveReadingPosition("local", "doc-pos", rec2)
            )
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE, null),
                store.saveReadingPosition("local", "doc-pos", "not-a-record")
            )
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE, null),
                store.saveReadingPosition("local", "doc-pos", foreignRec)
            )
            assertEquals(ReadingPositionReadResult.Missing, store.loadReadingPosition("local", "doc-pos"))

            // First valid write + idempotent replay preserving updated_at.
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.SAVED, rec1),
                store.saveReadingPosition("local", "doc-pos", rec1)
            )
            now = 2_000L
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REPLAYED, rec1),
                store.saveReadingPosition("local", "doc-pos", rec1)
            )
            assertEquals(
                1_000L,
                scalar(conn, "SELECT updated_at FROM reading_position WHERE workspace_id='local' AND document_id='doc-pos'")
            )

            // Fault before commit rolls back cleanly and keeps seq=1.
            failPos = true
            assertFailsWith<IllegalStateException> { store.saveReadingPosition("local", "doc-pos", rec2) }
            assertEquals(ReadingPositionReadResult.Valid(rec1), store.loadReadingPosition("local", "doc-pos"))
            failPos = false

            // Advance to seq=2, then reject skip/stale/same-seq-different-payload.
            now = 3_000L
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.SAVED, rec2),
                store.saveReadingPosition("local", "doc-pos", rec2)
            )
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE, rec2),
                store.saveReadingPosition("local", "doc-pos", rec1)
            )
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE, rec2),
                store.saveReadingPosition("local", "doc-pos", rec2Alt)
            )
            val rec4 = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = rec3))
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE, rec2),
                store.saveReadingPosition("local", "doc-pos", rec4)
            )

            // Verify fresh connection sees seq=2 and document generations/ops/tasks are untouched.
            val other = PythonSqliteConnection(dbFile, json)
            try {
                val reopened = UnifiedStoreCoordinator(other, sha256, StorageClock { 4_000L })
                reopened.openAndInitialize()
                assertEquals(ReadingPositionReadResult.Valid(rec2), reopened.loadReadingPosition("local", "doc-pos"))
                val headAfter = reopened.loadDocument("local", "doc-pos")!!
                val backupAfter = reopened.loadBackup("local", "doc-pos", BackupOrigin.APP)!!
                assertEquals(headBefore.summary.revision, headAfter.summary.revision)
                assertEquals(headBefore.summary.modifiedAt, headAfter.summary.modifiedAt)
                assertEquals(headBefore.descriptor, headAfter.descriptor)
                assertContentEquals(headBefore.bodyBytes, headAfter.bodyBytes)
                assertEquals(backupBefore.descriptor, backupAfter.descriptor)
                assertContentEquals(backupBefore.bodyBytes, backupAfter.bodyBytes)
                assertEquals(opsBefore, scalar(other, "SELECT COUNT(*) FROM operation"))
                assertEquals(tasksBefore, scalar(other, "SELECT COUNT(*) FROM storage_task"))

                // Tamper row: strict fail-closed read & write, never silently overwritten, document still opens/saves.
                other.executeUpdate(
                    "UPDATE reading_position SET record_text = 'corrupt-value' WHERE workspace_id='local' AND document_id='doc-pos'",
                    emptyList()
                )
                assertEquals(ReadingPositionReadResult.Corrupt, reopened.loadReadingPosition("local", "doc-pos"))
                assertEquals(
                    ReadingPositionWriteResult(ReadingPositionWriteOutcome.REJECTED_CORRUPT_EXISTING, null),
                    reopened.saveReadingPosition("local", "doc-pos", rec3)
                )
                val persistedCorrupt = other.query(
                    "SELECT record_text FROM reading_position WHERE workspace_id='local' AND document_id='doc-pos'"
                ).use { rs -> assertTrue(rs.next()); rs.row.getString(0) }
                assertEquals("corrupt-value", persistedCorrupt)

                // Document read/save remain unaffected.
                assertContentEquals(v1, reopened.loadDocument("local", "doc-pos")?.bodyBytes)
                val v2 = makeBytes(512, 22)
                reopened.saveDocument(
                    SaveDocumentRequest("op-2", "local", "doc-pos", title = "Doc", expectedRevision = 1, targetRevision = 2, bodyBytes = v2)
                )
                assertContentEquals(v2, reopened.loadDocument("local", "doc-pos")?.bodyBytes)
            } finally {
                other.close()
            }
        }
    }

    @Test
    fun folderLifecycleDepthCyclesCorruptGraphAndAtomicRollback() {
        var injectCommitFault = false
        var now = 1_000L
        withCoordinator(
            faultHook = { phase ->
                if (injectCommitFault && phase == SavePhase.BEFORE_COMMIT) {
                    error("injected folder commit fault")
                }
            },
            clock = { now }
        ) { dbFile, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")
            store.ensureWorkspace("other")

            // Create 5-level chain; level 6 must be rejected with DEPTH_LIMIT and zero writes.
            val f1 = (store.createFolder("local", "f1", "  工作  ") as FolderMutationResult.Committed).folder
            assertEquals("  工作  ", f1.name)
            assertEquals(1, f1.depth)
            val f2 = (store.createFolder("local", "f2", "项目", "f1") as FolderMutationResult.Committed).folder
            val f3 = (store.createFolder("local", "f3", "2026", "f2") as FolderMutationResult.Committed).folder
            val f4 = (store.createFolder("local", "f4", "Q4", "f3") as FolderMutationResult.Committed).folder
            val f5 = (store.createFolder("local", "f5", "归档", "f4") as FolderMutationResult.Committed).folder
            assertEquals(5, f5.depth)
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.DEPTH_LIMIT),
                store.createFolder("local", "f6", "超深", "f5")
            )
            assertEquals(5L, scalar(conn, "SELECT COUNT(*) FROM folder"))

            // Invalid name, duplicate ID (same & other workspace), cross-workspace parent.
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_NAME),
                store.createFolder("local", "f-bad", "   ")
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_NAME),
                store.createFolder("local", "f-bad2", "bad\uD800name")
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.ID_EXISTS),
                store.createFolder("other", "f1", "冲突")
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH),
                store.createFolder("other", "f-other", "异空间子目录", "f1")
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_ID),
                store.createFolder("local", "bad\uD800id", "非法ID")
            )

            // Rename: valid, invalid, idempotent same-name no-op.
            now = 2_000L
            val renamed = (store.renameFolder("local", "f2", "  项目A  ") as FolderMutationResult.Committed).folder
            assertEquals("  项目A  ", renamed.name)
            assertEquals(2_000L, renamed.modifiedAt)
            now = 3_000L
            val renamedNoOp = (store.renameFolder("local", "f2", "  项目A  ") as FolderMutationResult.Committed).folder
            assertEquals(2_000L, renamedNoOp.modifiedAt)
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.INVALID_NAME),
                store.renameFolder("local", "f2", "")
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.WORKSPACE_MISMATCH),
                store.renameFolder("other", "f2", "越权改名")
            )

            // Subtree move cycle & depth overflow rejection.
            val target = (store.createFolder("local", "t1", "目标根") as FolderMutationResult.Committed).folder
            val target2 = (store.createFolder("local", "t2", "目标子", target.id) as FolderMutationResult.Committed).folder
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.CYCLE),
                store.moveFolder("local", "f1", "f1")
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.CYCLE),
                store.moveFolder("local", "f1", "f5")
            )
            // Moving f2 (height 4: f2->f3->f4->f5) under t2 (depth 2) would put f5 at depth 6.
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.DEPTH_LIMIT),
                store.moveFolder("local", "f2", target2.id)
            )
            assertEquals("f1", store.listFolders("local").first { it.id == "f2" }.parentId)
            assertEquals(5, store.listFolders("local").first { it.id == "f5" }.depth)

            // Fault injection on subtree move must roll back parent_id and all descendant depths atomically.
            now = 4_000L
            injectCommitFault = true
            assertFailsWith<IllegalStateException> {
                store.moveFolder("local", "f2", target.id)
            }
            injectCommitFault = false
            assertEquals("f1", store.listFolders("local").first { it.id == "f2" }.parentId)
            assertEquals(2, store.listFolders("local").first { it.id == "f2" }.depth)
            assertEquals(5, store.listFolders("local").first { it.id == "f5" }.depth)

            // Valid subtree move to root resets depths across all descendants.
            val movedRoot = (store.moveFolder("local", "f2", null) as FolderMutationResult.Committed).folder
            assertNull(movedRoot.parentId)
            assertEquals(1, movedRoot.depth)
            val afterMove = store.listFolders("local").associateBy { it.id }
            assertEquals(1, afterMove.getValue("f2").depth)
            assertEquals(2, afterMove.getValue("f3").depth)
            assertEquals(3, afterMove.getValue("f4").depth)
            assertEquals(4, afterMove.getValue("f5").depth)

            // Move f2 under t1 (depth 1) -> f2=2, f3=3, f4=4, f5=5.
            val movedUnderT1 = (store.moveFolder("local", "f2", target.id) as FolderMutationResult.Committed).folder
            assertEquals(target.id, movedUnderT1.parentId)
            assertEquals(2, movedUnderT1.depth)
            assertEquals(5, store.listFolders("local").first { it.id == "f5" }.depth)

            // Filter queries.
            assertEquals(listOf("f1", "t1"), store.listFolders("local", FolderFilter.RootOnly).map { it.id })
            assertEquals(listOf("f2", "t2"), store.listFolders("local", FolderFilter.InFolder("t1")).map { it.id })

            // Non-empty folder deletion refusal: child folder, active document, AND trashed document.
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.NOT_EMPTY),
                store.deleteEmptyFolder("local", "f4")
            )
            store.saveDocument(
                SaveDocumentRequest("op-f5-doc", "local", "doc-in-f5", folderId = "f5", title = "Doc", expectedRevision = -1, targetRevision = 0, bodyBytes = makeBytes(64, 1))
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.NOT_EMPTY),
                store.deleteEmptyFolder("local", "f5")
            )
            store.setTrashed("op-trash-f5-doc", "local", "doc-in-f5", trashed = true)
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.NOT_EMPTY),
                store.deleteEmptyFolder("local", "f5")
            )
            // After restoring and moving doc to root, deleting empty folder succeeds.
            store.setTrashed("op-restore-f5-doc", "local", "doc-in-f5", trashed = false)
            assertTrue(store.moveDocumentToFolder("local", "doc-in-f5", null) is DocumentMetadataMutationResult.Committed)
            assertEquals(FolderMutationResult.Deleted("f5"), store.deleteEmptyFolder("local", "f5"))
            assertEquals(FolderMutationResult.Deleted("f1"), store.deleteEmptyFolder("local", "f1"))
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.NOT_FOUND),
                store.deleteEmptyFolder("local", "f5")
            )

            // Corrupt depth injected directly: operations fail closed with CORRUPT_GRAPH without changing rows.
            conn.executeUpdate("UPDATE folder SET depth = 3 WHERE id = 'f4'", emptyList())
            val corruptConn = PythonSqliteConnection(dbFile, json)
            try {
                val reopened = UnifiedStoreCoordinator(corruptConn, sha256, StorageClock { 5_000L })
                reopened.openAndInitialize()
                assertEquals(
                    FolderMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH),
                    reopened.createFolder("local", "f-new", "新目录")
                )
                assertEquals(
                    FolderMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH),
                    reopened.renameFolder("local", "f4", "改名")
                )
                assertEquals(
                    FolderMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH),
                    reopened.moveFolder("local", "f4", null)
                )
                assertEquals(
                    DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH),
                    reopened.moveDocumentToFolder("local", "doc-in-f5", "f4")
                )
                assertEquals(3L, scalar(corruptConn, "SELECT depth FROM folder WHERE id = 'f4'"))
            } finally {
                corruptConn.close()
            }

            // Broken parent_id (pointing to trashed folder) also fails closed with CORRUPT_GRAPH.
            conn.executeUpdate("UPDATE folder SET depth = 4 WHERE id = 'f4'", emptyList())
            conn.executeUpdate("UPDATE folder SET deleted_at = 100 WHERE id = 'f3'", emptyList())
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH),
                store.createFolder("local", "f-after-trashed-parent", "断链")
            )
            // Trashed parent cannot receive new children either when graph restored.
            conn.executeUpdate("UPDATE folder SET deleted_at = 100 WHERE id = 'f4'", emptyList())
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET),
                store.createFolder("local", "f-under-trashed", "回收父", "f3")
            )
            assertEquals(
                FolderMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET),
                store.renameFolder("local", "f3", "改回收目录")
            )
        }
    }

    @Test
    fun documentMoveFavoritePreservedAcrossSavesAndFiltersAndIsolatedFromGenerations() {
        var injectCommitFault = false
        var now = 10_000L
        withCoordinator(
            faultHook = { phase ->
                if (injectCommitFault && phase == SavePhase.BEFORE_COMMIT) {
                    error("injected metadata commit fault")
                }
            },
            clock = { now }
        ) { dbFile, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")
            store.ensureWorkspace("other")

            store.createFolder("local", "dir-a", "A")
            store.createFolder("local", "dir-b", "B")
            store.createFolder("other", "dir-other", "Other")

            // Creating a document pointing at missing or cross-workspace folder must fail.
            assertEquals(
                StorageFailure.RESOURCE_MISSING,
                assertFailsWith<UnifiedStorageException> {
                    store.saveDocument(
                        SaveDocumentRequest("op-bad-folder", "local", "doc-bad", folderId = "missing", title = "Bad", expectedRevision = -1, targetRevision = 0, bodyBytes = makeBytes(64, 1))
                    )
                }.failure
            )
            assertEquals(
                StorageFailure.OPERATION_CONFLICT,
                assertFailsWith<UnifiedStorageException> {
                    store.saveDocument(
                        SaveDocumentRequest("op-other-folder", "local", "doc-bad2", folderId = "dir-other", title = "Bad2", expectedRevision = -1, targetRevision = 0, bodyBytes = makeBytes(64, 1))
                    )
                }.failure
            )

            // Seed paged document with 2 generations and reading position.
            val v0 = makeBytes(128, 10)
            val v1 = makeBytes(256, 20)
            store.saveDocument(
                SaveDocumentRequest("op-d1-0", "local", "doc-1", title = "Beta", expectedRevision = -1, targetRevision = 0, bodyBytes = v0)
            )
            now = 11_000L
            store.saveDocument(
                SaveDocumentRequest("op-d1-1", "local", "doc-1", title = "Beta", expectedRevision = 0, targetRevision = 1, bodyBytes = v1)
            )
            val page = PageDescriptor(PageId("p1"), LayerId("l1"), 1000.0, 1400.0)
            val note = PagedPreviewNotebook(DocumentRoot.compose("Beta", SceneSnapshot.empty(SceneId("doc-1")), listOf(page)), "s1")
            val view = PreviewViewport().apply { resize(1000.0, 1400.0) }
            val pos1 = assertNotNull(PreviewReadingPosition.capture("local", note, view, previous = null))
            assertEquals(
                ReadingPositionWriteResult(ReadingPositionWriteOutcome.SAVED, pos1),
                store.saveReadingPosition("local", "doc-1", pos1)
            )

            // Seed PDF document.
            val pdfSha = sha256Hex("pdf-org-source".encodeToByteArray())
            val pdfSource = PdfInspection(pdfSha, 4, 2)
            val pdfValidator = PdfAnnotationValidator { m, text ->
                require(Json.parseToJsonElement(text).jsonObject.getValue("id").jsonPrimitive.content == m.id)
            }
            val pdfMeta = PdfMetadata("pdf-1", "Alpha", pdfSha, 4, 2, 11_000L)
            now = 11_000L
            store.savePdf("local", -1L, PdfCheckpoint(pdfMeta, """{"id":"pdf-1","rev":0}"""), pdfSource, pdfValidator)

            // Seed another paged doc with same title for deterministic tie-breaking.
            now = 11_000L
            store.saveDocument(
                SaveDocumentRequest("op-d2-0", "local", "doc-2", title = "Alpha", expectedRevision = -1, targetRevision = 0, bodyBytes = makeBytes(64, 30))
            )

            val docBefore = store.loadDocument("local", "doc-1")!!
            val backupBefore = store.loadBackup("local", "doc-1", BackupOrigin.APP)!!
            val opsBefore = scalar(conn, "SELECT COUNT(*) FROM operation")
            val tasksBefore = scalar(conn, "SELECT COUNT(*) FROM storage_task")

            // Move + favorite paged doc and PDF doc: must NOT touch revision, modified_at, descriptor, bytes, backup, ops, tasks, or reading_position.
            now = 50_000L
            val moved = (store.moveDocumentToFolder("local", "doc-1", "dir-a") as DocumentMetadataMutationResult.Committed).summary
            assertEquals("dir-a", moved.folderId)
            val favored = (store.setDocumentFavorite("local", "doc-1", true) as DocumentMetadataMutationResult.Committed).summary
            assertTrue(favored.favorite)
            assertEquals("dir-a", favored.folderId)

            assertTrue(store.moveDocumentToFolder("local", "pdf-1", "dir-a") is DocumentMetadataMutationResult.Committed)
            assertTrue(store.setDocumentFavorite("local", "pdf-1", true) is DocumentMetadataMutationResult.Committed)

            // Fault rollback on move and favorite.
            injectCommitFault = true
            assertFailsWith<IllegalStateException> {
                store.moveDocumentToFolder("local", "doc-1", "dir-b")
            }
            assertFailsWith<IllegalStateException> {
                store.setDocumentFavorite("local", "doc-1", false)
            }
            injectCommitFault = false

            val docAfter = store.loadDocument("local", "doc-1")!!
            val backupAfter = store.loadBackup("local", "doc-1", BackupOrigin.APP)!!
            assertEquals("dir-a", docAfter.summary.folderId)
            assertTrue(docAfter.summary.favorite)
            assertEquals(docBefore.summary.revision, docAfter.summary.revision)
            assertEquals(docBefore.summary.modifiedAt, docAfter.summary.modifiedAt)
            assertEquals(docBefore.descriptor, docAfter.descriptor)
            assertContentEquals(docBefore.bodyBytes, docAfter.bodyBytes)
            assertEquals(backupBefore.descriptor, backupAfter.descriptor)
            assertContentEquals(backupBefore.bodyBytes, backupAfter.bodyBytes)
            assertEquals(opsBefore, scalar(conn, "SELECT COUNT(*) FROM operation"))
            assertEquals(tasksBefore, scalar(conn, "SELECT COUNT(*) FROM storage_task"))
            assertEquals(ReadingPositionReadResult.Valid(pos1), store.loadReadingPosition("local", "doc-1"))

            // Subsequent content saves (paged & PDF) and restoreBackup MUST preserve folderId and favorite.
            now = 60_000L
            val v2 = makeBytes(300, 40)
            store.saveDocument(
                SaveDocumentRequest("op-d1-2", "local", "doc-1", title = "Beta v2", expectedRevision = 1, targetRevision = 2, bodyBytes = v2)
            )
            store.savePdf("local", 0L, PdfCheckpoint(pdfMeta, """{"id":"pdf-1","rev":1}"""), pdfSource, pdfValidator)

            val other = PythonSqliteConnection(dbFile, json)
            try {
                val reopened = UnifiedStoreCoordinator(other, sha256, StorageClock { 70_000L })
                reopened.openAndInitialize()
                val d1 = reopened.loadDocument("local", "doc-1")!!
                assertEquals("dir-a", d1.summary.folderId)
                assertTrue(d1.summary.favorite)
                assertEquals(2L, d1.summary.revision)
                assertContentEquals(v2, d1.bodyBytes)

                val p1 = reopened.loadDocument("local", "pdf-1")!!
                assertEquals("dir-a", p1.summary.folderId)
                assertTrue(p1.summary.favorite)
                assertEquals(1L, p1.summary.revision)

                // restoreBackup keeps folderId and favorite intact.
                reopened.restoreBackup("op-restore-d1", "local", "doc-1", expectedRevision = 2, backupOrigin = BackupOrigin.APP)
                val d1Restored = reopened.loadDocument("local", "doc-1")!!
                assertEquals("dir-a", d1Restored.summary.folderId)
                assertTrue(d1Restored.summary.favorite)
                assertContentEquals(v1, d1Restored.bodyBytes)

                // Filtering and deterministic sorting (tie-breaking by id ASC).
                assertEquals(listOf("doc-2"), reopened.listDocuments("local", folderFilter = FolderFilter.RootOnly).map { it.id })
                assertEquals(
                    listOf("doc-1", "pdf-1"),
                    reopened.listDocuments("local", folderFilter = FolderFilter.InFolder("dir-a"), sort = LibraryDocumentSort.UPDATED_DESC).map { it.id }
                )
                assertEquals(
                    listOf("pdf-1", "doc-1"),
                    reopened.listDocuments("local", favoritesOnly = true, sort = LibraryDocumentSort.TITLE_ASC).map { it.id }
                )
                assertEquals(
                    listOf("doc-2", "pdf-1", "doc-1"),
                    reopened.listDocuments("local", sort = LibraryDocumentSort.TITLE_ASC).map { it.id }
                )

                // Trashed docs reject move/favorite; restore from trash retains folderId and favorite.
                reopened.setTrashed("op-trash-d1", "local", "doc-1", trashed = true)
                assertEquals(
                    DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET),
                    reopened.moveDocumentToFolder("local", "doc-1", "dir-b")
                )
                assertEquals(
                    DocumentMetadataMutationResult.Rejected(LibraryOrgFailure.TRASHED_TARGET),
                    reopened.setDocumentFavorite("local", "doc-1", false)
                )
                reopened.setTrashed("op-untrash-d1", "local", "doc-1", trashed = false)
                val d1AfterUntrash = reopened.loadDocument("local", "doc-1")!!.summary
                assertEquals("dir-a", d1AfterUntrash.folderId)
                assertTrue(d1AfterUntrash.favorite)

                // Move back to root and unfavorite.
                assertTrue(reopened.moveDocumentToFolder("local", "doc-1", null) is DocumentMetadataMutationResult.Committed)
                assertTrue(reopened.setDocumentFavorite("local", "doc-1", false) is DocumentMetadataMutationResult.Committed)
                val d1Root = reopened.loadDocument("local", "doc-1")!!.summary
                assertNull(d1Root.folderId)
                assertFalse(d1Root.favorite)
            } finally {
                other.close()
            }
        }
    }

    @Test
    fun segmentedRoundTripCoversExactBoundariesAndMultiSegment() = withCoordinator { _, conn, store ->
        store.openAndInitialize()
        store.ensureWorkspace("local")

        val sizes = listOf(1, UnifiedStorageSchema.CHUNK_BYTES, UnifiedStorageSchema.CHUNK_BYTES + 1, 600_000)
        sizes.forEachIndexed { idx, size ->
            val id = "doc-$size"
            val payload = makeBytes(size, idx + 1)
            val receipt = store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-$id",
                    workspaceId = "local",
                    documentId = id,
                    title = "Size $size",
                    expectedRevision = -1L,
                    targetRevision = 0L,
                    bodyBytes = payload
                )
            )
            assertFalse(receipt.replayed)
            assertEquals(StorageDurability.DURABLE_COMMITTED, receipt.durability)

            val loaded = assertNotNull(store.loadDocument("local", id))
            assertContentEquals(payload, loaded.bodyBytes)
            assertEquals(size.toLong(), loaded.descriptor.bodySizeBytes)
            assertEquals(sha256Hex(payload), loaded.descriptor.sha256Hex)

            val segmentCount = conn.query(
                "SELECT COUNT(*) FROM checkpoint_segment WHERE document_id = ?",
                listOf(SqlValue.Text(id))
            ).use { rs -> assertTrue(rs.next()); rs.row.getLong(0) }
            assertEquals(loaded.descriptor.segmentCount().toLong(), segmentCount)
        }
    }

    @Test
    fun faultInjectionMidTransactionRollsBackCompletely() {
        val phases = listOf(
            SavePhase.FIRST_SEGMENT,
            SavePhase.BEFORE_MANIFEST,
            SavePhase.BEFORE_OPERATION,
            SavePhase.BEFORE_COMMIT
        )
        for (targetPhase in phases) {
            var armed = false
            withCoordinator(faultHook = { phase ->
                if (armed && phase == targetPhase) throw RuntimeException("injected:$phase")
            }) { _, conn, store ->
                store.openAndInitialize()
                store.ensureWorkspace("local")

                // Initial insert rollback leaves zero visible rows across all tables.
                armed = true
                assertFailsWith<RuntimeException> {
                    store.saveDocument(
                        SaveDocumentRequest(
                            opId = "op-fail-init-$targetPhase",
                            workspaceId = "local",
                            documentId = "doc-init",
                            title = "Fail Init",
                            expectedRevision = -1L,
                            targetRevision = 0L,
                            bodyBytes = makeBytes(UnifiedStorageSchema.CHUNK_BYTES + 123, 1)
                        )
                    )
                }
                armed = false
                assertNull(store.loadDocument("local", "doc-init"))
                assertEquals(0L, scalar(conn, "SELECT COUNT(*) FROM checkpoint_segment"))
                assertEquals(0L, scalar(conn, "SELECT COUNT(*) FROM operation"))

                // Update rollback preserves the previously committed revision and backup absence.
                val v0 = makeBytes(512, 2)
                store.saveDocument(
                    SaveDocumentRequest(
                        opId = "op-v0",
                        workspaceId = "local",
                        documentId = "doc-upd",
                        title = "V0",
                        expectedRevision = -1L,
                        targetRevision = 0L,
                        bodyBytes = v0
                    )
                )
                armed = true
                assertFailsWith<RuntimeException> {
                    store.saveDocument(
                        SaveDocumentRequest(
                            opId = "op-v1-fail",
                            workspaceId = "local",
                            documentId = "doc-upd",
                            title = "V1",
                            expectedRevision = 0L,
                            targetRevision = 1L,
                            bodyBytes = makeBytes(UnifiedStorageSchema.CHUNK_BYTES + 50, 3)
                        )
                    )
                }
                armed = false
                val loaded = assertNotNull(store.loadDocument("local", "doc-upd"))
                assertEquals(0L, loaded.summary.revision)
                assertContentEquals(v0, loaded.bodyBytes)
                assertNull(store.loadBackup("local", "doc-upd", BackupOrigin.APP))
            }
        }
    }

    @Test
    fun operationIdempotencyConflictAndSegmentCorruptionDetection() = withCoordinator { _, conn, store ->
        store.openAndInitialize()
        store.ensureWorkspace("local")

        val body1 = makeBytes(1024, 5)
        val req1 = SaveDocumentRequest(
            opId = "op-1",
            workspaceId = "local",
            documentId = "doc-1",
            title = "One",
            expectedRevision = -1L,
            targetRevision = 0L,
            bodyBytes = body1
        )
        val first = store.saveDocument(req1)
        assertFalse(first.replayed)

        val replay = store.saveDocument(req1)
        assertTrue(replay.replayed)
        assertEquals(first.bodyDigestHex, replay.bodyDigestHex)
        assertEquals(1L, scalar(conn, "SELECT COUNT(*) FROM operation"))

        val bodyConflict = assertFailsWith<UnifiedStorageException> {
            store.saveDocument(req1.copy(bodyBytes = makeBytes(1024, 6)))
        }
        assertEquals(StorageFailure.OPERATION_CONFLICT, bodyConflict.failure)

        val revConflict = assertFailsWith<UnifiedStorageException> {
            store.saveDocument(req1.copy(expectedRevision = 0L, targetRevision = 1L))
        }
        assertEquals(StorageFailure.OPERATION_CONFLICT, revConflict.failure)

        // Equal-length byte corruption triggers REPAIR_REQUIRED on both read and replay.
        val corrupted = body1.copyOf().also { it[10] = (it[10].toInt() xor 0x01).toByte() }
        conn.executeUpdate(
            "UPDATE checkpoint_segment SET payload = ? WHERE document_id = 'doc-1' AND ordinal = 0",
            listOf(SqlValue.Blob(corrupted))
        )
        assertEquals(
            StorageFailure.REPAIR_REQUIRED,
            assertFailsWith<UnifiedStorageException> { store.loadDocument("local", "doc-1") }.failure
        )
        assertEquals(
            StorageFailure.REPAIR_REQUIRED,
            assertFailsWith<UnifiedStorageException> { store.saveDocument(req1) }.failure
        )

        // Unexpected trailing segment triggers REPAIR_REQUIRED.
        conn.executeUpdate(
            "UPDATE checkpoint_segment SET payload = ? WHERE document_id = 'doc-1' AND ordinal = 0",
            listOf(SqlValue.Blob(body1))
        )
        conn.executeUpdate(
            "INSERT INTO checkpoint_segment (document_id, ordinal, payload) VALUES ('doc-1', 1, ?)",
            listOf(SqlValue.Blob(byteArrayOf(1, 2, 3)))
        )
        assertEquals(
            StorageFailure.REPAIR_REQUIRED,
            assertFailsWith<UnifiedStorageException> { store.loadDocument("local", "doc-1") }.failure
        )
    }

    @Test
    fun backupRestoreSwapsAtomicallyWithAbaGuardAndTrashIsIdempotent() {
        var now = 1_000L
        withCoordinator(clock = { now }) { _, _, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")

            val a = "generation-A".encodeToByteArray()
            val b = "generation-B".encodeToByteArray()
            val r0 = store.saveDocument(
                SaveDocumentRequest("op-a", "local", "doc-r", title = "A", expectedRevision = -1L, targetRevision = 0L, bodyBytes = a)
            )
            val r1 = store.saveDocument(
                SaveDocumentRequest("op-b", "local", "doc-r", title = "B", expectedRevision = 0L, targetRevision = 1L, bodyBytes = b)
            )
            assertTrue(r1.modifiedAt > r0.modifiedAt)

            // Wrong expectedModifiedAt refuses restore (ABA guard).
            val stale = assertFailsWith<UnifiedStorageException> {
                store.restoreBackup("op-restore-stale", "local", "doc-r", expectedRevision = 1L, expectedModifiedAt = r0.modifiedAt)
            }
            assertEquals(StorageFailure.STALE_REVISION, stale.failure)

            val restored = store.restoreBackup("op-restore", "local", "doc-r", expectedRevision = 1L, expectedModifiedAt = r1.modifiedAt)
            assertTrue(restored.modifiedAt > r1.modifiedAt)
            assertContentEquals(a, assertNotNull(store.loadDocument("local", "doc-r")).bodyBytes)
            assertContentEquals(b, assertNotNull(store.loadBackup("local", "doc-r", BackupOrigin.APP)).bodyBytes)
            assertTrue(store.restoreBackup("op-restore", "local", "doc-r").replayed)

            // Trash & restore trash
            store.setTrashed("op-trash", "local", "doc-r", trashed = true)
            assertTrue(store.listDocuments("local", trashed = false).isEmpty())
            assertEquals(1, store.listDocuments("local", trashed = true).size)
            assertEquals(
                StorageFailure.STALE_REVISION,
                assertFailsWith<UnifiedStorageException> {
                    store.saveDocument(SaveDocumentRequest("op-while-trash", "local", "doc-r", title = "C", expectedRevision = 0L, targetRevision = 2L, bodyBytes = b))
                }.failure
            )
            assertTrue(store.setTrashed("op-trash", "local", "doc-r", trashed = true).replayed)
            store.setTrashed("op-untrash", "local", "doc-r", trashed = false)
            assertEquals(1, store.listDocuments("local", trashed = false).size)
        }
    }

    @Test
    fun folderTreeTrashAndRestorePreservesIdentityHandlesDepthLimitFallbackAndGroupedNoteGuard() {
        var now = 5_000L
        var failCommit = false
        withCoordinator(clock = { now }, faultHook = { phase ->
            if (failCommit && phase == SavePhase.BEFORE_COMMIT) {
                throw IllegalStateException("injected folder trash rollback")
            }
        }) { _, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")

            // Tree: p1 -> a1 -> a2 -> a3 (height 2 below a1), plus sibling empty tree e1.
            assertTrue(store.createFolder("local", "p1", "父目录") is FolderMutationResult.Committed)
            assertTrue(store.createFolder("local", "a1", "项目", parentId = "p1") is FolderMutationResult.Committed)
            assertTrue(store.createFolder("local", "a2", "子项", parentId = "a1") is FolderMutationResult.Committed)
            assertTrue(store.createFolder("local", "a3", "深层", parentId = "a2") is FolderMutationResult.Committed)
            assertTrue(store.createFolder("local", "e1", "空树") is FolderMutationResult.Committed)

            val b1 = makeBytes(512, 11)
            val b2 = makeBytes(512, 22)
            store.saveDocument(SaveDocumentRequest("op-1", "local", "doc-in-a2", folderId = "a2", title = "A2 笔记", expectedRevision = -1, targetRevision = 0, bodyBytes = b1, favorite = true))
            store.saveDocument(SaveDocumentRequest("op-2", "local", "doc-in-a3", folderId = "a3", title = "A3 笔记", expectedRevision = -1, targetRevision = 0, bodyBytes = b2))
            store.saveDocument(SaveDocumentRequest("op-3", "local", "doc-solo-trashed", folderId = "a2", title = "单独回收", expectedRevision = -1, targetRevision = 0, bodyBytes = b1))
            store.saveDocument(SaveDocumentRequest("op-4", "local", "doc-outside", folderId = "p1", title = "无关笔记", expectedRevision = -1, targetRevision = 0, bodyBytes = b1))

            // Trash doc-solo-trashed individually BEFORE trashing folder a1.
            store.setTrashed("op-solo-trash", "local", "doc-solo-trashed", trashed = true)
            val soloDeletedAt = assertNotNull(store.loadDocument("local", "doc-solo-trashed", includeTrashed = true)?.summary?.deletedAt)

            // Atomic rollback on trashFolderTree leaves all folders and docs active.
            failCommit = true
            assertFailsWith<IllegalStateException> { store.trashFolderTree("local", "a1") }
            failCommit = false
            assertEquals(5, store.listFolders("local").size)
            assertTrue(store.listTrashedFolderGroups("local").isEmpty())

            // Trash non-empty tree a1 (a1, a2, a3 + doc-in-a2, doc-in-a3); doc-solo-trashed stays separate!
            val trashed = store.trashFolderTree("local", "a1") as FolderTreeTrashResult.Trashed
            assertEquals("a1", trashed.group.rootFolder.id)
            assertEquals(listOf("a1", "a2", "a3"), trashed.group.folders.map { it.id })
            assertEquals(listOf("doc-in-a2", "doc-in-a3"), trashed.group.documentIds)
            assertTrue(trashed.group.deletedAt > soloDeletedAt)
            assertEquals(listOf("e1", "p1"), store.listFolders("local").map { it.id }.sorted())
            assertEquals(listOf("doc-outside"), store.listDocuments("local", trashed = false).map { it.id })

            // Empty folder tree also forms a trash group with 0 documents at a distinct timestamp (same clock!).
            val trashedEmpty = store.trashFolderTree("local", "e1") as FolderTreeTrashResult.Trashed
            assertEquals("e1", trashedEmpty.group.rootFolder.id)
            assertTrue(trashedEmpty.group.documentIds.isEmpty())
            assertTrue(trashedEmpty.group.deletedAt > trashed.group.deletedAt)
            assertEquals(listOf("e1", "a1"), store.listTrashedFolderGroups("local").map { it.rootFolder.id })

            // Grouped note cannot be restored individually (GROUPED_NOTE).
            val groupedErr = assertFailsWith<UnifiedStorageException> {
                store.setTrashed("op-bad-single", "local", "doc-in-a2", trashed = false)
            }
            assertEquals(StorageFailure.OPERATION_CONFLICT, groupedErr.failure)
            assertTrue(groupedErr.message!!.contains("GROUPED_NOTE"))

            // Non-root child inside a trashed group cannot be restored alone (NOT_GROUP_ROOT).
            assertEquals(
                FolderTreeTrashResult.Rejected(LibraryOrgFailure.NOT_GROUP_ROOT),
                store.restoreFolderTree("local", "a2")
            )

            // Individually trashed note from before folder trash CAN be restored and detaches to root.
            store.setTrashed("op-solo-restore", "local", "doc-solo-trashed", trashed = false)
            val soloRestored = assertNotNull(store.loadDocument("local", "doc-solo-trashed"))
            assertNull(soloRestored.summary.folderId)
            assertNull(soloRestored.summary.deletedAt)

            // Move p1 to depth 4 (d1 -> d2 -> d3 -> p1), so restoring a1 (height 2: a1->a2->a3) under p1 would reach depth 7 -> DEPTH_LIMIT!
            assertTrue(store.createFolder("local", "d1", "D1") is FolderMutationResult.Committed)
            assertTrue(store.createFolder("local", "d2", "D2", parentId = "d1") is FolderMutationResult.Committed)
            assertTrue(store.createFolder("local", "d3", "D3", parentId = "d2") is FolderMutationResult.Committed)
            assertTrue(store.moveFolder("local", "p1", "d3") is FolderMutationResult.Committed)
            assertEquals(
                FolderTreeTrashResult.Rejected(LibraryOrgFailure.DEPTH_LIMIT),
                store.restoreFolderTree("local", "a1")
            )
            // Whole group remains intact in trash after DEPTH_LIMIT rejection.
            assertEquals(listOf("e1", "a1"), store.listTrashedFolderGroups("local").map { it.rootFolder.id })

            // Trash p1 as well -> original parent of a1 is no longer active -> restoring a1 falls back to root (depth 1..3)!
            assertTrue(store.trashFolderTree("local", "p1") is FolderTreeTrashResult.Trashed)
            val restoredA1 = store.restoreFolderTree("local", "a1") as FolderTreeTrashResult.Restored
            assertTrue(restoredA1.fellBackToRoot)
            assertNull(restoredA1.rootFolder.parentId)
            assertEquals(1, restoredA1.rootFolder.depth)
            assertEquals(listOf("a1", "a2", "a3"), restoredA1.restoredFolderIds)
            assertEquals(listOf("doc-in-a2", "doc-in-a3"), restoredA1.restoredDocumentIds)

            val restoredFolders = store.listFolders("local").associateBy { it.id }
            assertEquals(1, restoredFolders["a1"]?.depth)
            assertEquals(2, restoredFolders["a2"]?.depth)
            assertEquals(3, restoredFolders["a3"]?.depth)
            assertEquals("a1", restoredFolders["a2"]?.parentId)
            assertEquals("a2", restoredFolders["a3"]?.parentId)

            val restoredDoc = assertNotNull(store.loadDocument("local", "doc-in-a2"))
            assertEquals("a2", restoredDoc.summary.folderId)
            assertTrue(restoredDoc.summary.favorite)
            assertContentEquals(b1, restoredDoc.bodyBytes)

            // Restore empty tree e1 succeeds cleanly.
            val restoredE1 = store.restoreFolderTree("local", "e1") as FolderTreeTrashResult.Restored
            assertFalse(restoredE1.fellBackToRoot)
            assertTrue(restoredE1.restoredDocumentIds.isEmpty())

            // Corrupt active folder graph fails closed on both trashFolderTree and restoreFolderTree.
            conn.executeUpdate("UPDATE folder SET depth = 5 WHERE id = 'a1'", emptyList())
            assertEquals(FolderTreeTrashResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH), store.trashFolderTree("local", "a1"))
            assertEquals(FolderTreeTrashResult.Rejected(LibraryOrgFailure.CORRUPT_GRAPH), store.restoreFolderTree("local", "p1"))
        }
    }

    @Test
    fun auditRejectsMissingCurrentBackupAndHistoricalPdfReferencesWithoutMutatingRows() {
        withCoordinator(clock = { 100L }) { _, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")
            val hashes = (0..3).map { sha256Hex("pdf-$it".encodeToByteArray()) }
            for (hash in hashes) store.registerResource("local", hash, 5, "application/pdf")
            fun audit(i: Int) = store.auditResourceReferences("local", "local", hashes[i], 200, true, true)
            for (revision in 0L..2L) {
                val hash = hashes[revision.toInt()]
                store.saveDocument(SaveDocumentRequest(
                    opId = "save-$revision", workspaceId = "local", documentId = "pdf",
                    documentKind = DocumentKind.PDF, title = "PDF", expectedRevision = revision - 1,
                    targetRevision = revision, bodyBytes = "annotation-$revision".encodeToByteArray(),
                    manifest = listOf(ManifestEntry(0, "local", hash, 5, ResourceRole.PDF_SOURCE))
                ))
            }
            store.setTrashed("trash", "local", "pdf", true)
            for (i in 0..2) {
                val report = audit(i)
                assertEquals(1, report.manifestRows)
                assertTrue(report.manifestsVerified)
                assertEquals(ResourceGcDecision.REJECT_STILL_REFERENCED, report.decision)
                conn.executeUpdate("DELETE FROM resource_manifest WHERE revision=$i")
                val missing = audit(i)
                assertEquals(0, missing.manifestRows)
                assertFalse(missing.manifestsVerified)
                assertEquals(ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION, missing.decision)
                assertEquals(ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION, audit(3).decision)
                conn.executeUpdate("INSERT INTO resource_manifest VALUES('pdf',$i,0,'local',?,5,'pdf_source')",
                    listOf(SqlValue.Text(hashes[i])))
            }
            assertEquals(ResourceGcDecision.ELIGIBLE_FOR_RETIRING, audit(3).decision)
            conn.query("SELECT COUNT(*) FROM resource WHERE state='promoted'").use { rows ->
                assertTrue(rows.next())
                assertEquals(4L, rows.row.getLong(0))
            }
            conn.executeUpdate("UPDATE resource_manifest SET size_bytes=6 WHERE revision=1")
            assertFalse(audit(3).manifestsVerified)
        }
    }

    @Test
    fun auditRequiresExternalCoverageAndReadsLiveTaskPinAndVersion() {
        withCoordinator(clock = { 100L }) { _, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")
            val hash = sha256Hex("pdf".encodeToByteArray())
            store.registerResource("local", hash, 3, "application/pdf")
            fun audit(pdf: Boolean, outbox: Boolean) =
                store.auditResourceReferences("local", "local", hash, 100, pdf, outbox)
            assertEquals(ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION, audit(false, true).decision)
            assertEquals(ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION, audit(true, false).decision)
            assertEquals(ResourceGcDecision.ELIGIBLE_FOR_RETIRING, audit(true, true).decision)
            store.acquireReaderPin("reader", "local", hash, ReaderOwnerKind.UNKNOWN_FUTURE, "owner", "domain")
            conn.executeUpdate(
                "INSERT INTO storage_task VALUES('task','local','import_pdf','attempt','cancel_requested',?,100,100)",
                listOf(SqlValue.Text("""["$hash"]"""))
            )
            val report = audit(true, true)
            assertEquals(1, report.activeTasks)
            assertEquals(1, report.readerPins)
            assertEquals(ResourceGcDecision.REJECT_STILL_REFERENCED, report.decision)
            conn.setUserVersion(UnifiedStorageSchema.SCHEMA_VERSION + 1)
            assertEquals(ResourceGcDecision.REJECT_UNSUPPORTED_CATALOG, audit(true, true).decision)
        }
    }

    @Test
    fun resourceManifestPinsAndGcRulesFailClosed() {
        var now = 100L
        withCoordinator(clock = { now }) { _, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")

            val resBytes = "pdf-bytes".encodeToByteArray()
            val resSha = sha256Hex(resBytes)
            store.registerResource("local", resSha, resBytes.size.toLong(), "application/pdf")

            val entry = ManifestEntry(0, "local", resSha, resBytes.size.toLong(), ResourceRole.PDF_SOURCE)
            store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-pdf-1",
                    workspaceId = "local",
                    documentId = "doc-pdf",
                    documentKind = DocumentKind.PDF,
                    title = "Spec",
                    expectedRevision = -1L,
                    targetRevision = 0L,
                    bodyBytes = "page-body".encodeToByteArray(),
                    manifest = listOf(entry)
                )
            )

            assertEquals(
                ResourceGcDecision.REJECT_STILL_REFERENCED,
                store.evaluateResourceGc("local", "local", resSha, retentionCutoffMillis = 200L, enumerationComplete = true)
            )

            // Unreferenced resource with pin & malformed task JSON
            val orphanSha = sha256Hex("orphan".encodeToByteArray())
            store.registerResource("local", orphanSha, 6L, "image/png")
            assertEquals(
                ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION,
                store.evaluateResourceGc("local", "local", orphanSha, retentionCutoffMillis = 200L, enumerationComplete = false)
            )
            assertEquals(
                ResourceGcDecision.REJECT_MISSING_RETENTION_POLICY,
                store.evaluateResourceGc("local", "local", orphanSha, retentionCutoffMillis = null, enumerationComplete = true)
            )
            assertEquals(
                ResourceGcDecision.ELIGIBLE_FOR_RETIRING,
                store.evaluateResourceGc("local", "local", orphanSha, retentionCutoffMillis = 200L, enumerationComplete = true)
            )

            store.acquireReaderPin("pin-1", "local", orphanSha, ReaderOwnerKind.PDF_RENDERER, "owner-1", "domain-a")
            assertFalse(store.releaseReaderPin("pin-1", "local", orphanSha, ReaderOwnerKind.PDF_RENDERER, "stale-owner"))
            assertEquals(
                ResourceGcDecision.REJECT_STILL_REFERENCED,
                store.evaluateResourceGc("local", "local", orphanSha, retentionCutoffMillis = 200L, enumerationComplete = true)
            )
            assertTrue(store.releaseReaderPin("pin-1", "local", orphanSha, ReaderOwnerKind.PDF_RENDERER, "owner-1"))

            // Malformed active storage_task.held_resources_json fails closed.
            conn.executeUpdate(
                """
                INSERT INTO storage_task (task_id, workspace_id, kind, attempt_id, state, held_resources_json, created_at, updated_at)
                VALUES ('task-bad', 'local', 'import_pdf', 'att-1', 'running', 'not-valid-json', 100, 100)
                """.trimIndent()
            )
            assertEquals(
                ResourceGcDecision.REJECT_STILL_REFERENCED,
                store.evaluateResourceGc("local", "local", orphanSha, retentionCutoffMillis = 200L, enumerationComplete = true)
            )

            // Retiring resource rejects new reader pins and new document manifests.
            conn.executeUpdate("UPDATE resource SET state = 'retiring' WHERE workspace_id = 'local' AND sha256 = ?", listOf(SqlValue.Text(orphanSha)))
            assertEquals(
                StorageFailure.RESOURCE_RETIRING,
                assertFailsWith<UnifiedStorageException> {
                    store.acquireReaderPin("pin-2", "local", orphanSha, ReaderOwnerKind.EXPORTER, "owner-2", "domain-a")
                }.failure
            )
            assertEquals(
                StorageFailure.RESOURCE_RETIRING,
                assertFailsWith<UnifiedStorageException> {
                    store.saveDocument(
                        SaveDocumentRequest(
                            opId = "op-bad-res",
                            workspaceId = "local",
                            documentId = "doc-bad-res",
                            title = "Bad Res",
                            expectedRevision = -1L,
                            targetRevision = 0L,
                            bodyBytes = "x".encodeToByteArray(),
                            manifest = listOf(ManifestEntry(0, "local", orphanSha, 6L, ResourceRole.IMAGE))
                        )
                    )
                }.failure
            )
        }
    }

    @Test
    fun migratesPinnedAlphaV1FixtureAndLegacyNcpReadOnly() = withCoordinator { _, _, store ->
        val root = repoRoot()
        val alphaFile = File(root, "fixtures/storage/alpha-v1/alpha-v1.sqlite")
        val ncpFile = File(root, "fixtures/storage/dev041-legacy-v1.ncp")
        val alphaShaBefore = sha256Hex(alphaFile.readBytes())
        val ncpBytes = ncpFile.readBytes()
        val ncpShaBefore = sha256Hex(ncpBytes)

        val (currents, backups) = readAlphaV1ReadOnlyViaPython(alphaFile)
        assertEquals(5, currents.size)
        assertEquals(5, backups.size)

        store.openAndInitialize()
        store.ensureWorkspace("local")

        val report = store.migrateAlphaV1("local", currents, backups)
        assertEquals(6, report.items.size)
        assertEquals(5, report.migratedCurrentCount)
        assertEquals(5, report.migratedBackupCount)
        assertEquals(0, report.skippedExistingCount)

        // Check every pinned generation case.
        val trashed = assertNotNull(store.loadDocument("local", "synthetic-trashed", includeTrashed = true))
        assertEquals(1700000250000L, trashed.summary.deletedAt)

        val restoredCurr = assertNotNull(store.loadDocument("local", "synthetic-restored"))
        val restoredBack = assertNotNull(store.loadBackup("local", "synthetic-restored", BackupOrigin.ALPHA_V1_BACKUP))
        assertEquals(1L, restoredCurr.summary.revision)
        assertEquals(8L, restoredBack.summary.revision)

        val sameRevCurr = assertNotNull(store.loadDocument("local", "synthetic-same-revision"))
        val sameRevBack = assertNotNull(store.loadBackup("local", "synthetic-same-revision", BackupOrigin.ALPHA_V1_BACKUP))
        assertEquals(5L, sameRevCurr.summary.revision)
        assertEquals(5L, sameRevBack.summary.revision)
        assertTrue(sameRevCurr.descriptor.sha256Hex != sameRevBack.descriptor.sha256Hex)

        // Backup-only orphan has NO document row, yet its backup row & bytes are preserved.
        assertNull(store.loadDocument("local", "synthetic-backup-only-orphan", includeTrashed = true))
        val orphanBack = assertNotNull(store.loadBackup("local", "synthetic-backup-only-orphan", BackupOrigin.ALPHA_V1_BACKUP))
        assertEquals(9L, orphanBack.summary.revision)

        // Re-running alpha-v1 migration is idempotent.
        val replayReport = store.migrateAlphaV1("local", currents, backups)
        assertEquals(0, replayReport.migratedCurrentCount)
        assertEquals(0, replayReport.migratedBackupCount)

        // Legacy NCP cannot overwrite existing alpha-v1 row.
        val skipped = store.migrateLegacyNcp(
            LegacyNcpMigrationRequest(
                workspaceId = "local",
                documentId = "synthetic-active",
                title = "Old NCP",
                revision = 99L,
                modifiedAt = 1L,
                sourceKind = LegacySourceKind.NCP_V1,
                rawBytes = ncpBytes
            )
        )
        assertEquals(LegacyArchiveStatus.SKIPPED_EXISTING, skipped.status)
        assertEquals(7L, assertNotNull(store.loadDocument("local", "synthetic-active")).summary.revision)

        // New legacy NCP migrates once, replays idempotently, rejects altered source bytes.
        val migratedNcp = store.migrateLegacyNcp(
            LegacyNcpMigrationRequest(
                workspaceId = "local",
                documentId = "legacy-fixture-doc",
                title = "Legacy Fixture",
                revision = 1L,
                modifiedAt = 1700000000000L,
                sourceKind = LegacySourceKind.NCP_V1,
                rawBytes = ncpBytes
            )
        )
        assertEquals(LegacyArchiveStatus.MIGRATED, migratedNcp.status)
        assertFalse(migratedNcp.replayed)
        assertContentEquals(ncpBytes, assertNotNull(store.loadDocument("local", "legacy-fixture-doc")).bodyBytes)

        val replayedNcp = store.migrateLegacyNcp(
            LegacyNcpMigrationRequest(
                workspaceId = "local",
                documentId = "legacy-fixture-doc",
                title = "Legacy Fixture",
                revision = 1L,
                modifiedAt = 1700000000000L,
                sourceKind = LegacySourceKind.NCP_V1,
                rawBytes = ncpBytes
            )
        )
        assertTrue(replayedNcp.replayed)
        assertEquals(
            StorageFailure.OPERATION_CONFLICT,
            assertFailsWith<UnifiedStorageException> {
                store.migrateLegacyNcp(
                    LegacyNcpMigrationRequest(
                        workspaceId = "local",
                        documentId = "legacy-fixture-doc",
                        title = "Legacy Fixture",
                        revision = 1L,
                        modifiedAt = 1700000000000L,
                        sourceKind = LegacySourceKind.NCP_V1,
                        rawBytes = ncpBytes + byteArrayOf(0x20)
                    )
                )
            }.failure
        )

        // Verify pinned sources remain byte-identical with zero sidecars.
        assertEquals(alphaShaBefore, sha256Hex(alphaFile.readBytes()))
        assertEquals(ncpShaBefore, sha256Hex(ncpFile.readBytes()))
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            assertFalse(File(alphaFile.path + suffix).exists(), "Unexpected sidecar $suffix")
        }
    }

    @Test
    fun manualTrashPurgeInspectsScopeRejectsDriftAndActivePinsAndPreservesResourcesAndBackups() {
        var now = 1_000L
        var failBeforeCommit = false
        withCoordinator(
            clock = { now += 10L; now },
            faultHook = { phase -> if (failBeforeCommit && phase == SavePhase.BEFORE_COMMIT) error("injected purge commit failure") }
        ) { _, conn, store ->
            store.openAndInitialize()
            store.ensureWorkspace("local")
            store.ensureWorkspace("other")

            // Empty trash rejects purge.
            val emptySnap = store.inspectTrashPurge("local")
            assertTrue(emptySnap.isEmpty)
            assertEquals(TrashPurgeResult.Rejected(TrashPurgeFailure.EMPTY_TRASH), store.purgeTrash("local", emptySnap.snapshotToken))
            assertEquals(TrashPurgeResult.Rejected(TrashPurgeFailure.INVALID_ID), store.purgeTrash("local", "not-a-sha"))

            // Active folder + active note + trashed item in another workspace must never be affected.
            assertTrue(store.createFolder("local", "f-active", "保留目录") is FolderMutationResult.Committed)
            store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-keep", workspaceId = "local", documentId = "doc-keep", folderId = "f-active",
                    title = "保留笔记", expectedRevision = -1L, targetRevision = 0L, bodyBytes = "keep".encodeToByteArray()
                )
            )
            store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-other", workspaceId = "other", documentId = "doc-other",
                    title = "他空间回收笔记", expectedRevision = -1L, targetRevision = 0L, bodyBytes = "other".encodeToByteArray()
                )
            )
            store.setTrashed("op-other-trash", "other", "doc-other", trashed = true)

            // Empty trashed folder group (0 docs) is NOT considered empty trash.
            assertTrue(store.createFolder("local", "f-empty-grp", "空目录组") is FolderMutationResult.Committed)
            assertTrue(store.trashFolderTree("local", "f-empty-grp") is FolderTreeTrashResult.Trashed)
            val onlyEmptyGroup = store.inspectTrashPurge("local")
            assertFalse(onlyEmptyGroup.isEmpty)
            assertEquals(1, onlyEmptyGroup.folderCount)
            assertEquals(1, onlyEmptyGroup.folderGroupCount)
            assertEquals(1, onlyEmptyGroup.emptyFolderGroupCount)
            assertEquals(0, onlyEmptyGroup.documentCount)

            // Nested folder tree with paged note + standalone trashed note (with backup & reading position) + trashed PDF (with resource).
            assertTrue(store.createFolder("local", "f-tree-root", "项目") is FolderMutationResult.Committed)
            assertTrue(store.createFolder("local", "f-tree-child", "子目录", "f-tree-root") is FolderMutationResult.Committed)
            store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-grouped", workspaceId = "local", documentId = "doc-grouped", folderId = "f-tree-child",
                    title = "组内笔记", expectedRevision = -1L, targetRevision = 0L, bodyBytes = "grouped".encodeToByteArray()
                )
            )
            assertTrue(store.trashFolderTree("local", "f-tree-root") is FolderTreeTrashResult.Trashed)

            store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-solo-0", workspaceId = "local", documentId = "doc-solo",
                    title = "独立笔记v0", expectedRevision = -1L, targetRevision = 0L, bodyBytes = "solo0".encodeToByteArray()
                )
            )
            store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-solo-1", workspaceId = "local", documentId = "doc-solo",
                    title = "独立笔记v1", expectedRevision = 0L, targetRevision = 1L, bodyBytes = "solo1".encodeToByteArray(),
                    backupPrevious = true
                )
            )
            val soloPage = PageDescriptor(PageId("p1"), LayerId("l1"), 1000.0, 1400.0)
            val soloNote = PagedPreviewNotebook(DocumentRoot.compose("Solo", SceneSnapshot.empty(SceneId("doc-solo")), listOf(soloPage)), "solo-pos")
            val soloView = PreviewViewport().apply { resize(1000.0, 1400.0) }
            val soloPos = assertNotNull(PreviewReadingPosition.capture("local", soloNote, soloView, previous = null))
            assertEquals(
                ReadingPositionWriteOutcome.SAVED,
                store.saveReadingPosition("local", "doc-solo", soloPos).outcome
            )
            store.setTrashed("op-solo-trash", "local", "doc-solo", trashed = true)

            val pdfResBytes = "pdf-source-payload".encodeToByteArray()
            val pdfSha = sha256Hex(pdfResBytes)
            store.registerResource("local", pdfSha, pdfResBytes.size.toLong(), "application/pdf")
            store.saveDocument(
                SaveDocumentRequest(
                    opId = "op-pdf-0", workspaceId = "local", documentId = "doc-pdf", documentKind = DocumentKind.PDF,
                    title = "回收PDF", expectedRevision = -1L, targetRevision = 0L, bodyBytes = "pdf-meta".encodeToByteArray(),
                    manifest = listOf(ManifestEntry(0, "local", pdfSha, pdfResBytes.size.toLong(), ResourceRole.PDF_SOURCE))
                )
            )
            store.setTrashed("op-pdf-trash", "local", "doc-pdf", trashed = true)

            // Drift check: old token from onlyEmptyGroup is rejected with zero rows deleted.
            assertEquals(
                TrashPurgeResult.Rejected(TrashPurgeFailure.STALE_SNAPSHOT),
                store.purgeTrash("local", onlyEmptyGroup.snapshotToken)
            )

            val fullSnap = store.inspectTrashPurge("local")
            assertFalse(fullSnap.isEmpty)
            assertEquals(3, fullSnap.folderCount)
            assertEquals(2, fullSnap.folderGroupCount)
            assertEquals(1, fullSnap.emptyFolderGroupCount)
            assertEquals(2, fullSnap.pagedNoteCount)
            assertEquals(1, fullSnap.pdfDocumentCount)
            assertEquals(3, fullSnap.documentCount)

            // Active reader pin on trashed PDF's resource blocks purge fail-closed.
            store.acquireReaderPin("pin-pdf", "local", pdfSha, ReaderOwnerKind.PDF_RENDERER, "viewer-1", "dom")
            assertEquals(
                TrashPurgeResult.Rejected(TrashPurgeFailure.BLOCKED_BY_ACTIVE_READER),
                store.purgeTrash("local", fullSnap.snapshotToken)
            )
            assertEquals(3, store.inspectTrashPurge("local").documentCount)
            assertTrue(store.releaseReaderPin("pin-pdf", "local", pdfSha, ReaderOwnerKind.PDF_RENDERER, "viewer-1"))

            // Active storage task holding resource also blocks purge fail-closed.
            conn.executeUpdate(
                "INSERT INTO storage_task VALUES('task-hold','local','export_pdf','att-1','running',?,100,100)",
                listOf(SqlValue.Text("""["$pdfSha"]"""))
            )
            assertEquals(
                TrashPurgeResult.Rejected(TrashPurgeFailure.BLOCKED_BY_ACTIVE_READER),
                store.purgeTrash("local", fullSnap.snapshotToken)
            )
            conn.executeUpdate("UPDATE storage_task SET state = 'completed' WHERE task_id = 'task-hold'")

            // Fault before commit rolls back atomically.
            failBeforeCommit = true
            assertFailsWith<IllegalStateException> { store.purgeTrash("local", fullSnap.snapshotToken) }
            failBeforeCommit = false
            assertEquals(fullSnap.snapshotToken, store.inspectTrashPurge("local").snapshotToken)

            // Confirmed purge succeeds.
            val purged = store.purgeTrash("local", fullSnap.snapshotToken) as TrashPurgeResult.Purged
            assertEquals(listOf("f-empty-grp", "f-tree-child", "f-tree-root"), purged.purgedFolderIds)
            assertEquals(listOf("doc-grouped", "doc-pdf", "doc-solo"), purged.purgedDocumentIds)
            assertEquals(2, purged.purgedFolderGroupCount)
            assertEquals(2, purged.purgedPagedNoteCount)
            assertEquals(1, purged.purgedPdfDocumentCount)
            assertTrue(store.inspectTrashPurge("local").isEmpty)

            // Active data, other workspace trash, resource row, backup row, and operation audit remain intact.
            assertNotNull(store.loadDocument("local", "doc-keep"))
            assertEquals(listOf("f-active"), store.listFolders("local").map { it.id })
            assertNotNull(store.loadDocument("other", "doc-other", includeTrashed = true))
            assertEquals(1L, scalar(conn, "SELECT COUNT(*) FROM resource WHERE workspace_id='local' AND sha256='$pdfSha' AND state='promoted'"))
            assertEquals(0L, scalar(conn, "SELECT COUNT(*) FROM resource_manifest WHERE workspace_id='local' AND document_id='doc-pdf'"))
            assertEquals(0L, scalar(conn, "SELECT COUNT(*) FROM reading_position WHERE workspace_id='local' AND document_id='doc-solo'"))
            assertNotNull(store.loadBackup("local", "doc-solo", BackupOrigin.APP))
            assertTrue(scalar(conn, "SELECT COUNT(*) FROM operation WHERE workspace_id='local'") >= 4L)
        }
    }

    private fun scalar(conn: PythonSqliteConnection, sql: String): Long =
        conn.query(sql).use { rs -> assertTrue(rs.next()); rs.row.getLong(0) }

    private fun readAlphaV1ReadOnlyViaPython(file: File): Pair<List<AlphaV1RawCurrentRow>, List<AlphaV1RawBackupRow>> {
        val script = """
            import base64, json, sqlite3, sys
            from pathlib import Path
            p = Path(sys.argv[1]).resolve()
            conn = sqlite3.connect(p.as_uri() + '?mode=ro', uri=True)
            conn.execute('PRAGMA query_only = ON')
            currents = []
            for r in conn.execute('SELECT id, title, revision, modified_at, checkpoint, deleted_at, origin FROM note_document ORDER BY id'):
                currents.append({
                    'id': r[0], 'title': r[1], 'revision': r[2], 'modified_at': r[3],
                    'checkpoint_b64': base64.b64encode(r[4]).decode('ascii'),
                    'deleted_at': r[5], 'origin': r[6]
                })
            backups = []
            for r in conn.execute('SELECT id, title, revision, modified_at, checkpoint, backed_up_at FROM note_backup ORDER BY id'):
                backups.append({
                    'id': r[0], 'title': r[1], 'revision': r[2], 'modified_at': r[3],
                    'checkpoint_b64': base64.b64encode(r[4]).decode('ascii'),
                    'backed_up_at': r[5]
                })
            conn.close()
            print(json.dumps({'currents': currents, 'backups': backups}))
        """.trimIndent()
        val proc = ProcessBuilder(sqliteTestPython, "-c", script, file.absolutePath)
            .redirectErrorStream(false)
            .start()
        val stdout = proc.inputStream.bufferedReader().readText()
        val stderr = proc.errorStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "Python alpha-v1 reader failed: $stderr")
        val root = json.parseToJsonElement(stdout).jsonObject
        val currents = root.getValue("currents").jsonArray.map { el ->
            val o = el.jsonObject
            AlphaV1RawCurrentRow(
                id = o.getValue("id").jsonPrimitive.content,
                title = o.getValue("title").jsonPrimitive.content,
                revision = o.getValue("revision").jsonPrimitive.long,
                modifiedAt = o.getValue("modified_at").jsonPrimitive.long,
                checkpointBytes = Base64.getDecoder().decode(o.getValue("checkpoint_b64").jsonPrimitive.content),
                deletedAt = o["deleted_at"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.long,
                alphaOrigin = o.getValue("origin").jsonPrimitive.content
            )
        }
        val backups = root.getValue("backups").jsonArray.map { el ->
            val o = el.jsonObject
            AlphaV1RawBackupRow(
                id = o.getValue("id").jsonPrimitive.content,
                title = o.getValue("title").jsonPrimitive.content,
                revision = o.getValue("revision").jsonPrimitive.long,
                modifiedAt = o.getValue("modified_at").jsonPrimitive.long,
                checkpointBytes = Base64.getDecoder().decode(o.getValue("checkpoint_b64").jsonPrimitive.content),
                backedUpAt = o.getValue("backed_up_at").jsonPrimitive.long
            )
        }
        return currents to backups
    }

    /**
     * Subprocess SQLite 3.x bridge for JVM tests so [UnifiedStoreCoordinator] runs against
     * real SQLite DDL, CHECK constraints, foreign keys, WAL/FULL, and transaction rollback.
     */
    private class PythonSqliteConnection(dbFile: File, private val json: Json) : UnifiedSqlConnection {
        private val workerScript = """
            import base64, json, sqlite3, sys
            conn = sqlite3.connect(sys.argv[1], isolation_level=None)
            def decode_args(args):
                out = []
                for a in args:
                    t = a['t']
                    if t == 'null': out.append(None)
                    elif t == 'int': out.append(int(a['v']))
                    elif t == 'text': out.append(a['v'])
                    elif t == 'blob': out.append(base64.b64decode(a['v']))
                    else: raise ValueError('bad arg type ' + t)
                return out
            def encode_val(v):
                if v is None: return {'t': 'null'}
                if isinstance(v, int): return {'t': 'int', 'v': v}
                if isinstance(v, str): return {'t': 'text', 'v': v}
                if isinstance(v, (bytes, bytearray)): return {'t': 'blob', 'v': base64.b64encode(bytes(v)).decode('ascii')}
                return {'t': 'text', 'v': str(v)}
            for line in sys.stdin:
                req = json.loads(line)
                cmd = req['cmd']
                try:
                    if cmd == 'exec':
                        conn.execute(req['sql'])
                        resp = {'ok': True}
                    elif cmd == 'update':
                        cur = conn.execute(req['sql'], decode_args(req['args']))
                        resp = {'ok': True, 'changes': cur.rowcount if cur.rowcount >= 0 else 0}
                    elif cmd == 'query':
                        cur = conn.execute(req['sql'], decode_args(req['args']))
                        rows = [[encode_val(v) for v in row] for row in cur.fetchall()]
                        resp = {'ok': True, 'rows': rows}
                    elif cmd == 'close':
                        conn.close()
                        sys.stdout.write(json.dumps({'ok': True}) + '\n')
                        sys.stdout.flush()
                        break
                    else:
                        raise ValueError('unknown cmd ' + cmd)
                except sqlite3.DatabaseError as e:
                    resp = {'ok': False, 'error': str(e), 'corrupt': ('malformed' in str(e).lower() or 'not a database' in str(e).lower())}
                except Exception as e:
                    resp = {'ok': False, 'error': str(e), 'corrupt': False}
                sys.stdout.write(json.dumps(resp) + '\n')
                sys.stdout.flush()
        """.trimIndent()

        private val process = ProcessBuilder(sqliteTestPython, "-u", "-c", workerScript, dbFile.absolutePath)
            .redirectErrorStream(false)
            .start()
        private val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
        private val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        private var closed = false
        private var txDepth = 0

        private fun send(payload: JsonObject): JsonObject {
            writer.write(payload.toString())
            writer.newLine()
            writer.flush()
            val line = reader.readLine() ?: error("SQLite worker exited unexpectedly")
            val resp = json.parseToJsonElement(line).jsonObject
            if (!resp.getValue("ok").jsonPrimitive.boolean) {
                val msg = resp.getValue("error").jsonPrimitive.content
                val corrupt = resp["corrupt"]?.jsonPrimitive?.boolean == true
                if (corrupt) throw UnifiedStorageException(StorageFailure.REPAIR_REQUIRED, msg)
                throw RuntimeException("SQLite error: $msg")
            }
            return resp
        }

        private fun encodeArgs(args: List<SqlValue>): JsonArray = buildJsonArray {
            for (arg in args) {
                add(
                    when (arg) {
                        SqlValue.Null -> buildJsonObject { put("t", "null") }
                        is SqlValue.Integer -> buildJsonObject { put("t", "int"); put("v", arg.value) }
                        is SqlValue.Text -> buildJsonObject { put("t", "text"); put("v", arg.value) }
                        is SqlValue.Blob -> buildJsonObject {
                            put("t", "blob")
                            put("v", Base64.getEncoder().encodeToString(arg.value))
                        }
                    }
                )
            }
        }

        override fun configurePragmas() {
            query("PRAGMA busy_timeout = ${UnifiedStorageSchema.BUSY_TIMEOUT_MS}").close()
            query("PRAGMA journal_mode = WAL").close()
            exec("PRAGMA synchronous = FULL")
            exec("PRAGMA foreign_keys = ON")
        }

        override fun userVersion(): Int =
            query("PRAGMA user_version").use { rs -> assertTrue(rs.next()); rs.row.getLong(0).toInt() }

        override fun setUserVersion(version: Int) {
            exec("PRAGMA user_version = $version")
        }

        override fun exec(sql: String) {
            send(buildJsonObject { put("cmd", "exec"); put("sql", sql) })
        }

        override fun executeUpdate(sql: String, args: List<SqlValue>): Int {
            val resp = send(buildJsonObject {
                put("cmd", "update")
                put("sql", sql)
                put("args", encodeArgs(args))
            })
            return resp.getValue("changes").jsonPrimitive.int
        }

        override fun query(sql: String, args: List<SqlValue>): SqlResultSet {
            val resp = send(buildJsonObject {
                put("cmd", "query")
                put("sql", sql)
                put("args", encodeArgs(args))
            })
            val rows = resp.getValue("rows").jsonArray.map { it.jsonArray }
            return ListResultSet(rows)
        }

        override fun <T> inImmediateTransaction(block: () -> T): T {
            if (txDepth > 0) return block()
            txDepth++
            exec("BEGIN IMMEDIATE")
            return try {
                val result = block()
                exec("COMMIT")
                result
            } catch (error: Throwable) {
                runCatching { exec("ROLLBACK") }.onFailure { error.addSuppressed(it) }
                throw error
            } finally {
                txDepth--
            }
        }

        override fun <T> inReadSnapshot(block: () -> T): T {
            if (txDepth > 0) return block()
            txDepth++
            exec("BEGIN DEFERRED")
            return try {
                val result = block()
                exec("COMMIT")
                result
            } catch (error: Throwable) {
                runCatching { exec("ROLLBACK") }.onFailure { error.addSuppressed(it) }
                throw error
            } finally {
                txDepth--
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { send(buildJsonObject { put("cmd", "close") }) }
            runCatching { writer.close() }
            runCatching { reader.close() }
            process.waitFor()
        }

        private class ListResultSet(private val rows: List<JsonArray>) : SqlResultSet {
            private var index = -1
            override fun next(): Boolean {
                index++
                return index < rows.size
            }

            override val row: SqlRow = object : SqlRow {
                private fun cell(i: Int): JsonObject = rows[index][i].jsonObject
                override fun isNull(index: Int): Boolean = cell(index).getValue("t").jsonPrimitive.content == "null"
                override fun getLong(index: Int): Long = cell(index).getValue("v").jsonPrimitive.long
                override fun getString(index: Int): String = cell(index).getValue("v").jsonPrimitive.content
                override fun getBlob(index: Int): ByteArray =
                    Base64.getDecoder().decode(cell(index).getValue("v").jsonPrimitive.content)
            }

            override fun close() = Unit
        }
    }
}
