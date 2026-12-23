package dev.notecore.app

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import dev.notecore.app.storage.ContentAddressedImageStore
import dev.notecore.canvas.prototype.PointerPhase
import dev.notecore.document.ImageFormatKind
import dev.notecore.document.ImageOrderSessionFacade
import dev.notecore.document.TextBoxSessionFacade
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class ImageZOrderMvpAndroidTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(done(), "Timed out waiting for NoteStore")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun closeCleanly(store: NoteStore) {
        assertEquals(StoreRetirementRequest.STARTED, store.beginOwnerRetirement())
        until { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
    }

    private fun makePngBytes(width: Int, height: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { out ->
            assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            bmp.recycle()
            out.toByteArray()
        }
    }

    private fun makeJpegWithExifOrientation(orientation: Int): ByteArray {
        // Minimal valid JPEG SOI + APP1 Exif (big-endian, tag 0x0112 = orientation) + EOI
        val tiff = byteArrayOf(
            'M'.code.toByte(), 'M'.code.toByte(), 0x00, 0x2A,
            0x00, 0x00, 0x00, 0x08, // IFD0 offset = 8
            0x00, 0x01,             // 1 entry
            0x01, 0x12,             // tag: Orientation
            0x00, 0x03,             // type: SHORT
            0x00, 0x00, 0x00, 0x01, // count: 1
            ((orientation ushr 8) and 0xFF).toByte(), (orientation and 0xFF).toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00  // next IFD = 0
        )
        val app1Len = 2 + 6 + tiff.size
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())) // SOI
            write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (app1Len ushr 8).toByte(), (app1Len and 0xFF).toByte()))
            write("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
            write(tiff)
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte())) // EOI
        }.toByteArray()
    }

    @Test
    fun parsesJpegExifOrientation6AndRejectsCorruptOrientation() {
        assertEquals(6, ContentAddressedImageStore.parseJpegExifOrientation(makeJpegWithExifOrientation(6)))
        assertEquals(3, ContentAddressedImageStore.parseJpegExifOrientation(makeJpegWithExifOrientation(3)))
        assertEquals(1, ContentAddressedImageStore.parseJpegExifOrientation(makeJpegWithExifOrientation(99)))
    }

    @Test
    fun importPngSaveReopenMixedZOrderAndUndo() {
        val dir = Files.createTempDirectory("img-zorder-mvp-").toFile()
        val store = ContentAddressedImageStore(dir)
        val noteStore = NoteStore.isolated(context, dir, useSqlite = true)
        try {
            val pngBytes = makePngBytes(120, 80)
            val meta = store.importBytes(pngBytes)
            assertEquals(ImageFormatKind.PNG, meta.format)
            assertEquals(120, meta.pixelWidth)
            assertEquals(80, meta.pixelHeight)
            assertEquals(1, meta.exifOrientation)
            assertTrue(store.resourceFile(meta.sha256).isFile)

            val note = noteStore.create()
            assertTrue(note.offerRealBatch(PointerPhase.DOWN, 1000L, doubleArrayOf(5.0), doubleArrayOf(5.0), floatArrayOf(0.5f), longArrayOf(1000L)).admitted)
            assertTrue(note.offerRealBatch(PointerPhase.UP, 2000L, doubleArrayOf(60.0), doubleArrayOf(60.0), floatArrayOf(0.5f), longArrayOf(2000L)).admitted)
            val strokeId = note.strokeId(0)
            val textId = assertNotNull(TextBoxSessionFacade.createTextBox(note, 10.0, 10.0, text = "混排图注"))
            val imgId = assertNotNull(
                ImageOrderSessionFacade.insertImage(
                    note, meta.sha256, meta.byteCount, meta.format,
                    meta.pixelWidth, meta.pixelHeight, meta.exifOrientation,
                    topLeftX = 20.0, topLeftY = 20.0, maxDisplayWidth = 280.0
                )
            )

            assertEquals(listOf(strokeId, textId, imgId), ImageOrderSessionFacade.pageDrawOrder(note))
            assertTrue(ImageOrderSessionFacade.sendToBack(note, imgId))
            assertEquals(listOf(imgId, strokeId, textId), ImageOrderSessionFacade.pageDrawOrder(note))
            assertNull(ImageOrderSessionFacade.hitTestImage(note, 500.0, 500.0))

            var saved = false
            assertTrue(noteStore.save(note.captureRecovery()) { _, failure ->
                assertNull(failure); saved = true
            })
            until { saved && noteStore.ownerRetirementStatus().pendingWrites == 0 }
            assertTrue(noteStore.releaseActive(note))
            closeCleanly(noteStore)

            val reopenedStore = NoteStore.isolated(context, dir, useSqlite = true)
            try {
                var reopened: OpenedDocument? = null
                reopenedStore.open(note.documentId) { doc, failure ->
                    assertNull(failure); reopened = doc
                }
                until { reopened != null }
                val adopted = reopenedStore.adopt(assertNotNull(reopened))
                assertEquals(listOf(imgId, strokeId, textId), ImageOrderSessionFacade.pageDrawOrder(adopted))
                val loadedImg = assertNotNull(ImageOrderSessionFacade.findImage(adopted, imgId))
                assertEquals(meta.sha256, loadedImg.sha256)
                assertTrue(abs((loadedImg.bounds.right - loadedImg.bounds.left) - 120.0) < 1e-6)
                assertTrue(reopenedStore.releaseActive(adopted))
            } finally {
                closeCleanly(reopenedStore)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
