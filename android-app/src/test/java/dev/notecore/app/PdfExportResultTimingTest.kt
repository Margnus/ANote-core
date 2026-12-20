package dev.notecore.app

import android.content.Intent
import android.os.Looper
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Direct deterministic completion injection; no real export/SAF worker or ART claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class PdfExportResultTimingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val generating = "正在生成 1 页标准合成 PDF…"
    private val cancelled = "导出已取消，原 PDF 和批注未更改，可重新导出"
    private val exported = "已导出 1 页标准合成 PDF，原 PDF 未更改"

    @Test fun staleAndDestroyedExportResultsCannotPublishOrClearCurrentSession() {
        val id = UUID.randomUUID().toString()
        val intent = Intent(context, PdfReaderActivity::class.java).apply {
            putExtra(PdfReaderActivity.EXTRA_ID, id)
            putExtra(PdfReaderActivity.EXTRA_TITLE, "Late result timing")
            putExtra(PdfReaderActivity.EXTRA_PAGE_COUNT, 1)
            putExtra(PdfReaderActivity.EXTRA_SHA256, "0".repeat(64))
        }
        val controller = Robolectric.buildActivity(PdfReaderActivity::class.java, intent)
            .create().start().resume()
        val activity = controller.get()
        var worker: ExecutorService? = null
        var destroyed = false

        fun startExport(): Long {
            val token = requireNotNull(activity.beginExportSession(1, PdfExportQuality.STANDARD))
            assertTrue(token > 0)
            assertFalse(activity.exportButton.isEnabled)
            assertEquals(generating, activity.annotationStatus.text.toString())
            return token
        }

        try {
            val workerField = PdfReaderActivity::class.java.getDeclaredField("worker").apply {
                isAccessible = true
            }
            worker = workerField.get(activity) as ExecutorService
            val first = startExport()
            assertFalse(activity.publishExportResult(
                first - 1, null, false, 1, PdfExportQuality.STANDARD))
            assertFalse(activity.publishExportResult(
                first - 1, PdfExportFailure.CANCELLED, true, 1, PdfExportQuality.STANDARD))
            assertEquals(generating, activity.annotationStatus.text.toString())
            assertFalse(activity.exportButton.isEnabled)

            assertTrue(activity.publishExportResult(
                first, PdfExportFailure.CANCELLED, true, 1, PdfExportQuality.STANDARD))
            assertEquals(cancelled, activity.annotationStatus.text.toString())
            assertTrue(activity.exportButton.isEnabled)

            val second = startExport()
            assertTrue(second > first)
            assertFalse(activity.publishExportResult(
                first, null, false, 1, PdfExportQuality.STANDARD))
            assertFalse(activity.publishExportResult(
                first, PdfExportFailure.CANCELLED, true, 1, PdfExportQuality.STANDARD))
            assertFalse(activity.publishExportResult(
                first, null, true, 1, PdfExportQuality.STANDARD))
            assertEquals(generating, activity.annotationStatus.text.toString(),
                         "An old success/failure overwrote the newer export")
            assertFalse(activity.exportButton.isEnabled,
                        "An old result cleared the newer export's busy state")

            assertTrue(activity.publishExportResult(
                second, null, false, 1, PdfExportQuality.STANDARD))
            assertEquals(exported, activity.annotationStatus.text.toString())
            assertTrue(activity.exportButton.isEnabled)

            startExport()
            controller.destroy()
            destroyed = true
            shadowOf(Looper.getMainLooper()).idle()
            val closedToken = activity.currentExportToken
            val statusAtClose = activity.annotationStatus.text.toString()
            assertFalse(activity.publishExportResult(
                closedToken, null, false, 1, PdfExportQuality.STANDARD),
                        "Destroyed activity accepted a success bearing the current token")
            assertFalse(activity.publishExportResult(
                closedToken, PdfExportFailure.CANCELLED, true, 1, PdfExportQuality.STANDARD),
                        "Destroyed activity accepted a failure bearing the current token")
            assertFalse(activity.exportButton.isEnabled,
                        "Rejected destroyed results cleared the export busy state")
            assertEquals(statusAtClose, activity.annotationStatus.text.toString())
            assertEquals(generating, statusAtClose)
        } finally {
            if (!destroyed) controller.destroy()
            worker?.let {
                assertTrue(it.awaitTermination(5, TimeUnit.SECONDS),
                           "PDF worker did not stop after activity destruction")
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
