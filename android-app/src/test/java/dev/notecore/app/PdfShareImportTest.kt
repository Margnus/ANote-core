package dev.notecore.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class PdfShareImportTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun shareParserAcceptsSinglePdfStreamOnly() {
        val uri = Uri.parse("content://example.provider/document/1.pdf")
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
        assertEquals(uri, PdfShareIntents.uri(send))
        assertEquals(uri, PdfShareIntents.uri(Intent(send).setType("application/pdf; charset=utf-8")))
        assertNull(PdfShareIntents.uri(Intent(send).setType("image/png")))
        assertNull(PdfShareIntents.uri(Intent(Intent.ACTION_VIEW).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)))
        assertNull(PdfShareIntents.uri(Intent(Intent.ACTION_SEND).setType("application/pdf")))
    }

    @Test
    fun rejectsNonContentMalformedAndMultipleStreams() {
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf")
        for (uri in listOf("file:///sample.pdf", "content:///no-provider", "https://example.org/test.pdf")) {
            assertNull(PdfShareIntents.uri(Intent(send).putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))))
        }
        assertNull(PdfShareIntents.uri(Intent(send).putExtra(Intent.EXTRA_STREAM, Bundle())))
        val single = Uri.parse("content://example.provider/test.pdf")
        val multi = Intent(send).putExtra(Intent.EXTRA_STREAM, single)
        multi.clipData = android.content.ClipData.newRawUri("one", single).apply {
            addItem(android.content.ClipData.Item(Uri.parse("content://example.provider/other.pdf")))
        }
        assertNull(PdfShareIntents.uri(multi))
    }

    @Test
    fun manifestRegistersPdfShareTarget() {
        val intent = Intent(Intent.ACTION_SEND).setType("application/pdf")
        val matches = context.packageManager.queryIntentActivities(intent, 0)
        assertTrue(matches.any {
            it.activityInfo.packageName == context.packageName &&
                it.activityInfo.name == PdfLibraryActivity::class.java.name
        })
    }

    @Test
    fun sharedPdfUsesImportFailurePathAndLeavesNoStagingFile() {
        val uri = Uri.parse("content://example.provider/unreadable.pdf")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            throw FileNotFoundException("simulated missing provider")
        }
        val intent = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
        val controller = Robolectric.buildActivity(PdfLibraryActivity::class.java, intent)
            .create().start().resume()
        try {
            val activity = controller.get()
            await { activity.statusView.text.toString() == "无法读取所选 PDF，原文件未修改" }
            val directory = File(context.filesDir, "pdf-library")
            assertFalse(directory.listFiles()?.any { it.name.endsWith(".import") } == true)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun recreatedActivityDoesNotReplayOriginalShareIntent() {
        val opens = AtomicInteger(0)
        val uri = Uri.parse("content://example.provider/recreated.pdf")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            opens.incrementAndGet()
            throw FileNotFoundException("must not be opened during recreation")
        }
        val intent = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
        val controller = Robolectric.buildActivity(PdfLibraryActivity::class.java, intent)
            .create(Bundle()).start().resume()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(200)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, opens.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun await(predicate: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!predicate() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(predicate(), "PDF import worker/main delivery timed out")
    }
}
