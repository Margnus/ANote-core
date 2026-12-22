package dev.notecore.app

import android.content.Context
import android.database.sqlite.SQLiteException
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Only damages a freshly created no-backup fixture. Never opens the user's library. */
internal object SqliteCorruptOpenChecks {
    fun verify(context: Context): String {
        val directory = File(context.noBackupFilesDir, "corrupt-open-" + UUID.randomUUID())
        check(directory.mkdir())
        val file = File(directory, "test.sqlite")
        val database = AlphaNoteDatabase(file)
        try {
            val id = "fixture"
            val previous = "previous".toByteArray()
            val current = "current".toByteArray()
            check(database.save(id, "Previous", 1, previous))
            check(database.save(id, "Current", 2, current))
            database.close()
            check(database.load(id)!!.checkpoint.contentEquals(current))
            check(database.loadPrevious(id)!!.checkpoint.contentEquals(previous))
            database.close()

            // Invalidate the SQLite signature, leaving both generations in the file.
            RandomAccessFile(file, "rw").use { it.writeByte(0) }
            val damaged = file.readBytes()
            repeat(2) { attempt ->
                val failure = runCatching {
                    if (attempt == 0) database.rows(NoteListScope.ACTIVE, 2)
                    else database.save(id, "Late", 3, "late".toByteArray())
                }.exceptionOrNull()
                database.close()
                val intact = file.isFile && file.readBytes().contentEquals(damaged)
                check(failure is SQLiteException && intact) {
                    "attempt=$attempt failure=${failure?.javaClass?.simpleName} original_preserved=$intact"
                }
            }
            return "generations=2 refused=2 original_preserved=true"
        } finally {
            database.close()
            directory.deleteRecursively()
        }
    }
}
