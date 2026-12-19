package dev.notecore.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal object PdfPreviewHostChecks {
    fun verify(instrumentation: Instrumentation, host: Activity): String {
        val context = host
        val root = File(context.cacheDir, "pdf-preview-check-${UUID.randomUUID()}")
        check(root.mkdirs())
        val libraryDirectory = File(context.filesDir, "pdf-library")
        val store = PdfLibraryStore(context, libraryDirectory)
        val source = File(root, "crop-rotations.pdf")
        instrumentation.context.assets.open("pdf/crop-rotations.pdf").use { input ->
            source.outputStream().use { output -> input.copyTo(output) }
        }
        val sourceHashBefore = sha256(source)
        val existingRecords = store.list()
        val existingCount = existingRecords.size
        val uniqueTitle = "pdf-host-${UUID.randomUUID()}"
        val record = store.import(Uri.fromFile(source), "$uniqueTitle.pdf")
        check(record.pageCount == 4) { "Expected four PDF pages, got ${record.pageCount}" }
        check(record.sha256 == sourceHashBefore)
        check(record.title == uniqueTitle)
        check(sha256(source) == sourceHashBefore) { "Import modified the original" }
        check(store.list().any { it == record })
        check(File(libraryDirectory, "${record.id}.pdf").length() == source.length())

        val damaged = File(root, "damaged.pdf").apply { writeText("%PDF-1.7 definitely not a page tree") }
        expectFailure(PdfImportFailure.INVALID) { store.import(Uri.fromFile(damaged), "damaged.pdf") }
        val encrypted = File(root, "password-aes256.pdf")
        instrumentation.context.assets.open("pdf/password-aes256.pdf").use { input ->
            encrypted.outputStream().use { output -> input.copyTo(output) }
        }
        expectFailure(PdfImportFailure.ENCRYPTED) { store.import(Uri.fromFile(encrypted), "password-aes256.pdf") }
        expectFailure(PdfImportFailure.SOURCE_UNAVAILABLE) {
            store.import(Uri.fromFile(File(root, "missing.pdf")), "missing.pdf")
        }
        check(store.list().size == existingCount + 1) { "Failed imports became visible rows" }
        check(store.list().containsAll(existingRecords)) { "Existing PDF records changed" }
        check(!File(libraryDirectory, "${record.id}.import").exists())

        val entry = findButton(host.findViewById(android.R.id.content), "PDF 笔记（internal）")
            ?: error("PDF library entry not found")
        val monitor = Instrumentation.ActivityMonitor(PdfLibraryActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        instrumentation.runOnMainSync { entry.performClick() }
        val library = monitor.waitForActivityWithTimeout(5000) as? PdfLibraryActivity
            ?: error("PDF library did not open")
        try {
            listOf(
                damaged to PdfImportFailure.INVALID,
                encrypted to PdfImportFailure.ENCRYPTED,
                File(root, "missing.pdf") to PdfImportFailure.SOURCE_UNAVAILABLE,
            ).forEach { (sourceFile, failure) ->
                instrumentation.runOnMainSync {
                    library.handleImportResult(
                        Activity.RESULT_OK, Intent().setData(Uri.fromFile(sourceFile)))
                }
                val expected = PdfLibraryStore.message(failure)
                awaitMain(instrumentation, library) { library.statusView.text.toString() == expected }
            }
            check(store.list().size == existingCount + 1) { "Visible failed import created a row" }
            check(store.list().containsAll(existingRecords)) { "Existing PDF records changed during UI failures" }

            var recordButton: Button? = null
            awaitMain(instrumentation, library) {
                recordButton = findButtonByDescription(library.entries, "打开 PDF：$uniqueTitle")
                recordButton != null
            }
            val readerMonitor = Instrumentation.ActivityMonitor(PdfReaderActivity::class.java.name, null, false)
            instrumentation.addMonitor(readerMonitor)
            instrumentation.runOnMainSync { requireNotNull(recordButton).performClick() }
            val reader = readerMonitor.waitForActivityWithTimeout(5000) as? PdfReaderActivity
                ?: error("PDF reader did not open from library record")
            try {
                awaitRender(instrumentation, reader, 1)
                checkMain(instrumentation) { reader.pageLabel.text.toString() == "1/4" }
                instrumentation.runOnMainSync {
                    reader.nextButton.performClick()
                    reader.nextButton.performClick()
                }
                awaitRender(instrumentation, reader, 3)
                checkMain(instrumentation) { reader.pageLabel.text.toString() == "3/4" }
                checkMain(instrumentation) { reader.nextButton.isEnabled }
                instrumentation.runOnMainSync { reader.previousButton.performClick() }
                awaitRender(instrumentation, reader, 2)
                checkMain(instrumentation) { reader.pageLabel.text.toString() == "2/4" }
                instrumentation.runOnMainSync {
                    val before = reader.imageView.drawable
                    val stale = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    val accepted = reader.publishRendered(0, 0, stale)
                    check(!accepted && stale.isRecycled) { "Stale page-1 bitmap was accepted" }
                    check(reader.imageView.drawable === before) { "Stale page-1 bitmap replaced page 2" }
                    check(reader.renderStatus.text.toString() == "第 2 页已渲染")
                }
                instrumentation.runOnMainSync {
                    reader.nextButton.performClick()
                    check(reader.imageView.drawable == null) {
                        "Old page remained visible while page 3 was loading"
                    }
                }
                awaitRender(instrumentation, reader, 3)
                instrumentation.runOnMainSync { reader.nextButton.performClick() }
                awaitRender(instrumentation, reader, 4)
                checkMain(instrumentation) { !reader.nextButton.isEnabled && reader.previousButton.isEnabled }
                instrumentation.runOnMainSync { reader.previousButton.performClick() }
                awaitRender(instrumentation, reader, 3)
            } finally {
                instrumentation.runOnMainSync { reader.finish() }
                instrumentation.removeMonitor(readerMonitor)
            }
        } finally {
            instrumentation.runOnMainSync { library.finish() }
            instrumentation.removeMonitor(monitor)
        }
        check(File(libraryDirectory, "${record.id}.json").delete()) { "Cannot remove test PDF metadata" }
        check(File(libraryDirectory, "${record.id}.pdf").delete()) { "Cannot remove test PDF copy" }
        root.deleteRecursively()
        return JSONObject().apply {
            put("source_sha256", sourceHashBefore)
            put("imported_pages", record.pageCount)
            put("original_unchanged", true)
            put("failed_imports_visible", 0)
            put("damaged_rejected", PdfImportFailure.INVALID.name)
            put("encrypted_rejected", PdfImportFailure.ENCRYPTED.name)
            put("missing_rejected", PdfImportFailure.SOURCE_UNAVAILABLE.name)
            put("failures_visible_in_library", true)
            put("stale_render_rejected", true)
            put("reader_pages_verified", "1-2-3-4")
            put("scope", "actual Android PdfRenderer, private copy store and visible failure UI; system picker selection and annotation/export not asserted")
        }.toString()
    }

    private fun expectFailure(expected: PdfImportFailure, action: () -> Unit) {
        try {
            action()
            error("Expected PDF import failure $expected")
        } catch (failure: PdfImportException) {
            check(failure.failure == expected) { "Expected $expected, got ${failure.failure}" }
        }
    }

    private fun awaitRender(instrumentation: Instrumentation, reader: PdfReaderActivity, page: Int) {
        awaitMain(instrumentation, reader) {
            reader.pageLabel.text.toString() == "$page/4" &&
                reader.renderStatus.text.toString() == "第 $page 页已渲染"
        }
    }

    private fun awaitMain(instrumentation: Instrumentation, activity: Activity, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            var matches = false
            instrumentation.runOnMainSync {
                matches = !activity.isDestroyed && condition()
            }
            if (matches) return
            SystemClock.sleep(50)
        }
        error("Timed out waiting for PDF UI; activity destroyed=${activity.isDestroyed}")
    }

    private fun checkMain(instrumentation: Instrumentation, condition: () -> Boolean) {
        instrumentation.runOnMainSync { check(condition()) }
    }

    private fun findButton(view: View, text: String): Button? {
        if (view is Button && view.text == text) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findButton(view.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }

    private fun findButtonByDescription(view: View, description: String): Button? {
        if (view is Button && view.contentDescription == description) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findButtonByDescription(view.getChildAt(index), description)?.let { return it }
            }
        }
        return null
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
