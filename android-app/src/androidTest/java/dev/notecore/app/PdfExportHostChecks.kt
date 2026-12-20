package dev.notecore.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

internal object PdfExportHostChecks {
    fun verify(root: File, source: File, record: PdfDocumentRecord,
               pages: List<MutableList<PdfInkStroke>>): JSONObject {
        verifyRanges()
        val directory = File(root, "composite-export").apply { check(mkdirs()) }
        val output = File(directory, "selected-pages.pdf")
        val temporary = File(directory, "selected-pages.tmp")
        val selection = PdfPageRangeParser.parse("4,2-3,2", record.pageCount)
        check(selection == listOf(1, 2, 3)) { "Ranges were not normalized in source-page order" }
        PdfCompositeExporter.export(
            source = source,
            expectedSha256 = record.sha256,
            expectedPageCount = record.pageCount,
            selectedPages = selection,
            strokesByPage = pages,
            temporary = temporary,
        ) { FileOutputStream(output) }
        check(!temporary.exists()) { "Successful export left its temporary PDF behind" }
        check(output.isFile && output.length() > 0)

        val rendered = mutableListOf<Bitmap>()
        ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                check(renderer.pageCount == 3) { "Exported page count was ${renderer.pageCount}" }
                val expectedSizes = listOf(180 to 300, 300 to 180, 180 to 300)
                for (index in 0 until renderer.pageCount) {
                    renderer.openPage(index).use { page ->
                        check(page.width to page.height == expectedSizes[index]) {
                            "Output page ${index + 1} has wrong source dimensions/order: ${page.width}x${page.height}"
                        }
                        val scale = 3.0
                        val bitmap = Bitmap.createBitmap(
                            (page.width * scale).toInt(), (page.height * scale).toInt(),
                            Bitmap.Config.ARGB_8888)
                        Canvas(bitmap).drawColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        rendered.add(bitmap)
                    }
                }
            }
        }
        try {
            check(inkPixelCount(rendered[0]) == 0) { "Page 2 unexpectedly contains page-3/4 ink" }
            assertInkNear(rendered[1], 0.25, 0.35)
            assertInkNear(rendered[1], 0.65, 0.55)
            assertInkNear(rendered[2], 0.30, 0.40)
            assertInkNear(rendered[2], 0.60, 0.60)
        } finally {
            rendered.forEach { it.recycle() }
        }

        verifyQualityRules()
        val highOutput = File(directory, "high-quality.pdf")
        PdfCompositeExporter.export(
            source = source,
            expectedSha256 = record.sha256,
            expectedPageCount = record.pageCount,
            selectedPages = listOf(2),
            strokesByPage = pages,
            temporary = File(directory, "high-quality.tmp"),
            quality = PdfExportQuality.HIGH,
        ) { FileOutputStream(highOutput) }
        ParcelFileDescriptor.open(highOutput, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                check(renderer.pageCount == 1) { "High-quality export did not reopen with one page" }
                renderer.openPage(0).use { page ->
                    check(page.width == 300 && page.height == 180) {
                        "High-quality export changed output page geometry: ${page.width}x${page.height}"
                    }
                    val scale = 3.0
                    val bitmap = Bitmap.createBitmap(
                        (page.width * scale).toInt(), (page.height * scale).toInt(),
                        Bitmap.Config.ARGB_8888)
                    try {
                        Canvas(bitmap).drawColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        assertInkNear(bitmap, 0.25, 0.35)
                        assertInkNear(bitmap, 0.65, 0.55)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }

        val oversizedSource = File(directory, "oversized-source.pdf")
        writeSinglePagePdf(oversizedSource, 4000, 2000)
        var capacityDestinationOpened = false
        var capacityRejected = false
        val capacityTemporary = File(directory, "oversized.tmp")
        try {
            PdfCompositeExporter.export(
                source = oversizedSource,
                expectedSha256 = sha256(oversizedSource),
                expectedPageCount = 1,
                selectedPages = listOf(0),
                strokesByPage = listOf(emptyList()),
                temporary = capacityTemporary,
                quality = PdfExportQuality.HIGH,
            ) {
                capacityDestinationOpened = true
                FileOutputStream(File(directory, "must-not-write-oversized.pdf"))
            }
        } catch (failure: PdfExportException) {
            capacityRejected = failure.failure == PdfExportFailure.PIXEL_CAPACITY
        }
        check(capacityRejected && !capacityDestinationOpened) {
            "Oversized source did not fail before opening the destination"
        }
        check(!capacityTemporary.exists()) { "Oversized export left its temporary PDF behind" }

        var cancellationDestinationOpened = false
        val cancelledTemporary = File(directory, "cancelled.tmp")
        var cancellationRejected = false
        try {
            PdfCompositeExporter.export(
                source = source,
                expectedSha256 = record.sha256,
                expectedPageCount = record.pageCount,
                selectedPages = listOf(0),
                strokesByPage = pages,
                temporary = cancelledTemporary,
                isCancelled = { true },
            ) {
                cancellationDestinationOpened = true
                FileOutputStream(File(directory, "must-not-publish.pdf"))
            }
        } catch (failure: PdfExportException) {
            cancellationRejected = failure.failure == PdfExportFailure.CANCELLED
        }
        check(cancellationRejected && !cancellationDestinationOpened) {
            "Cancelled export reached its destination"
        }
        check(!cancelledTemporary.exists()) { "Cancelled export left its temporary PDF behind" }

        var cancellationChecks = 0
        var midRenderDestinationOpened = false
        var midRenderCancellationRejected = false
        val midRenderTemporary = File(directory, "cancelled-between-pages.tmp")
        try {
            PdfCompositeExporter.export(
                source = source,
                expectedSha256 = record.sha256,
                expectedPageCount = record.pageCount,
                selectedPages = listOf(0, 1),
                strokesByPage = pages,
                temporary = midRenderTemporary,
                isCancelled = {
                    cancellationChecks++
                    // Initial hash/render-entry checks pass; cancel after the
                    // first selected page has been rendered, before page two.
                    cancellationChecks >= 3
                },
            ) {
                midRenderDestinationOpened = true
                FileOutputStream(File(directory, "must-not-publish-mid-render.pdf"))
            }
        } catch (failure: PdfExportException) {
            midRenderCancellationRejected = failure.failure == PdfExportFailure.CANCELLED
        }
        check(midRenderCancellationRejected && cancellationChecks >= 3 &&
            !midRenderDestinationOpened) {
            "Between-page cancellation did not stop before the destination"
        }
        check(!midRenderTemporary.exists()) {
            "Between-page cancellation left its temporary PDF behind"
        }

        val sourceHash = sha256(source)
        var destinationOpened = false
        var failedAsExpected = false
        val failedTemporary = File(directory, "failed-destination.tmp")
        try {
            PdfCompositeExporter.export(
                source = source,
                expectedSha256 = record.sha256,
                expectedPageCount = record.pageCount,
                selectedPages = listOf(0),
                strokesByPage = pages,
                temporary = failedTemporary,
            ) {
                destinationOpened = true
                throw IOException("injected export destination failure")
            }
        } catch (_: IOException) {
            failedAsExpected = true
        }
        check(failedAsExpected && destinationOpened) { "Injected destination I/O failure was not propagated" }
        check(!failedTemporary.exists()) { "Failed export left its temporary PDF behind" }
        check(sha256(source) == sourceHash) { "Failed export changed the private source PDF" }

        var hashMismatchReachedDestination = false
        var hashMismatchRejected = false
        try {
            PdfCompositeExporter.export(
                source = source,
                expectedSha256 = "0".repeat(64),
                expectedPageCount = record.pageCount,
                selectedPages = listOf(0),
                strokesByPage = pages,
                temporary = File(directory, "hash-mismatch.tmp"),
            ) {
                hashMismatchReachedDestination = true
                throw IOException("destination must not be opened")
            }
        } catch (_: IllegalArgumentException) {
            hashMismatchRejected = true
        }
        check(hashMismatchRejected && !hashMismatchReachedDestination) {
            "Changed source PDF was exported without opening the destination"
        }
        check(!File(directory, "hash-mismatch.tmp").exists())
        check(sha256(source) == sourceHash)
        directory.deleteRecursively()
        return JSONObject().apply {
            put("range_syntax", "single pages, ranges, whitespace, merged duplicates and source order")
            put("exported_pages", "2,3,4")
            put("page_count_and_dimensions_verified", true)
            put("empty_page_and_annotation_endpoints_verified", true)
            put("destination_io_failure_cleanup", true)
            put("source_hash_recheck_and_unchanged", true)
            put("quality_levels", "standard 1.5x and high 2.0x; high output geometry and ink checked")
            put("pixel_capacity_full_export_destination_preflight", true)
            put("cancellation_before_first_page_and_between_pages", true)
            put("destroy_or_token_late_callback",
                "shared PdfExportOwnership has deterministic JVM state-machine coverage; " +
                    "Android Handler/onDestroy timing is not injected by this host check")
        }
    }

    private fun writeSinglePagePdf(file: File, width: Int, height: Int) {
        val document = PdfDocument()
        try {
            val page = document.startPage(
                PdfDocument.PageInfo.Builder(width, height, 1).create())
            document.finishPage(page)
            FileOutputStream(file).use { output -> document.writeTo(output) }
        } finally {
            document.close()
        }
    }

    private fun verifyQualityRules() {
        check(PdfExportQuality.STANDARD.pixelSize(180, 300) == 270 to 450)
        check(PdfExportQuality.HIGH.pixelSize(180, 300) == 360 to 600)
        fun expect(failure: PdfExportFailure, width: Int, height: Int, quality: PdfExportQuality) {
            try {
                quality.pixelSize(width, height)
                error("Expected $failure for ${width}x$height at $quality")
            } catch (error: PdfExportException) {
                check(error.failure == failure) { "Expected $failure, got ${error.failure}" }
            }
        }
        expect(PdfExportFailure.SOURCE_GEOMETRY, 0, 300, PdfExportQuality.STANDARD)
        expect(PdfExportFailure.PIXEL_CAPACITY, 4000, 2000, PdfExportQuality.HIGH)
        expect(PdfExportFailure.PIXEL_CAPACITY, 6000, 3000, PdfExportQuality.STANDARD)
    }

    private fun verifyRanges() {
        fun expect(expected: PdfRangeFailure, input: String, count: Int = 4) {
            try {
                PdfPageRangeParser.parse(input, count)
                error("Expected $expected for $input")
            } catch (failure: PdfRangeException) {
                check(failure.failure == expected) { "Expected $expected for $input, got ${failure.failure}" }
            }
        }
        expect(PdfRangeFailure.EMPTY, "  ")
        expect(PdfRangeFailure.FORMAT, "1,,2")
        expect(PdfRangeFailure.FORMAT, "a")
        expect(PdfRangeFailure.FORMAT, "1-")
        expect(PdfRangeFailure.REVERSED, "3-2")
        expect(PdfRangeFailure.OUT_OF_BOUNDS, "0")
        expect(PdfRangeFailure.OUT_OF_BOUNDS, "1-5")
        expect(PdfRangeFailure.OUT_OF_BOUNDS, "9223372036854775808")
        expect(PdfRangeFailure.OUT_OF_BOUNDS, "1-9223372036854775808")
        expect(PdfRangeFailure.CAPACITY, "1-4097", 5000)
        check(PdfPageRangeParser.parse(" 2 , 4-4 ", 4) == listOf(1, 3))
        check(PdfPageRangeParser.parse("1-2,2-3", 4) == listOf(0, 1, 2))
    }

    private fun assertInkNear(bitmap: Bitmap, normalizedX: Double, normalizedY: Double) {
        val centerX = normalizedX * bitmap.width
        val centerY = normalizedY * bitmap.height
        val radius = max(10.0, 0.045 * min(bitmap.width, bitmap.height))
        val left = max(0, (centerX - radius).toInt())
        val top = max(0, (centerY - radius).toInt())
        val right = min(bitmap.width - 1, (centerX + radius).toInt())
        val bottom = min(bitmap.height - 1, (centerY + radius).toInt())
        var matching = 0
        for (y in top..bottom) {
            for (x in left..right) {
                if (isInk(bitmap.getPixel(x, y))) matching++
            }
        }
        check(matching >= 3) {
            "No exported ink near ($normalizedX,$normalizedY); matching pixels=$matching"
        }
    }

    private fun inkPixelCount(bitmap: Bitmap): Int {
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (isInk(bitmap.getPixel(x, y))) count++
            }
        }
        return count
    }

    private fun isInk(pixel: Int): Boolean {
        val red = Color.red(pixel)
        val green = Color.green(pixel)
        val blue = Color.blue(pixel)
        return red in 8..80 && green in 50..125 && blue in 160..245 &&
            green - red > 15 && blue - red > 70 && blue - green > 45
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
