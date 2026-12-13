package dev.notecore.app

import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import org.json.JSONArray

/** A disposable S2 fixture. The ordinary NoteStore paths never open this database. */
internal class MixedS2SnapshotHandoff(private val folder: File, private val expectedSha: String) {
    private val database = File(folder, "checkpoint.sqlite")
    private val document = "s2-mixed-budget"
    private val owner = UUID.randomUUID().toString()
    private val chunkBytes = 256 * 1024

    private fun digest() = MessageDigest.getInstance("SHA-256")
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun <T> connect(work: (SQLiteDatabase) -> T): T {
        check(database.isFile)
        return SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
            { error("The disposable checkpoint database is corrupt") }).use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("PRAGMA synchronous=FULL")
            work(db)
        }
    }

    private fun <T> transaction(db: SQLiteDatabase, work: () -> T): T {
        db.beginTransactionNonExclusive()
        try {
            val result = work()
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private data class Head(val revision: Long, val descriptor: ByteArray, val resources: Map<String, Long>)

    private fun head(db: SQLiteDatabase): Head {
        val (revision, descriptor, manifestSha) = db.rawQuery("""
            SELECT d.revision,d.checkpoint,lower(hex(o.checkpoint_sha256)),lower(hex(m.sha256)) FROM document d
            JOIN operation o ON o.document_id=d.id AND o.revision=d.revision
            JOIN operation_manifest m ON m.operation_id=o.id
            WHERE d.id=? AND typeof(d.checkpoint)='blob' AND length(d.checkpoint)=48
        """.trimIndent(), arrayOf(document)).use {
            check(it.moveToFirst())
            val bytes = it.getBlob(1)
            check(digest().digest(bytes).hex() == it.getString(2))
            Triple(it.getLong(0), bytes, it.getString(3)).also { _ -> check(!it.moveToNext()) }
        }
        val resources = db.rawQuery("""
            SELECT r.sha256,r.size FROM operation o JOIN operation_resource x ON x.operation_id=o.id
            JOIN resource r ON r.sha256=x.sha256 WHERE o.document_id=? AND o.revision=?
        """.trimIndent(), arrayOf(document, revision.toString())).use {
            buildMap { while (it.moveToNext()) put(it.getString(0), it.getLong(1)) }
        }
        check(resources.size == 16 && resources.all { (sha, size) ->
            sha.matches(Regex("[0-9a-f]{64}")) && size in 1..(1024L * 1024L)
        })
        val encoded = resources.toSortedMap().entries.joinToString(",", "[", "]") { (sha, size) ->
            "[\"$sha\",$size]"
        }
        check(digest().digest(encoded.encodeToByteArray()).hex() == manifestSha) { "S2 resource manifest mismatch" }
        return Head(revision, descriptor, resources)
    }

    private fun stage(body: File): Head = connect { db ->
        transaction(db) {
            val current = head(db)
            val descriptor = ByteBuffer.wrap(current.descriptor)
            check(current.revision == 1L && descriptor.long == 0x53324348554e3100L)
            val bytes = descriptor.long
            check(bytes == 29_086_022L)
            val hash = ByteArray(32).also { descriptor.get(it) }
            check(hash.hex() == expectedSha)
            body.outputStream().use { output ->
                var remaining = bytes
                var ordinal = 0
                while (remaining > 0) {
                    val count = minOf(remaining, chunkBytes.toLong()).toInt()
                    val part = db.rawQuery("""
                        SELECT payload FROM checkpoint_segment WHERE document_id=? AND ordinal=?
                        AND typeof(payload)='blob' AND length(payload)=CAST(? AS INTEGER)
                    """.trimIndent(), arrayOf(document, ordinal.toString(), count.toString())).use {
                        check(it.moveToFirst())
                        it.getBlob(0)
                    }
                    output.write(part)
                    remaining -= count
                    ordinal++
                }
                check(ordinal == 111 && scalar(db, "SELECT count(*) FROM checkpoint_segment") == ordinal)
            }
            current
        }
    }

    private fun scalar(db: SQLiteDatabase, sql: String): Int = db.rawQuery(sql, null).use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private fun eligible(db: SQLiteDatabase): Set<String> = db.rawQuery("""
        SELECT sha256 FROM resource r
        WHERE NOT EXISTS(SELECT 1 FROM operation_resource o WHERE o.sha256=r.sha256)
          AND NOT EXISTS(SELECT 1 FROM import_task_resource t WHERE t.sha256=r.sha256)
          AND NOT EXISTS(SELECT 1 FROM fixture_reader p WHERE p.sha256=r.sha256)
    """.trimIndent(), null).use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }

    private class OriginalMismatch : IllegalStateException("S2 original file mismatch")
    private class StagedBodyMismatch : IllegalStateException("S2 staged body mismatch")

    private fun matchesFile(file: File, bytes: Long, sha: String, buffer: ByteArray): Boolean {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != bytes) return false
        val hash = digest()
        return Files.newInputStream(path).use { input ->
            var remaining = bytes
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count <= 0) return@use false
                hash.update(buffer, 0, count)
                remaining -= count
            }
            input.read() == -1 && hash.digest().hex() == sha
        }
    }

    private fun verifyOriginals(resources: Map<String, Long>) {
        val buffer = ByteArray(8192)
        for ((sha, bytes) in resources) {
            if (!matchesFile(File(folder, sha), bytes, sha, buffer)) throw OriginalMismatch()
        }
    }

    private fun verifyRefusalPreservesSnapshot(initial: Head) {
        connect { db ->
            val current = head(db)
            check(current.revision == initial.revision && current.descriptor.contentEquals(initial.descriptor)
                && current.resources == initial.resources
                && scalar(db, "SELECT count(*) FROM checkpoint_segment") == 111
                && scalar(db, "SELECT count(*) FROM sqlite_master WHERE name='fixture_reader'") == 0)
        }
        check(folder.listFiles().orEmpty().none { it.name.startsWith("verified-s2-") })
    }

    fun verify(render: (File, () -> Unit) -> String): String {
        val initial = connect(::head)
        val original = File(folder, initial.resources.keys.min())
        val payload = original.readBytes()
        val damaged = ByteArray(payload.size)
        check(!payload.contentEquals(damaged))
        original.writeBytes(damaged)
        try {
            val refused = runCatching { handoff { error("Damaged original reached the consumer") } }.exceptionOrNull()
            check(refused is OriginalMismatch)
            verifyRefusalPreservesSnapshot(initial)
            check(original.readBytes().contentEquals(damaged))
        } finally { original.writeBytes(payload) }
        val stageRefusal = runCatching {
            handoff(afterStage = { body ->
                RandomAccessFile(body, "rw").use { it.writeByte(0) }
                check(body.length() == 29_086_022L)
            }) { error("Damaged stage reached the consumer") }
        }.exceptionOrNull()
        check(stageRefusal is StagedBodyMismatch)
        verifyRefusalPreservesSnapshot(initial)
        verifyOriginals(initial.resources)
        val samples = JSONArray()
        fun sample(phase: String) {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            val runtime = Runtime.getRuntime()
            samples.put(JSONObject().put("phase", phase).put("pid", Process.myPid())
                .put("uptimeNs", SystemClock.elapsedRealtimeNanos()).put("totalPssKiB", info.totalPss)
                .put("javaUsedBytes", runtime.totalMemory() - runtime.freeMemory())
                .put("nativeAllocatedBytes", Debug.getNativeHeapAllocatedSize()))
        }
        sample("before-stage")
        val result = handoff(afterVerifiedStage = { sample("staged") }) { body ->
            val rendered = render(body) {
                sample("buffer-held")
                connect { db ->
                    check(eligible(db).isEmpty() && scalar(db, "SELECT count(*) FROM fixture_reader") == 16)
                }
            }
            sample("buffer-released")
            rendered
        }
        sample("reader-released")
        return JSONObject(result).put("memoryPhaseSamples", samples).put("resourcesPinnedWhileBufferHeld", 16)
            .put("damagedOriginalRefused", true).put("damagedStageRefused", true).toString()
    }

    private fun handoff(afterStage: (File) -> Unit = {}, afterVerifiedStage: () -> Unit = {},
                        render: (File) -> String): String {
        val body = File.createTempFile("verified-s2-", ".part", folder)
        try {
            val prepared = stage(body)
            afterStage(body)
            val bytes = ByteBuffer.wrap(prepared.descriptor).getLong(8)
            if (!matchesFile(body, bytes, expectedSha, ByteArray(chunkBytes))) throw StagedBodyMismatch()
            verifyOriginals(prepared.resources)
            afterVerifiedStage()
            connect { db ->
                transaction(db) {
                    // A replacement with the same count must fail before the consumer registers any pins.
                    val original = prepared.resources.keys.first()
                    val replacement = digest().digest("unrelated S2 attachment".encodeToByteArray()).hex()
                    db.execSQL("INSERT INTO resource VALUES(?,1)", arrayOf(replacement))
                    db.execSQL("UPDATE operation_resource SET sha256=? WHERE sha256=?", arrayOf(replacement, original))
                    val rejected = runCatching { head(db) }.exceptionOrNull()
                    check(rejected is IllegalStateException && rejected.message == "S2 resource manifest mismatch")
                    db.execSQL("UPDATE operation_resource SET sha256=? WHERE sha256=?", arrayOf(original, replacement))
                    db.execSQL("DELETE FROM resource WHERE sha256=?", arrayOf(replacement))
                    val current = head(db)
                    check(current.revision == prepared.revision && current.descriptor.contentEquals(prepared.descriptor)
                        && current.resources == prepared.resources)
                    db.execSQL("CREATE TABLE fixture_reader (owner TEXT NOT NULL, sha256 TEXT NOT NULL REFERENCES resource(sha256), PRIMARY KEY(owner,sha256))")
                    for (sha in current.resources.keys) {
                        db.execSQL("INSERT INTO fixture_reader VALUES(?,?)", arrayOf(owner, sha))
                    }
                }
            }
            // This catalog has one synthetic document and no history retention. Remove its file references
            // through another connection before the original host opens the attachment files.
            connect { db ->
                transaction(db) {
                    check(scalar(db, "SELECT count(*) FROM document") == 1)
                    db.execSQL("DELETE FROM operation_resource")
                    db.execSQL("DELETE FROM operation_manifest")
                    db.execSQL("DELETE FROM operation")
                    db.execSQL("DELETE FROM checkpoint_segment")
                    db.execSQL("DELETE FROM document")
                    check(eligible(db).isEmpty() && scalar(db, "SELECT count(*) FROM fixture_reader") == 16)
                }
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
                    check(it.moveToFirst() && it.getInt(0) == 0 && it.getInt(1) == 0 && it.getInt(2) == 0)
                }
                check(File(folder, "checkpoint.sqlite-wal").length() == 0L)
            }
            val receipt = JSONObject(render(body))
            check(receipt.getInt("releaseCallbacks") == 3)
            connect { db ->
                transaction(db) {
                    check(eligible(db).isEmpty())
                    check(db.delete("fixture_reader", "owner=?", arrayOf(owner)) == prepared.resources.size)
                    check(eligible(db) == prepared.resources.keys)
                    for ((sha, bytes) in prepared.resources) {
                        val asset = File(folder, sha)
                        check(asset.length() == bytes && digest().digest(asset.readBytes()).hex() == sha)
                    }
                }
            }
            return receipt.put("sqliteStagedBytes", body.length()).put("sqliteSegments", 111)
                .put("substitutedResourceRefused", true)
                .put("resourcesPinnedAfterCatalogRemoval", 16).put("walBytesBeforeHostOpen", 0)
                .put("resourcesEligibleAfterHostRelease", 16).toString()
        } finally {
            check(body.delete())
        }
    }
}
