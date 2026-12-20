package dev.notecore.app

/**
 * Single-export ownership shared by worker cancellation and main-thread publication.
 * Main-thread callbacks call [finish]; worker threads only query [isActive].
 */
internal class PdfExportOwnership {
    @Volatile
    private var activeToken: Long? = null

    @Volatile
    private var destroyed = false

    private var nextToken = 0L

    val inProgress: Boolean get() = activeToken != null

    @Synchronized
    fun begin(): Long? {
        if (destroyed || activeToken != null) return null
        nextToken++
        activeToken = nextToken
        return nextToken
    }

    fun isActive(token: Long): Boolean = !destroyed && activeToken == token

    @Synchronized
    fun finish(token: Long): Boolean {
        if (!isActive(token)) return false
        activeToken = null
        return true
    }

    @Synchronized
    fun destroy() {
        destroyed = true
        activeToken = null
    }
}
