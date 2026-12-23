package dev.notecore.document

import dev.notecore.canvas.prototype.*

internal interface PreviewRows {
    fun line(): String
    fun row(fields: Int): List<String> = previewFields(line(), fields)
    fun end()
}

internal fun previewFields(line: String, count: Int): List<String> {
    // Bound split allocation before creating a field list.
    require(line.count { it == '\t' } == count - 1)
    return line.split('\t')
}

/** Parse complete point spelling once per change. Admission and sample validation belong to the existing callers. */
internal class PreviewPointReader(private val rows: PreviewRows) {
    private var previousLine: String? = null
    private var xToken = ""
    private var yToken = ""
    private var pressureToken = ""
    private var timeToken = ""
    private var x = 0.0
    private var y = 0.0
    private var pressure = 0f
    private var time = 0L

    fun read(size: Int): StrokeSamples {
        val xs = DoubleArray(size)
        val ys = DoubleArray(size)
        val pressures = FloatArray(size)
        val times = LongArray(size)
        for (index in 0 until size) {
            val line = rows.line()
            if (line != previousLine) readChangedLine(line)
            xs[index] = x
            ys[index] = y
            pressures[index] = pressure
            times[index] = time
        }
        return StrokeSamples.copyOf(xs, ys, pressures, times)
    }

    private fun readChangedLine(line: String) {
        require(line.startsWith("P\t"))
        val xEnd = nextTab(line, 2)
        val yEnd = nextTab(line, xEnd + 1)
        val pressureEnd = nextTab(line, yEnd + 1)
        val timeStart = pressureEnd + 1
        require(line.indexOf('\t', timeStart) < 0)
        if (!matches(line, 2, xEnd, xToken)) {
            val token = line.substring(2, xEnd)
            x = token.toDouble()
            xToken = token
        }
        if (!matches(line, xEnd + 1, yEnd, yToken)) {
            val token = line.substring(xEnd + 1, yEnd)
            y = token.toDouble()
            yToken = token
        }
        if (!matches(line, yEnd + 1, pressureEnd, pressureToken)) {
            val token = line.substring(yEnd + 1, pressureEnd)
            pressure = token.toFloat()
            pressureToken = token
        }
        if (!matches(line, timeStart, line.length, timeToken)) {
            val token = line.substring(timeStart)
            time = token.toLong()
            timeToken = token
        }
        previousLine = line
    }

    private fun nextTab(line: String, start: Int): Int {
        val index = line.indexOf('\t', start)
        require(index > start)
        return index
    }

    private fun matches(line: String, start: Int, end: Int, token: String): Boolean =
        end > start && end - start == token.length && line.regionMatches(start, token, 0, token.length)
}

internal data class PreviewTextSize(val characters: Int, val utf8Bytes: Int)

internal fun previewUtf8Size(text: String): Int {
    var size = 0
    var index = 0
    while (index < text.length) {
        val c = text[index++]
        size += when {
            c.code <= 0x7f -> 1
            c.code <= 0x7ff -> 2
            c.isHighSurrogate() -> { index++; 4 } // Canonical text already passed Unicode validation.
            else -> 3
        }
    }
    return size
}

data class PagedPreviewHeader(val documentId: String, val title: String, val pageCount: Int,
                              val objectCount: Int, val revision: Long, val formatVersion: Int)

/** Unfrozen bounded preview interchange. No filesystem, mutable authority, history or durable receipts. */
object PagedPreviewCodec {
    internal const val MAX_HEADER_CHARACTERS = 4096
    const val MAX_PAGES = 128
    const val MAX_OBJECTS = 5000
    const val MAX_POINTS = 200_000
    const val MAX_STROKE_POINTS = 20_000
    private const val MAX_LINE = 1024
    // Shortest finite Double/Float and nonnegative Long point fields fit 96 ASCII bytes.
    // Metadata UTF-8 is bounded separately per row. Include one full recovery completion.
    private const val MAX_POINT_LINE = 96
    private const val MAX_BASE_TEXT = 2048 + MAX_PAGES * MAX_LINE + MAX_OBJECTS * MAX_LINE + MAX_POINTS * MAX_POINT_LINE
    const val MAX_CHARACTERS = MAX_BASE_TEXT + 8 * MAX_LINE + MAX_STROKE_POINTS * MAX_POINT_LINE
    const val MAX_UTF8_BYTES = 32 * 1024 * 1024
    /** Unfrozen primitive accessors for native hosts; one shared limit, no mirrored magic numbers. */
    fun maximumCharacterCount(): Int = MAX_CHARACTERS
    fun maximumUtf8ByteCount(): Int = MAX_UTF8_BYTES
    fun maximumDecodingWorkByteCharge(): Long = decodingWorkByteCharge(MAX_CHARACTERS)
    private const val MAX_RETAINED_BYTES = 8L * 1024 * 1024
    internal const val MAX_TEXT_UTF16 = 4096
    internal const val MAX_TEXT_RUNS = 256
    private const val MAX_TEXT_CHUNK_UTF16 = 256
    private const val MAX_TEXT_CHUNKS = 32
    internal val TEXT_CODEC_BUDGET = TextPayloadBudget(MAX_TEXT_UTF16, MAX_TEXT_RUNS, 64L * 1024L)

    private fun encodeOptionalFont(font: String?): String = if (font == null) "" else "=" + escape(font)
    private fun decodeOptionalFont(token: String): String? {
        if (token.isEmpty()) return null
        require(token.startsWith('=')) { "Invalid font encoding" }
        return unescape(token.substring(1))
    }

    private fun chunkText(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + MAX_TEXT_CHUNK_UTF16, text.length)
            if (end < text.length && end > start && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) {
                end--
            }
            chunks.add(text.substring(start, end))
            start = end
        }
        return chunks
    }

    /** Bounded metadata only. Callers must decode the whole document before trusting its body. */
    @Throws(IllegalArgumentException::class)
    fun header(text: String): PagedPreviewHeader {
        require(text.length <= MAX_HEADER_CHARACTERS)
        val cursor = Rows(text)
        return when (cursor.row(2)) {
            listOf("NCPREVIEW", "1") -> LegacyPreviewReader.header(text)
            listOf("NCPREVIEW", "2") -> metadata(cursor.row(6))
            else -> throw IllegalArgumentException("Unsupported preview version")
        }
    }

    @Throws(IllegalArgumentException::class)
    fun decode(text: String): DocumentRoot {
        require(text.length <= MAX_CHARACTERS) { "Preview document too large" }
        val rows = Rows(text)
        return decodeRows(rows.row(2), rows)
    }

    internal fun decodeRows(magic: List<String>, rows: PreviewRows): DocumentRoot {
        when (magic) {
            listOf("NCPREVIEW", "1") -> return LegacyPreviewReader.decodeRows(rows)
            listOf("NCPREVIEW", "2") -> Unit
            else -> throw IllegalArgumentException("Unsupported preview version")
        }
        val header = metadata(rows.row(6))
        val pages = ArrayList<PageDescriptor>(header.pageCount)
        val pageIds = mutableSetOf<PageId>(); val layers = mutableSetOf<LayerId>()
        var retained = 512L + header.documentId.length * 2L + header.title.length * 2L
        repeat(header.pageCount) {
            val row = rows.row(7); require(row[0] == "G")
            val page = PageDescriptor(PageId(unescape(row[1])), LayerId(unescape(row[2])), row[3].toDouble(), row[4].toDouble(),
                PaperKind.valueOf(row[5]), row[6].toLong())
            require(page.contentRevision <= header.revision && pageIds.add(page.id) && layers.add(page.layerId))
            retained += pageCharge(page); require(retained <= MAX_RETAINED_BYTES)
            pages.add(page)
        }
        val objects = ArrayList<SceneObject>(header.objectCount); val ids = mutableSetOf<ObjectId>()
        val points = PreviewPointReader(rows)
        var total = 0
        repeat(header.objectCount) {
            val firstLine = rows.line()
            when {
                firstLine.startsWith("S\t") -> {
                    val row = previewFields(firstLine, 15)
                    val id = ObjectId(unescape(row[1])); val layer = LayerId(unescape(row[2])); val revision = row[3].toLong()
                    val brush = BrushSpec(BrushKind.valueOf(row[4]), row[5].toInt(), row[7].toDouble(), row[6].toInt())
                    require(ids.add(id) && layer in layers && revision > 0 && brush.algorithmVersion == 1)
                    val size = row[8].toInt(); require(size in 1..MAX_STROKE_POINTS && size <= MAX_POINTS - total)
                    total += size
                    retained += 256L + (id.value.length + layer.value.length) * 2L + size.toLong() * 28
                    require(retained <= MAX_RETAINED_BYTES)
                    val transform = Affine2D(row[9].toDouble(), row[10].toDouble(), row[11].toDouble(), row[12].toDouble(), row[13].toDouble(), row[14].toDouble())
                    require(transform.inverseOrNull() != null)
                    objects.add(StrokeObject(id, revision, layer, brush, points.read(size), transform))
                }
                firstLine.startsWith("T\t") -> {
                    val row = previewFields(firstLine, 18)
                    val id = ObjectId(unescape(row[1])); val layer = LayerId(unescape(row[2])); val revision = row[3].toLong()
                    require(ids.add(id) && layer in layers && revision > 0)
                    val width = row[4].toDouble(); val height = row[5].toDouble()
                    val transform = Affine2D(row[6].toDouble(), row[7].toDouble(), row[8].toDouble(), row[9].toDouble(), row[10].toDouble(), row[11].toDouble())
                    require(transform.inverseOrNull() != null)
                    val defaultStyle = TextStyleDraft(row[12].toDouble(), row[13].toInt(), row[14].toBooleanStrict(), decodeOptionalFont(row[15]))
                    val chunkCount = row[16].toInt(); val runCount = row[17].toInt()
                    require(chunkCount in 0..MAX_TEXT_CHUNKS && runCount in 0..MAX_TEXT_RUNS)
                    val textBuilder = StringBuilder()
                    repeat(chunkCount) {
                        val chunkRow = rows.row(2); require(chunkRow[0] == "TC")
                        val chunk = unescape(chunkRow[1])
                        require(chunk.isNotEmpty() && chunk.length <= MAX_TEXT_CHUNK_UTF16)
                        textBuilder.append(chunk)
                        require(textBuilder.length <= MAX_TEXT_UTF16)
                    }
                    val runs = ArrayList<TextRunDraft>(runCount)
                    repeat(runCount) {
                        val runRow = rows.row(7); require(runRow[0] == "TR")
                        val style = TextStyleDraft(runRow[3].toDouble(), runRow[4].toInt(), runRow[5].toBooleanStrict(), decodeOptionalFont(runRow[6]))
                        runs.add(TextRunDraft(runRow[1].toInt(), runRow[2].toInt(), style))
                    }
                    val payload = requireNotNull(
                        TextPayloadDraft.create(1, textBuilder.toString(), width, height, defaultStyle, runs, TEXT_CODEC_BUDGET).payload
                    ) { "Invalid textbox payload" }
                    retained += 256L + (id.value.length + layer.value.length) * 2L + payload.logicalByteCharge
                    require(retained <= MAX_RETAINED_BYTES)
                    objects.add(TextSceneObject(id, layer, payload, transform, revision))
                }
                firstLine.startsWith("I\t") -> {
                    val row = previewFields(firstLine, 16)
                    val id = ObjectId(unescape(row[1])); val layer = LayerId(unescape(row[2])); val revision = row[3].toLong()
                    require(ids.add(id) && layer in layers && revision > 0)
                    val sha256 = row[4]
                    val byteCount = row[5].toLong()
                    val format = EncodedImageFormat.valueOf(row[6])
                    val pixelWidth = row[7].toInt()
                    val pixelHeight = row[8].toInt()
                    val exifOrientation = row[9].toInt()
                    require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' })
                    require(byteCount > 0L && pixelWidth > 0 && pixelHeight > 0 && exifOrientation in 1..8)
                    val transform = Affine2D(row[10].toDouble(), row[11].toDouble(), row[12].toDouble(), row[13].toDouble(), row[14].toDouble(), row[15].toDouble())
                    require(transform.inverseOrNull() != null)
                    val original = OriginalImageRef(sha256, byteCount, format, pixelWidth, pixelHeight, exifOrientation)
                    val obj = ImageSceneObject.fromVerifiedReference(id, layer, revision, original, transform)
                    retained += 256L + (id.value.length + layer.value.length) * 2L + obj.payloadCharge
                    require(retained <= MAX_RETAINED_BYTES)
                    objects.add(obj)
                }
                else -> throw IllegalArgumentException("Unsupported preview object row")
            }
        }
        require(rows.row(1) == listOf("END")); rows.end()
        return DocumentRoot.compose(header.title, SceneSnapshot.restoredObjects(SceneId(header.documentId), header.revision, objects), pages)
    }

    /** Conservative retained charge; validates encode/decode capacity and known preview algorithms. */
    @Throws(IllegalArgumentException::class)
    fun retainedByteCharge(root: DocumentRoot): Long {
        require(root.pageCount in 1..MAX_PAGES && root.scene.objectCount <= MAX_OBJECTS)
        validText(root.id.value); validText(root.title)
        var charge = 512L + (root.id.value.length + root.title.length) * 2L
        for (page in root.pages()) { validText(page.id.value); validText(page.layerId.value); charge += pageCharge(page) }
        var total = 0
        root.scene.forEachSceneObject { obj ->
            validText(obj.id.value); validText(obj.layerId.value)
            require(obj.transform.hasInverse())
            when (obj) {
                is StrokeObject -> {
                    require(obj.brush.algorithmVersion == 1)
                    require(obj.samples.size in 1..MAX_STROKE_POINTS && obj.samples.size <= MAX_POINTS - total)
                    total += obj.samples.size
                    charge += 256L + (obj.id.value.length + obj.layerId.value.length) * 2L + obj.samples.size.toLong() * 28
                }
                is TextSceneObject -> {
                    val p = obj.payload
                    require(p.text.length <= MAX_TEXT_UTF16 && p.runCount <= MAX_TEXT_RUNS)
                    charge += 256L + (obj.id.value.length + obj.layerId.value.length) * 2L + p.logicalByteCharge
                }
                is ImageSceneObject -> {
                    val o = obj.original
                    require(o.sha256.length == 64 && o.sha256.all { it in '0'..'9' || it in 'a'..'f' })
                    require(o.byteCount > 0L && o.pixelWidth > 0 && o.pixelHeight > 0 && o.exifOrientation in 1..8)
                    charge += 256L + (obj.id.value.length + obj.layerId.value.length) * 2L + obj.payloadCharge
                }
                else -> throw IllegalArgumentException("Unsupported preview object")
            }
        }
        require(charge <= MAX_RETAINED_BYTES)
        return charge
    }

    /** Pending accepted ink must still fit the same future canonical codec, before any retry. */
    internal fun validateCompletedStrokeCapacity(root: DocumentRoot, objectId: ObjectId, layerId: LayerId, points: Int) {
        require(root.scene.objectCount < MAX_OBJECTS && points in 1..MAX_STROKE_POINTS)
        var existingPoints = 0L
        root.scene.forEachSceneObject { if (it is StrokeObject) existingPoints += it.samples.size }
        require(points.toLong() <= MAX_POINTS - existingPoints)
        val futureCharge = retainedByteCharge(root) + 256L + (objectId.value.length + layerId.value.length) * 2L + points.toLong() * 28L
        require(futureCharge <= MAX_RETAINED_BYTES)
    }

    @Throws(IllegalArgumentException::class)
    fun encodingWorkByteCharge(root: DocumentRoot): Long {
        return retainedByteCharge(root) + encodingTextWorkByteCharge(root)
    }

    /** Internal caller must already have validated the same immutable root's retained charge. */
    internal fun encodingTextWorkByteCharge(root: DocumentRoot): Long {
        var points = 0L
        var textBytes = 0L
        root.scene.forEachSceneObject { obj ->
            when (obj) {
                is StrokeObject -> points += obj.samples.size
                is TextSceneObject -> textBytes += obj.payload.logicalByteCharge
                else -> Unit
            }
        }
        val characters = minOf(MAX_CHARACTERS.toLong(),
            2048L + root.pageCount * 1024L + root.scene.objectCount * 1024L + points * 144L + textBytes * 4L)
        return characters * 8L
    }

    /** Reserve input text / UTF conversion plus worst-case owned sample arrays before worker decoding. */
    @Throws(IllegalArgumentException::class)
    fun decodingWorkByteCharge(characterCount: Int): Long {
        require(characterCount in 0..MAX_CHARACTERS)
        return 4096L + characterCount * 8L + MAX_RETAINED_BYTES * 3L
    }

    @Throws(IllegalArgumentException::class)
    fun encode(root: DocumentRoot): String = buildString {
        writeRows(root) { append(it) }
    }

    internal fun documentRow(root: DocumentRoot): String =
        listOf("D", escape(root.id.value), escape(root.title), root.pageCount, root.scene.objectCount, root.revision).joinToString("\t") + "\n"

    internal fun writeRows(root: DocumentRoot, write: (String) -> Unit): PreviewTextSize {
        retainedByteCharge(root)
        val out = BoundedText(write)
        out.row("NCPREVIEW", 2)
        out.metadata(documentRow(root))
        for (page in root.pages()) out.row("G", escape(page.id.value), escape(page.layerId.value), page.width, page.height, page.paper.name, page.contentRevision)
        val pointText = PointText()
        root.scene.forEachSceneObject { obj ->
            val m = obj.transform
            when (obj) {
                is StrokeObject -> {
                    out.row("S", escape(obj.id.value), escape(obj.layerId.value), obj.objectRevision, obj.brush.kind.name, obj.brush.algorithmVersion,
                        obj.brush.argb, obj.brush.width, obj.samples.size, m.a, m.b, m.c, m.d, m.tx, m.ty)
                    for (p in 0 until obj.samples.size) out.point(pointText.row(obj.samples, p))
                }
                is TextSceneObject -> {
                    val p = obj.payload
                    val chunks = chunkText(p.text)
                    out.row("T", escape(obj.id.value), escape(obj.layerId.value), obj.objectRevision,
                        p.width, p.height, m.a, m.b, m.c, m.d, m.tx, m.ty,
                        p.defaultStyle.size, p.defaultStyle.argb, p.defaultStyle.bold,
                        encodeOptionalFont(p.defaultStyle.fontRequest), chunks.size, p.runCount)
                    for (chunk in chunks) out.row("TC", escape(chunk))
                    for (r in 0 until p.runCount) {
                        val run = p.run(r)
                        out.row("TR", run.start, run.end, run.style.size, run.style.argb, run.style.bold,
                            encodeOptionalFont(run.style.fontRequest))
                    }
                }
                is ImageSceneObject -> {
                    val o = obj.original
                    out.row("I", escape(obj.id.value), escape(obj.layerId.value), obj.objectRevision,
                        o.sha256, o.byteCount, o.format.name, o.pixelWidth, o.pixelHeight, o.exifOrientation,
                        m.a, m.b, m.c, m.d, m.tx, m.ty)
                }
                else -> throw IllegalArgumentException("Unsupported preview object")
            }
        }
        out.row("END")
        return out.size
    }

    /** Caller supplies all new identities; no allocator or mutable authority is hidden in a codec. */
    @Throws(IllegalArgumentException::class)
    fun importAsCopy(text: String, documentId: SceneId, pageIds: Map<PageId, PageId>, layerIds: Map<LayerId, LayerId>,
                     objectIds: Map<ObjectId, ObjectId>): DocumentRoot = copyAsNew(decode(text), documentId, pageIds, layerIds, objectIds)

    /** Already decoded immutable input avoids a second full parse/point-array allocation during native import. */
    @Throws(IllegalArgumentException::class)
    fun copyAsNew(source: DocumentRoot, documentId: SceneId, pageIds: Map<PageId, PageId>, layerIds: Map<LayerId, LayerId>,
                  objectIds: Map<ObjectId, ObjectId>): DocumentRoot {
        retainedByteCharge(source)
        require(pageIds.size <= MAX_PAGES && layerIds.size <= MAX_PAGES && objectIds.size <= MAX_OBJECTS)
        val pages = pageIds.toMap(); val layers = layerIds.toMap(); val objects = objectIds.toMap()
        require(documentId != source.id)
        fun <T> fresh(mapping: Map<T, T>, expected: Set<T>) {
            require(mapping.keys == expected && mapping.values.toSet().size == mapping.size && mapping.values.none { it in expected })
        }
        fresh(pages, source.pages().map { it.id }.toSet()); fresh(layers, source.pages().map { it.layerId }.toSet())
        val sourceObjects = source.scene.sceneObjects()
        fresh(objects, sourceObjects.map { it.id }.toSet())
        val copied = DocumentRoot.compose(source.title, SceneSnapshot.restoredObjects(documentId, 0, sourceObjects.map { obj ->
            when (obj) {
                is StrokeObject -> obj.copy(id = objects.getValue(obj.id), layerId = layers.getValue(obj.layerId), objectRevision = 1)
                is TextSceneObject -> obj.copy(id = objects.getValue(obj.id), layerId = layers.getValue(obj.layerId), objectRevision = 1)
                is ImageSceneObject -> obj.copy(id = objects.getValue(obj.id), layerId = layers.getValue(obj.layerId), objectRevision = 1)
                else -> throw IllegalArgumentException("Unsupported preview object")
            }
        }), source.pages().map { it.copy(id = pages.getValue(it.id), layerId = layers.getValue(it.layerId), contentRevision = 0) })
        retainedByteCharge(copied)
        return copied
    }

    private fun pageCharge(page: PageDescriptor): Long = 192L + (page.id.value.length + page.layerId.value.length) * 2L
    private fun metadata(row: List<String>): PagedPreviewHeader {
        require(row[0] == "D")
        val id = unescape(row[1]); val title = unescape(row[2]); SceneId(id); require(title.length <= 120)
        val pages = row[3].toInt(); val objects = row[4].toInt(); val revision = row[5].toLong()
        require(pages in 1..MAX_PAGES && objects in 0..MAX_OBJECTS && revision >= 0)
        return PagedPreviewHeader(id, title, pages, objects, revision, 2)
    }
    internal class Rows(private val text: String, startOffset: Int = 0,
                        private val endOffset: Int = text.length) : PreviewRows {
        init { require(startOffset in 0..endOffset && endOffset <= text.length) }
        private var offset = startOffset

        fun requireNextRawLine(expected: String) {
            val next = offset + expected.length
            require(offset < endOffset && next <= endOffset)
            require(text.regionMatches(offset, expected, 0, expected.length))
            require(next == endOffset || text[next] == '\n')
        }

        override fun line(): String {
            require(offset < endOffset) { "Truncated preview document" }
            val start = offset
            while (offset < endOffset && text[offset] != '\n') { require(offset - start < MAX_LINE); offset++ }
            val end = if (offset > start && text[offset - 1] == '\r') offset - 1 else offset
            val line = text.substring(start, end)
            if (offset < endOffset) offset++
            return line
        }
        override fun end() { require(offset == endOffset) { "Trailing preview data" } }
    }

    /** Reuse only the immediately previous spelling of each field during this encode. */
    private class PointText {
        private var xBits = 0L
        private var yBits = 0L
        private var pressureBits = 0
        private var time = 0L
        private var xText = 0.0.toString()
        private var yText = xText
        private var pressureText = 0f.toString()
        private var timeText = 0L.toString()

        fun row(samples: StrokeSamples, index: Int): String {
            val x = samples.x(index)
            val y = samples.y(index)
            val pressure = samples.pressure(index)
            val micros = samples.timeMicros(index)
            val nextX = x.toRawBits()
            val nextY = y.toRawBits()
            val nextPressure = pressure.toRawBits()
            // Raw bits distinguish positive zero from negative zero in the existing file format.
            if (nextX != xBits) { xBits = nextX; xText = x.toString() }
            if (nextY != yBits) { yBits = nextY; yText = y.toString() }
            if (nextPressure != pressureBits) { pressureBits = nextPressure; pressureText = pressure.toString() }
            if (micros != time) { time = micros; timeText = micros.toString() }
            return "P\t$xText\t$yText\t$pressureText\t$timeText\n"
        }
    }

    private class BoundedText(private val write: (String) -> Unit) {
        private var characters = 0
        private var utf8Bytes = 0
        val size: PreviewTextSize get() = PreviewTextSize(characters, utf8Bytes)

        fun row(vararg fields: Any) = metadata(fields.joinToString("\t") + "\n")
        fun metadata(line: String) {
            val bytes = previewUtf8Size(line)
            require(bytes <= MAX_LINE) { "Preview metadata row too large" }
            append(line, bytes)
        }

        fun point(line: String) {
            require(line.length <= MAX_POINT_LINE) { "Preview point row too large" }
            append(line, line.length)
        }

        private fun append(line: String, bytes: Int) {
            require(line.length <= MAX_LINE && line.length <= MAX_CHARACTERS - characters && bytes <= MAX_UTF8_BYTES - utf8Bytes) {
                "Preview document too large"
            }
            characters += line.length
            utf8Bytes += bytes
            write(line)
        }
    }
    private fun validText(value: String) { require(value.hasValidUnicode()) { "Invalid Unicode text" } }
    private fun escape(value: String): String = buildString {
        validText(value)
        for (c in value) append(when (c) { '\\' -> "\\\\"; '\t' -> "\\t"; '\n' -> "\\n"; '\r' -> "\\r"; else -> c.toString() })
    }
    private fun unescape(value: String): String = buildString {
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            require(c != '\r')
            if (c != '\\') append(c) else {
                require(i < value.length)
                append(when (value[i++]) { '\\' -> '\\'; 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; else -> throw IllegalArgumentException("Invalid escape") })
            }
        }
    }.also(::validText)
}
