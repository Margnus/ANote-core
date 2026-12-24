package dev.notecore.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import org.json.JSONArray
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
        val marker = File(context.cacheDir, "d04-pdf-host-reopen")
        val prior = if (marker.isFile) {
            val previous = existingRecords.single { it.id == marker.readText() }
            val head = store.open(previous.id, previous.sha256, previous.pageCount)
            check(head.revision == 1L && previous.sha256 == sourceHashBefore)
            val pages = store.codec.decode(previous.id, previous.sha256, previous.pageCount, head.checkpoint.annotations)
            check(pages.map { it.size } == listOf(0, 0, 1, 1))
            previous.id
        } else null
        lateinit var exportObservations: JSONObject
        val uniqueTitle = "pdf-host-${UUID.randomUUID()}"
        val record = store.import(Uri.fromFile(source), "$uniqueTitle.pdf")
        check(record.pageCount == 4) { "Expected four PDF pages, got ${record.pageCount}" }
        check(record.sha256 == sourceHashBefore)
        check(record.title == uniqueTitle)
        check(sha256(source) == sourceHashBefore) { "Import modified the original" }
        check(store.list().any { it == record })
        check(File(libraryDirectory, "${record.id}.pdf").length() == source.length())

        check(store.open(record.id, record.sha256, record.pageCount).revision == 0L)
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
            var readerMonitor = Instrumentation.ActivityMonitor(PdfReaderActivity::class.java.name, null, false)
            instrumentation.addMonitor(readerMonitor)
            instrumentation.runOnMainSync { requireNotNull(recordButton).performClick() }
            var reader = readerMonitor.waitForActivityWithTimeout(5000) as? PdfReaderActivity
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

                drawAnnotation(instrumentation, reader, 0.25f, 0.35f, 0.65f, 0.55f)
                checkMain(instrumentation) {
                    reader.pageStrokeCount == 1 && reader.hasUnsavedAnnotations &&
                        reader.saveButton.isEnabled
                }
                instrumentation.runOnMainSync { reader.nextButton.performClick() }
                awaitRender(instrumentation, reader, 4)
                checkMain(instrumentation) { reader.pageStrokeCount == 0 }
                drawAnnotation(instrumentation, reader, 0.30f, 0.40f, 0.60f, 0.60f)
                instrumentation.runOnMainSync { reader.previousButton.performClick() }
                awaitRender(instrumentation, reader, 3)
                checkMain(instrumentation) { reader.pageStrokeCount == 1 }

                instrumentation.removeMonitor(readerMonitor)
                val recreationMonitor = Instrumentation.ActivityMonitor(
                    PdfReaderActivity::class.java.name, null, false)
                instrumentation.addMonitor(recreationMonitor)
                readerMonitor = recreationMonitor
                instrumentation.runOnMainSync { reader.recreate() }
                reader = recreationMonitor.waitForActivityWithTimeout(5000) as? PdfReaderActivity
                    ?: error("PDF reader did not recreate")
                awaitRender(instrumentation, reader, 3)
                checkMain(instrumentation) {
                    reader.pageLabel.text.toString() == "3/4" &&
                        reader.pageStrokeCount == 1 && reader.hasUnsavedAnnotations &&
                        reader.saveButton.isEnabled
                }

                fun reload() = store.open(record.id, record.sha256, record.pageCount)
                val previous = reload()
                val copy = store.file(record.id)
                val held = File(root, "held.pdf")
                check(copy.renameTo(held))
                try {
                    instrumentation.runOnMainSync { reader.saveButton.performClick() }
                    awaitMain(instrumentation, reader) {
                        reader.hasUnsavedAnnotations && reader.pageStrokeCount == 1 &&
                            reader.annotationStatus.text.toString() == "批注保存失败，当前笔迹仍保留，请重试"
                    }
                } finally {
                    check(held.renameTo(copy))
                }
                check(reload() == previous)
                instrumentation.runOnMainSync { reader.saveButton.performClick() }
                awaitMain(instrumentation, reader) {
                    !reader.hasUnsavedAnnotations && reader.annotationStatus.text.toString() == "批注已保存 · 共 2 笔"
                }
                val saved = reload()
                check(saved.revision == previous.revision + 1)
                val annotationJson = JSONObject(saved.checkpoint.annotations)
                check(annotationJson.getInt("schema") == 1)
                check(annotationJson.getString("id") == record.id)
                check(annotationJson.getString("source_sha256") == record.sha256)
                check(annotationJson.getInt("page_count") == 4)
                check(annotationJson.getJSONArray("pages").length() == 2)
                fun savedStroke(pageIndex: Int): JSONObject {
                    val pages = annotationJson.getJSONArray("pages")
                    for (index in 0 until pages.length()) {
                        val page = pages.getJSONObject(index)
                        if (page.getInt("page_index") == pageIndex) {
                            return page.getJSONArray("strokes").getJSONObject(0)
                        }
                    }
                    error("Missing saved stroke for page index $pageIndex")
                }
                fun assertEndpoint(stroke: JSONObject, pointIndex: Int, x: Double, y: Double) {
                    val point = stroke.getJSONArray("points").getJSONArray(pointIndex)
                    check(kotlin.math.abs(point.getDouble(0) - x) < 0.002) {
                        "X mapping mismatch at $pointIndex: ${point.getDouble(0)} != $x"
                    }
                    check(kotlin.math.abs(point.getDouble(1) - y) < 0.002) {
                        "Y mapping mismatch at $pointIndex: ${point.getDouble(1)} != $y"
                    }
                }
                val thirdPageStroke = savedStroke(2)
                val fourthPageStroke = savedStroke(3)
                check(thirdPageStroke.getString("color") == "#1D4ED8")
                check(thirdPageStroke.getDouble("width") == 0.012)
                assertEndpoint(thirdPageStroke, 0, 0.25, 0.35)
                assertEndpoint(thirdPageStroke,
                    thirdPageStroke.getJSONArray("points").length() - 1, 0.65, 0.55)
                assertEndpoint(fourthPageStroke, 0, 0.30, 0.40)
                assertEndpoint(fourthPageStroke,
                    fourthPageStroke.getJSONArray("points").length() - 1, 0.60, 0.60)
                check(store.list().any { it == record }) {
                    "Annotation JSON was mistaken for PDF metadata after save"
                }
                check(sha256(File(libraryDirectory, "${record.id}.pdf")) == sourceHashBefore) {
                    "Saving annotations modified the private PDF copy"
                }
                exportObservations = PdfExportHostChecks.verify(
                    root = root,
                    source = File(libraryDirectory, "${record.id}.pdf"),
                    record = record,
                    pages = store.codec.decode(record.id, record.sha256, record.pageCount, saved.checkpoint.annotations).toList(),
                )

                instrumentation.runOnMainSync { reader.finish() }
                instrumentation.removeMonitor(readerMonitor)
                val reopenMonitor = Instrumentation.ActivityMonitor(PdfReaderActivity::class.java.name, null, false)
                instrumentation.addMonitor(reopenMonitor)
                instrumentation.runOnMainSync { requireNotNull(recordButton).performClick() }
                val reopened = reopenMonitor.waitForActivityWithTimeout(5000) as? PdfReaderActivity
                    ?: error("PDF reader did not reopen after annotation save")
                try {
                    awaitRender(instrumentation, reopened, 1)
                    instrumentation.runOnMainSync { reopened.nextButton.performClick() }
                    awaitRender(instrumentation, reopened, 2)
                    instrumentation.runOnMainSync { reopened.nextButton.performClick() }
                    awaitRender(instrumentation, reopened, 3)
                    checkMain(instrumentation) { reopened.pageStrokeCount == 1 }
                    instrumentation.runOnMainSync { reopened.nextButton.performClick() }
                    awaitRender(instrumentation, reopened, 4)
                    checkMain(instrumentation) { reopened.pageStrokeCount == 1 }
                } finally {
                    instrumentation.runOnMainSync { reopened.finish() }
                    instrumentation.removeMonitor(reopenMonitor)
                }

                check(copy.renameTo(held))
                val damagedBytes = held.readBytes().also { it[0] = 0 }
                copy.writeBytes(damagedBytes)
                val guardedMonitor = Instrumentation.ActivityMonitor(
                    PdfReaderActivity::class.java.name, null, false)
                instrumentation.addMonitor(guardedMonitor)
                instrumentation.runOnMainSync { requireNotNull(recordButton).performClick() }
                val guarded = guardedMonitor.waitForActivityWithTimeout(5000) as? PdfReaderActivity
                    ?: error("PDF reader did not open with corrupt source")
                try {
                    awaitMain(instrumentation, guarded) {
                        !guarded.saveButton.isEnabled &&
                            guarded.annotationStatus.text.toString() ==
                            "批注读取失败或与 PDF 不匹配；为避免覆盖，暂不能编辑"
                    }
                    check(copy.readBytes().contentEquals(damagedBytes))
                } finally {
                    check(held.renameTo(copy))
                    instrumentation.runOnMainSync { guarded.finish() }
                    instrumentation.removeMonitor(guardedMonitor)
                }
            } finally {
                instrumentation.runOnMainSync { reader.finish() }
                instrumentation.removeMonitor(readerMonitor)
            }
        } finally {
            instrumentation.runOnMainSync { library.finish() }
            instrumentation.removeMonitor(monitor)
        }
        verifyAnnotationValidation(root, record)
        verifyMigration(context, root, record, source)
        marker.writeText(record.id)
        check(!store.codec.file(record.id).exists())
        check(!File(libraryDirectory, "${record.id}.json").exists())
        check(sha256(store.file(record.id)) == sourceHashBefore)
        root.deleteRecursively()
        return JSONObject().apply {
            put("previous_process_document", prior)
            put("document", record.id)
            put("legacy_migration_retry", true)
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
            put("annotation_pages_verified", "3 and 4; one normalized stroke each")
            put("annotation_save_failure_retry", true)
            put("annotation_reopen_verified", true)
            put("annotation_validation_rejected", "binding, duplicate page, bounds, style, malformed JSON")
            put("corrupt_annotations_not_overwritten", true)
            put("pdf_copy_unchanged_by_annotation_save", true)
            put("composite_export", exportObservations)
            put("scope", "actual Android PdfRenderer, MotionEvent annotation dispatch, private copy/annotation stores and visible failure UI; real system picker/process restart and export are covered separately or not asserted")
        }.toString()
    }

    private fun verifyMigration(context: Activity, root: File, record: PdfDocumentRecord, source: File) {
        val directory = File(root, "legacy").apply { check(mkdirs()) }
        val notes = File(root, "notes")
        val store = PdfLibraryStore(context, directory, notes)
        val id = record.id
        val pdf = source.copyTo(File(directory, "$id.pdf"))
        val metadata = File(directory, "$id.json")
        val json = JSONObject().put("schema", 1).put("id", id).put("title", record.title)
            .put("sha256", record.sha256).put("pageCount", record.pageCount)
            .put("byteCount", record.byteCount).put("importedAt", record.importedAt)
        metadata.writeText(json.toString())
        val ink = store.codec.file(id)
        val pages = List(record.pageCount) { listOf(PdfInkStroke(mutableListOf(PdfInkPoint(0.2, 0.4)))) }
        val encoded = store.codec.encode(id, record.sha256, record.pageCount, pages)
        fun open() = store.open(id, record.sha256, record.pageCount)
        ink.writeText(encoded.replace(id, UUID.randomUUID().toString()))
        val rejected = sha256(ink)
        check(runCatching { open() }.isFailure && sha256(ink) == rejected)
        ink.writeText(encoded)
        metadata.writeText(json.put("pageCount", 3).toString())
        check(runCatching { open() }.isFailure)
        metadata.writeText(json.put("pageCount", record.pageCount).toString())
        val originals = listOf(pdf, metadata, ink).map(::sha256)
        val migrated = open()
        check(migrated.revision == 0L && migrated.checkpoint.annotations == encoded)
        val empty = List(record.pageCount) { emptyList<PdfInkStroke>() }
        val updated = store.save(migrated, empty)
        check(store.save(migrated, empty) == updated && updated.revision == 1L)
        check(runCatching { store.save(migrated, pages) }.isFailure)
        check(PdfLibraryStore(context, directory, notes).open(id, record.sha256, record.pageCount) == updated)
        check(store.list() == listOf(record))
        check(listOf(pdf, metadata, ink).map(::sha256) == originals)
    }

    private fun verifyAnnotationValidation(root: File, record: PdfDocumentRecord) {
        val directory = File(root, "annotation-validation").apply { check(mkdirs()) }
        val store = PdfAnnotationStore(directory)
        val target = store.file(record.id)
        fun page(
            index: Any = 0,
            color: Any = "#1D4ED8",
            width: Any = 0.012,
            x: Any = 0.2,
        ): JSONObject {
            val point = JSONArray().put(x).put(0.4)
            val stroke = JSONObject()
                .put("color", color)
                .put("width", width)
                .put("points", JSONArray().put(point))
            return JSONObject()
                .put("page_index", index)
                .put("strokes", JSONArray().put(stroke))
        }
        fun encoded(
            id: String = record.id,
            sha256: String = record.sha256,
            pageCount: Any = record.pageCount,
            schema: Any = 1,
            pages: JSONArray,
        ): String = JSONObject()
            .put("schema", schema)
            .put("id", id)
            .put("source_sha256", sha256)
            .put("page_count", pageCount)
            .put("pages", pages)
            .toString()

        val validPage = page()
        target.writeText(encoded(pages = JSONArray().put(validPage)))
        check(store.load(record).sumOf { it.size } == 1) { "Valid annotation was rejected" }

        val invalid = listOf(
            encoded(id = UUID.randomUUID().toString(), pages = JSONArray().put(validPage)),
            encoded(sha256 = "0".repeat(64), pages = JSONArray().put(validPage)),
            encoded(pageCount = 3, pages = JSONArray().put(validPage)),
            encoded(pages = JSONArray().put(validPage).put(validPage)),
            encoded(pages = JSONArray().put(page(x = 1.2))),
            encoded(pages = JSONArray().put(page(color = "#000000"))),
            encoded(pages = JSONArray().put(page(width = 0.02))),
            encoded(pages = JSONArray().put(page(width = "0.012"))),
            encoded(schema = 1.9, pages = JSONArray().put(validPage)),
            encoded(pageCount = "4", pages = JSONArray().put(validPage)),
            encoded(pages = JSONArray().put(page(index = -0.9))),
            encoded(pages = JSONArray().put(page(x = "0.2"))),
            encoded(pages = JSONArray().put(validPage)) + "{}",
            encoded(pages = JSONArray().put(validPage)) + "// trailing comment",
            encoded(pages = JSONArray().put(validPage)) + "/* trailing comment */",
            encoded(pages = JSONArray().put(validPage)) + "# trailing comment",
            encoded(pages = JSONArray().put(validPage)) + "\u0000{}",
            "{not json",
        )
        for (payload in invalid) {
            target.writeText(payload)
            var rejected = false
            try {
                store.load(record)
            } catch (_: Exception) {
                rejected = true
            }
            check(rejected) { "Invalid annotation data was accepted: $payload" }
        }
        check(target.delete())
        directory.deleteRecursively()
    }

    private fun expectFailure(expected: PdfImportFailure, action: () -> Unit) {
        try {
            action()
            error("Expected PDF import failure $expected")
        } catch (failure: PdfImportException) {
            check(failure.failure == expected) { "Expected $expected, got ${failure.failure}" }
        }
    }

    private fun drawAnnotation(
        instrumentation: Instrumentation,
        reader: PdfReaderActivity,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
    ) {
        instrumentation.runOnMainSync {
            val overlay = reader.annotationOverlay
            val drawable = requireNotNull(reader.imageView.drawable) { "Rendered PDF drawable is unavailable" }
            // Derive the oracle from ImageView's FIT_CENTER matrix, not the overlay's mapping.
            val rect = android.graphics.RectF(
                0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
            reader.imageView.imageMatrix.mapRect(rect)
            val imageLocation = IntArray(2)
            val overlayLocation = IntArray(2)
            reader.imageView.getLocationOnScreen(imageLocation)
            overlay.getLocationOnScreen(overlayLocation)
            rect.offset(
                (imageLocation[0] - overlayLocation[0]).toFloat(),
                (imageLocation[1] - overlayLocation[1]).toFloat(),
            )
            check(rect.width() > 0f && rect.height() > 0f) { "PDF content rectangle is empty" }
            val downTime = SystemClock.uptimeMillis()
            fun point(x: Float, y: Float) = android.graphics.PointF(
                rect.left + rect.width() * x,
                rect.top + rect.height() * y,
            )
            val start = point(startX, startY)
            val end = point(endX, endY)
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, start.x, start.y, 0)
            try {
                check(overlay.dispatchTouchEvent(down)) { "Annotation DOWN was not consumed" }
            } finally {
                down.recycle()
            }
            reader.saveButton.performClick()
            check(reader.hasUnsavedAnnotations && !reader.saveButton.isEnabled) {
                "An active stroke must remain dirty and cannot be saved as clean"
            }
            for (step in 1..8) {
                val fraction = step / 8f
                val move = MotionEvent.obtain(
                    downTime, downTime + step, MotionEvent.ACTION_MOVE,
                    start.x + (end.x - start.x) * fraction,
                    start.y + (end.y - start.y) * fraction, 0,
                )
                try {
                    check(overlay.dispatchTouchEvent(move)) { "Annotation MOVE was not consumed" }
                } finally {
                    move.recycle()
                }
            }
            val up = MotionEvent.obtain(downTime, downTime + 10, MotionEvent.ACTION_UP, end.x, end.y, 0)
            try {
                check(overlay.dispatchTouchEvent(up)) { "Annotation UP was not consumed" }
            } finally {
                up.recycle()
            }
            overlay.invalidate()
        }
    }

    private fun awaitRender(instrumentation: Instrumentation, reader: PdfReaderActivity, page: Int) {
        awaitMain(instrumentation, reader) {
            reader.openFailure != null || reader.pageLabel.text.toString() == "$page/4" &&
                reader.renderStatus.text.toString() == "第 $page 页已渲染"
        }
        reader.openFailure?.let { throw it }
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
        val state = (activity as? PdfReaderActivity)?.let { "${it.renderStatus.text} / ${it.annotationStatus.text}" }
        error("Timed out waiting for PDF UI; activity destroyed=${activity.isDestroyed}, state=$state")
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
