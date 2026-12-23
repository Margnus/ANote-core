package dev.notecore.app.storage

import dev.notecore.storage.SavePhase
import dev.notecore.storage.Sha256Digest
import dev.notecore.storage.StorageClock
import dev.notecore.storage.UnifiedStoreCoordinator
import dev.notecore.storage.UnifiedStorageSchema
import java.io.File
import java.security.MessageDigest

internal object AndroidUnifiedStoreFactory {
    private val HEX = "0123456789abcdef".toCharArray()

    val sha256: Sha256Digest = Sha256Digest { bytes ->
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        String(out)
    }

    fun open(
        directory: File,
        fileName: String = UnifiedStorageSchema.DATABASE_FILE_NAME,
        clock: StorageClock = StorageClock(System::currentTimeMillis),
        faultHook: (SavePhase) -> Unit = {}
    ): UnifiedStoreCoordinator {
        val connection = AndroidUnifiedSqlDatabase(File(directory, fileName))
        val coordinator = UnifiedStoreCoordinator(
            connection = connection,
            hasher = sha256,
            clock = clock,
            faultHook = faultHook
        )
        coordinator.openAndInitialize()
        return coordinator
    }
}
