package dev.notecore.app

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.StringReader
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class PdfInkPoint(val x: Double, val y: Double)

internal data class PdfInkStroke(
    val points: MutableList<PdfInkPoint>,
    val color: String = COLOR,
    val widthRatio: Double = WIDTH_RATIO,
) {
    companion object {
        const val COLOR = "#1D4ED8"
        const val WIDTH_RATIO = 0.012
    }
}

/** Isolated internal ink overlay; it never modifies the source PDF copy. */
internal class PdfAnnotationStore(private val directory: File) {
    fun file(id: String): File = File(directory, "$id.annotations.json")

    fun load(record: PdfDocumentRecord): Array<MutableList<PdfInkStroke>> =
        load(record.id, record.sha256, record.pageCount)

    fun load(id: String, sourceSha256: String, pageCount: Int): Array<MutableList<PdfInkStroke>> {
        val pages = Array(pageCount) { mutableListOf<PdfInkStroke>() }
        val target = file(id)
        if (!target.exists()) return pages
        val json = parseObject(target.readText(Charsets.UTF_8))
        if (json.integer("schema") != 1 || json.string("id") != id ||
            json.string("source_sha256") != sourceSha256 ||
            json.integer("page_count") != pageCount
        ) {
            throw IOException("PDF annotation binding does not match the document")
        }
        val encodedPages = json.array("pages")
        val seen = BooleanArray(pageCount)
        for (pageIndex in 0 until encodedPages.length()) {
            val page = encodedPages.objectAt(pageIndex)
            val index = page.integer("page_index")
            if (index !in 0 until pageCount || seen[index]) {
                throw IOException("Invalid or duplicate annotation page")
            }
            seen[index] = true
            val strokes = page.array("strokes")
            for (strokeIndex in 0 until strokes.length()) {
                pages[index].add(readStroke(strokes.objectAt(strokeIndex)))
            }
        }
        return pages
    }

    fun save(record: PdfDocumentRecord, pages: List<List<PdfInkStroke>>) =
        save(record.id, record.sha256, record.pageCount, pages)

    fun save(id: String, sourceSha256: String, pageCount: Int, pages: List<List<PdfInkStroke>>) {
        require(pages.size == pageCount) { "Annotation page count changed" }
        pages.forEach { page -> page.forEach(::validateStroke) }
        val encodedPages = JSONArray()
        pages.forEachIndexed { index, strokes ->
            if (strokes.isEmpty()) return@forEachIndexed
            val encodedStrokes = JSONArray()
            strokes.forEach { stroke ->
                val points = JSONArray()
                stroke.points.forEach { point ->
                    points.put(JSONArray().put(point.x).put(point.y))
                }
                encodedStrokes.put(JSONObject().apply {
                    put("color", stroke.color)
                    put("width", stroke.widthRatio)
                    put("points", points)
                })
            }
            encodedPages.put(JSONObject().apply {
                put("page_index", index)
                put("strokes", encodedStrokes)
            })
        }
        val json = JSONObject().apply {
            put("schema", 1)
            put("id", id)
            put("source_sha256", sourceSha256)
            put("page_count", pageCount)
            put("pages", encodedPages)
        }
        val target = file(id)
        val staging = File(directory, "$id.annotations.json.tmp")
        try {
            FileOutputStream(staging).use { output ->
                output.write(json.toString().toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            Files.move(
                staging.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            staging.delete()
        }
    }

    private fun readStroke(json: JSONObject): PdfInkStroke {
        val color = json.string("color")
        val width = json.number("width")
        val encodedPoints = json.array("points")
        if (encodedPoints.length() !in 1..MAX_POINTS_PER_STROKE) {
            throw IOException("Invalid PDF annotation point count")
        }
        val points = mutableListOf<PdfInkPoint>()
        for (index in 0 until encodedPoints.length()) {
            val point = encodedPoints.arrayAt(index)
            if (point.length() != 2) throw IOException("Invalid PDF annotation point")
            points.add(PdfInkPoint(point.numberAt(0), point.numberAt(1)))
        }
        return PdfInkStroke(points, color, width).also(::validateStroke)
    }

    private fun validateStroke(stroke: PdfInkStroke) {
        if (stroke.color != PdfInkStroke.COLOR ||
            stroke.widthRatio != PdfInkStroke.WIDTH_RATIO ||
            !stroke.widthRatio.isFinite()
        ) {
            throw IOException("Unsupported PDF annotation style")
        }
        if (stroke.points.size !in 1..MAX_POINTS_PER_STROKE) {
            throw IOException("Invalid PDF annotation point count")
        }
        for (point in stroke.points) {
            if (!point.x.isFinite() || !point.y.isFinite() ||
                point.x !in 0.0..1.0 || point.y !in 0.0..1.0
            ) {
                throw IOException("PDF annotation point is outside the page")
            }
        }
    }

    private fun parseObject(text: String): JSONObject {
        // org.json accepts comments and trailing values; strict JsonReader validates
        // the complete RFC JSON document before the lenient field-access helpers run.
        JsonReader(StringReader(text)).use { reader ->
            reader.isLenient = false
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                throw IOException("Annotation root must be an object")
            }
            reader.skipValue()
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw IOException("Trailing content after the annotation object")
            }
        }
        return JSONObject(text)
    }

    private fun JSONObject.integer(name: String): Int {
        val value = get(name)
        if (value !is Int && value !is Long) {
            throw IOException("Annotation field $name must be an integer")
        }
        val number = value as Number
        val longValue = number.toLong()
        if (longValue !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw IOException("Annotation field $name is out of range")
        }
        return longValue.toInt()
    }

    private fun JSONObject.string(name: String): String =
        get(name) as? String ?: throw IOException("Annotation field $name must be a string")

    private fun JSONObject.number(name: String): Double =
        (get(name) as? Number)?.toDouble()
            ?: throw IOException("Annotation field $name must be a number")

    private fun JSONObject.array(name: String): JSONArray =
        get(name) as? JSONArray ?: throw IOException("Annotation field $name must be an array")

    private fun JSONArray.objectAt(index: Int): JSONObject =
        get(index) as? JSONObject ?: throw IOException("Annotation item must be an object")

    private fun JSONArray.arrayAt(index: Int): JSONArray =
        get(index) as? JSONArray ?: throw IOException("Annotation point must be an array")

    private fun JSONArray.numberAt(index: Int): Double =
        (get(index) as? Number)?.toDouble()
            ?: throw IOException("Annotation coordinate must be a number")

    private companion object {
        const val MAX_POINTS_PER_STROKE = 100_000
    }
}
