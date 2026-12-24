package dev.notecore.app

import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import android.os.Build
import android.os.SystemClock
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PagedPreviewSnapshot
import java.io.File
import java.util.UUID
import org.json.JSONObject

/** No activity or production library. Limit just the isolated SQLite writer, never device space. */
internal class SqliteFullRetryHostChecks(private val test: Instrumentation) {
    private fun main(action: () -> Unit) {
        var error: Throwable? = null
        test.runOnMainSync { try { action() } catch (failure: Throwable) { error = failure } }
        error?.let { throw it }
    }

    private fun until(label: String, done: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            main { ready = done() }
            if (ready) return
            SystemClock.sleep(20)
        }
        error("Timed out: $label")
    }

    // max_page_count is connection-local. A second SQLiteDatabase would not constrain NoteStore.
    // Read only app fields in the debug APK, after the storage worker delivered its completion.
    private fun Any.field(name: String): Any = checkNotNull(javaClass.getDeclaredField(name).apply {
        isAccessible = true
    }.get(this))

    private fun writer(store: NoteStore) = store.field("io").field("sqlite").field("database") as SQLiteDatabase

    fun verify(): String {
        val context = test.targetContext
        val directory = File(context.noBackupFilesDir, "full-retry-" + UUID.randomUUID())
        check(directory.mkdir())
        val path = File(directory, "alpha-library.sqlite")
        lateinit var store: NoteStore
        lateinit var note: PagedPreviewNotebook
        lateinit var first: PagedPreviewSnapshot
        lateinit var next: PagedPreviewSnapshot
        fun stop() {
            main { store.stopTestBackend() }
            until("storage stop") { store.ownerRetirementStatus().workerStopped }
            // stopTestBackend only drains the executor. Close its SQLite connection before re-opening.
            (store.field("io") as PreviewFileIO).close()
        }
        main { store = NoteStore.isolated(context, directory, useSqlite = true) }
        try {
            var acknowledged = false
            main {
                note = store.create()
                check(note.rename("confirmed"))
                first = note.captureRecovery()
                check(store.save(first) { _, error -> acknowledged = error == null })
            }
            until("initial ACK") { acknowledged && store.saveStates().isEmpty() }
            val db = writer(store)
            check(File(db.path).canonicalFile == path.canonicalFile)
            val pages = db.compileStatement("PRAGMA page_count").use { it.simpleQueryForLong() }
            val pageSize = db.pageSize
            val cap = pages * pageSize
            val previousLimit = db.maximumSize
            check(previousLimit > cap && db.setMaximumSize(cap) == cap)
            var failed = false
            try {
                // Prove the limit actually produces SQLITE_FULL on this device.
                try {
                    db.execSQL("UPDATE note_document SET checkpoint = zeroblob(?)", arrayOf(cap + pageSize))
                    error("SQLite page cap ineffective")
                } catch (_: SQLiteFullException) {
                    check(db.maximumSize == cap)
                }
                main {
                    check(store.editorPresentation(note).savedRevision == first.version)
                    check(note.rename("pending"))
                    repeat(160) { i ->
                        check(note.beginStroke(5.0, 6.0, .5f, 2L*i+1))
                        check(note.endStroke(7.0, 8.0, .5f, 2L*i+2))
                    }
                    next = note.captureRecovery()
                    check(next.encode().toByteArray().size > pageSize)
                    check(store.save(next) { _, error -> failed = error != null })
                }
                until("failed save") { failed && store.ownerRetirementStatus().retryRequired == 1 }
                main {
                    val state = store.saveStates().single()
                    check(state.retryRequired && !state.inFlight && state.snapshot.sameContent(next))
                    val ui = store.editorPresentation(note)
                    // An exception after admission has no commit receipt. The ledger still
                    // requires retry, while the UI must not claim a known rollback.
                    check(ui.phase == EditorSavePhase.OUTCOME_UNKNOWN && ui.savedRevision == first.version)
                }
                db.rawQuery("SELECT revision, checkpoint, (SELECT count(*) FROM note_backup) FROM note_document", null).use {
                    check(it.count == 1 && it.moveToFirst() && it.getLong(0) == first.version)
                    check(it.getBlob(1).contentEquals(first.encode().toByteArray()) && it.getInt(2) == 0)
                }
            } finally {
                check(db.setMaximumSize(previousLimit) == previousLimit)
            }
            main { check(store.retryRetainedWrites()) }
            until("retry ACK") { store.saveStates().isEmpty() }
            main {
                val ui = store.editorPresentation(note)
                check(ui.phase == EditorSavePhase.SAVED && ui.savedRevision == next.version)
                check(store.releaseActive(note))
            }
            stop()
            check(!db.isOpen)
            var reopened: OpenedDocument? = null
            main {
                store = NoteStore.isolated(context, directory, useSqlite = true)
                store.open(first.documentId) { value, error -> if (error == null) reopened = value }
            }
            until("fresh owner open") { reopened != null }
            val document = checkNotNull(reopened)
            check(document.persisted && document.recovery.encode() == next.encode())
            return JSONObject().put("api", Build.VERSION.SDK_INT).put("maxPages", pages)
                .put("sqliteFullControl", true).put("ackAfterFailure", first.version)
                .put("retained", true).put("firstConnectionClosed", true).put("retryAck", next.version).put("reopened", true).toString()
        } finally {
            stop()
            check(directory.deleteRecursively())
        }
    }
}
