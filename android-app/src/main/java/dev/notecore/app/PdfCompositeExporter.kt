package dev.notecore.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

internal enum class PdfRangeFailure { EMPTY, FORMAT, REVERSED, OUT_OF_BOUNDS, CAPACITY }

internal class PdfRangeException(val failure: PdfRangeFailure) : Exception()

/** One-based inclusive ranges, normalized in source-page order without duplicates. */
internal object PdfPageRangeParser {
    private const val MAX_SELECTED_PAGES = 4096

    fun parse(input: String, pageCount: Int): List<Int> {
        if (input.isBlank()) throw PdfRangeException(PdfRangeFailure.EMPTY)
        val ranges = input.split(',').map { raw ->
            val token = raw.trim()
            val match = Regex("([0-9]+)(?:-([0-9]+))?").matchEntire(token)
                ?: throw PdfRangeException(PdfRangeFailure.FORMAT)
            val first = match.groupValues[1].toLongOrNull()
                ?: throw PdfRangeException(PdfRangeFailure.OUT_OF_BOUNDS)
            val lastText = match.groupValues[2]
            val last = if (lastText.isEmpty()) first else lastText.toLongOrNull()
                ?: throw PdfRangeException(PdfRangeFailure.OUT_OF_BOUNDS)
            if (last < first) throw PdfRangeException(PdfRangeFailure.REVERSED)
            if (first < 1 || last > pageCount.toLong()) {
                throw PdfRangeException(PdfRangeFailure.OUT_OF_BOUNDS)
            }
            first.toInt() to last.toInt()
        }.sortedBy { it.first }
        val merged = mutableListOf<Pair<Int, Int>>()
        for (range in ranges) {
            val previous = merged.lastOrNull()
            if (previous != null && range.first <= previous.second + 1) {
                merged[merged.lastIndex] = previous.first to maxOf(previous.second, range.second)
            } else {
                merged.add(range)
            }
        }
        val selectedCount = merged.sumOf { it.second - it.first + 1 }
        if (selectedCount > MAX_SELECTED_PAGES) throw PdfRangeException(PdfRangeFailure.CAPACITY)
        return merged.flatMap { (first, last) -> (first - 1 until last).toList() }
    }

    fun message(failure: PdfRangeFailure, pageCount: Int): String = when (failure) {
        PdfRangeFailure.EMPTY -> "请输入至少一个页码或范围"
        PdfRangeFailure.FORMAT -> "页码格式无效，请使用如 1-3,5"
        PdfRangeFailure.REVERSED -> "范围起点不能大于终点"
        PdfRangeFailure.OUT_OF_BOUNDS -> "页码超出范围，请输入 1-$pageCount"
        PdfRangeFailure.CAPACITY -> "一次最多导出 $MAX_SELECTED_PAGES 页"
    }
}

/**
 * Raster composite export, not PDF annotation write-back. Each output page contains
 * a rendered source page and the same normalized ink geometry as the reader overlay.
 */
internal object PdfCompositeExporter {
    fun export(
        source: File,
        expectedSha256: String,
        expectedPageCount: Int,
        selectedPages: List<Int>,
        strokesByPage: List<List<PdfInkStroke>>,
        temporary: File,
        openDestination: () -> OutputStream,
    ) {
        try {
            require(sha256(source) == expectedSha256) { "PDF source hash changed" }
            render(source, expectedPageCount, selectedPages, strokesByPage, temporary)
            ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    require(renderer.pageCount == selectedPages.size) { "Exported PDF page count mismatch" }
                }
            }
            FileInputStream(temporary).use { input ->
                openDestination().use { output -> input.copyTo(output) }
            }
            require(sha256(source) == expectedSha256) { "PDF source hash changed during export" }
        } finally {
            temporary.delete()
        }
    }

    private fun render(
        source: File,
        expectedPageCount: Int,
        selectedPages: List<Int>,
        strokesByPage: List<List<PdfInkStroke>>,
        destination: File,
    ) {
        ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                require(renderer.pageCount == expectedPageCount) { "PDF page count changed" }
                val document = PdfDocument()
                try {
                    selectedPages.forEachIndexed { outputIndex, sourceIndex ->
                        var bitmap: Bitmap? = null
                        renderer.openPage(sourceIndex).use { page ->
                            val scale = min(2.0, 1800.0 / max(page.width, page.height).toDouble())
                            val pixelWidth = max(1, ceil(page.width * scale).toInt())
                            val pixelHeight = max(1, ceil(page.height * scale).toInt())
                            bitmap = Bitmap.createBitmap(pixelWidth, pixelHeight, Bitmap.Config.ARGB_8888)
                            val pageBitmap = requireNotNull(bitmap)
                            Canvas(pageBitmap).drawColor(Color.WHITE)
                            page.render(pageBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            // Flatten ink into the page bitmap as well: the output PDF
                            // must not retain editable vector stroke objects.
                            drawStrokes(Canvas(pageBitmap), pixelWidth.toFloat(), pixelHeight.toFloat(),
                                strokesByPage[sourceIndex])
                            val outputWidth = page.width
                            val outputHeight = page.height
                            val outputPage = document.startPage(
                                PdfDocument.PageInfo.Builder(outputWidth, outputHeight, outputIndex + 1).create())
                            val canvas = outputPage.canvas
                            canvas.drawBitmap(pageBitmap, null,
                                RectF(0f, 0f, canvas.width.toFloat(), canvas.height.toFloat()), null)
                            document.finishPage(outputPage)
                        }
                        bitmap?.recycle()
                    }
                    FileOutputStream(destination).use { output ->
                        document.writeTo(output)
                        output.flush()
                        output.fd.sync()
                    }
                } finally {
                    document.close()
                }
            }
        }
    }

    private fun drawStrokes(canvas: Canvas, width: Float, height: Float, strokes: List<PdfInkStroke>) {
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(PdfInkStroke.COLOR)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = PdfInkStroke.WIDTH_RATIO.toFloat() * min(width, height)
        }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(PdfInkStroke.COLOR)
            style = Paint.Style.FILL
        }
        fun point(value: PdfInkPoint) = android.graphics.PointF(
            (value.x * width).toFloat(), (value.y * height).toFloat())
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            if (stroke.points.size == 1) {
                val center = point(stroke.points[0])
                canvas.drawCircle(center.x, center.y, ink.strokeWidth / 2f, dot)
                continue
            }
            val path = Path()
            val first = point(stroke.points[0])
            path.moveTo(first.x, first.y)
            for (index in 1 until stroke.points.size) {
                val next = point(stroke.points[index])
                path.lineTo(next.x, next.y)
            }
            canvas.drawPath(path, ink)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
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
