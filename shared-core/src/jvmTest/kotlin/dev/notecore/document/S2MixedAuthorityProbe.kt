package dev.notecore.document

import dev.notecore.canvas.prototype.*
import kotlinx.serialization.json.*
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestInputStream
import java.security.MessageDigest
import javax.imageio.ImageIO

/** Full S2 authority and preview-format comparison. Run with --measure-s2-mixed-authority. */
object S2MixedAuthorityProbe {
    private const val STROKES = 10_000
    private const val POINTS_PER_STROKE = 100
    private const val MIXED = 100
    private val layer = LayerId("ink")
    private val page = PageDescriptor(PageId("s2-page"), layer, 595.0, 2400.0, contentRevision = 1)
    private val id = SceneId("s2-mixed-budget")
    private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)
        .joinToString("") { "%02x".format(it) }

    private fun readStrokes(file: File): List<StrokeObject> {
        val digest = MessageDigest.getInstance("SHA-256")
        return DataInputStream(DigestInputStream(file.inputStream().buffered(), digest)).use { input ->
            val header = ByteArray(16).also(input::readFully)
            check(header.copyOfRange(0, 8).decodeToString() == "NCSCALE1")
            val counts = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            check(counts.getInt(8) == STROKES && counts.getInt(12) == POINTS_PER_STROKE)
            val record = ByteArray(POINTS_PER_STROKE * 28)
            val buffer = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
            val strokes = List(STROKES) { index ->
                input.readFully(record)
                buffer.rewind()
                val xs = DoubleArray(POINTS_PER_STROKE)
                val ys = DoubleArray(POINTS_PER_STROKE)
                val pressure = FloatArray(POINTS_PER_STROKE)
                val times = LongArray(POINTS_PER_STROKE)
                for (point in xs.indices) {
                    xs[point] = buffer.double
                    ys[point] = buffer.double
                    pressure[point] = buffer.float
                    times[point] = buffer.long
                }
                StrokeObject(ObjectId("s2-$index"), 1, layer, BrushSpec(BrushKind.MONOLINE, 1, 4.0, 0xff395284.toInt()),
                    StrokeSamples.copyOf(xs, ys, pressure, times))
            }
            check(input.read() == -1)
            check(digest.digest().joinToString("") { "%02x".format(it) } ==
                "22eea352e0ded47f34cabc0c8b543de0126a658377a6ea286cf60130a17c6725")
            strokes
        }
    }

    private fun originals(directory: File): List<OriginalImageRef> {
        val manifest = Json.parseToJsonElement(directory.resolve("manifest.json").readText()).jsonObject
        return manifest.getValue("cases").jsonArray.map { node ->
            val entry = node.jsonObject
            val file = directory.resolve(entry.getValue("file").jsonPrimitive.content)
            val bytes = file.readBytes()
            val sha = bytes.sha256()
            check(sha == entry.getValue("sha256").jsonPrimitive.content)
            val image = checkNotNull(ImageIO.read(bytes.inputStream()))
            val size = entry.getValue("raw_size").jsonArray.map { it.jsonPrimitive.int }
            check(listOf(image.width, image.height) == size)
            OriginalImageRef(sha, bytes.size.toLong(),
                EncodedImageFormat.valueOf(entry.getValue("format").jsonPrimitive.content.uppercase()),
                image.width, image.height, entry.getValue("orientation").jsonPrimitive.int)
        }
    }

    internal data class Fixture(val root: DocumentRoot, val order: List<SceneObject>, val strokes: List<StrokeObject>,
        val mixed: List<SceneObject>, val images: List<OriginalImageRef>,
    )

    internal fun fixture(directory: File): Fixture {
        val strokes = readStrokes(directory.resolve(".generated-fixtures/scale/S2-ink-dense-page.bin"))
        val images = originals(directory.resolve("fixtures/image-orientation"))
        check(images.size == 16 && images.map { it.sha256 }.toSet().size == images.size)
        val basis = DocumentRoot.empty(id, "S2 with images and text", page.copy(contentRevision = 0))
        val style = TextStyleDraft(16.0, 0xff000000.toInt(), false, null)
        val mixed = List<SceneObject>(MIXED) { i ->
            val identity = ObjectId("mixed-$i")
            val position = PointD(15.0 + (i % 4) * 11, i * 20.0)
            if (i % 2 == 0) {
                val ref = images[(i / 2) % images.size]
                val request = ImageInsertRequest(CommandId("image-$i"), id, basis.revision, page.id, identity, position, 0.25)
                val prepared = ImageInsertRules.prepare(basis, request, ref, 100_000)
                ImageSceneObject.from((prepared as ImageInsertResult.Prepared).plan)
            } else {
                val text = "课堂记录 $i · 骨直令 📓"
                val accepted = TextPayloadDraft.create(1, text, 105.0, 26.0, style,
                    listOf(TextRunDraft(0, text.length, style)), TextPayloadBudget(64, 1, 1024))
                TextSceneObject(identity, layer, checkNotNull(accepted.payload), Affine2D(tx = position.x, ty = position.y))
            }
        }
        val order = buildList<SceneObject> {
            for ((i, stroke) in strokes.withIndex()) {
                add(stroke)
                if ((i + 1) % 100 == 0) add(mixed[i / 100])
            }
        }
        val root = DocumentRoot.compose(basis.title, SceneSnapshot.restoredObjects(id, 1, order), listOf(page))
        return Fixture(root, order, strokes, mixed, images)
    }

    @JvmStatic fun main(args: Array<String>) {
        require(args.size in 1..2)
        val (root, order, strokes, mixed, images) = fixture(File(args[0]))
        val default = DocumentBudget()
        check(MemoryDocumentAuthority.initialCapacityFailure(root, default) == DocumentRejection.OBJECT_CAPACITY)
        val spacious = default.copy(maxObjects = order.size, liveBytes = 32L * 1024 * 1024)
        check(MemoryDocumentAuthority.initialCapacityFailure(root, spacious.copy(liveBytes = default.liveBytes)) ==
            DocumentRejection.LIVE_BYTE_CAPACITY)
        check(PagedPreviewNotebook.open(root, "full-s2").failure == PreviewOpenFailure.INVALID_CONTENT)
        check(runCatching { PagedPreviewCodec.encodingWorkByteCharge(root) }.exceptionOrNull() is IllegalArgumentException)

        val owner = MemoryDocumentAuthority(root, spacious)
        val initial = owner.status()
        check(initial.liveByteCharge in 28_000_001..spacious.liveBytes)
        check(MemoryDocumentAuthority.initialCapacityFailure(root, spacious.copy(liveBytes = initial.liveByteCharge)) == null)
        check(MemoryDocumentAuthority.initialCapacityFailure(root, spacious.copy(liveBytes = initial.liveByteCharge - 1)) ==
            DocumentRejection.LIVE_BYTE_CAPACITY)
        val selected = checkNotNull(LassoRules.select(root, id, 1, page.id, listOf(
            PointD(-5.0, -5.0), PointD(55.0, -5.0), PointD(55.0, 204.0), PointD(-5.0, 204.0)), 4_000_000).plan)
        check(selected.objectIds().size >= 1_000)
        val transforms = checkNotNull(LassoRules.transform(root, id, 1, page.id, selected.objectIds(), 32.0, 8.0).plan)
        val changes = transforms.changes().map { (id, transform) ->
            val before = checkNotNull(root.scene.find(id))
            ObjectChange(before, before.copy(objectRevision = 2, transform = transform))
        }
        val patch = (SceneReducer.prepareChanges(root.scene, CommandId("s2-lasso"), changes) as PrepareResult.Prepared).patch
        val apply = DocumentCommand.PreparedCanvas(page.id, patch)
        val originalOrder = order.map { it.id }
        fun checkRoot(current: DocumentRoot, moved: Boolean) {
            check(current.scene.sceneObjects().map { it.id } == originalOrder)
            mixed.forEach { check(current.scene.findObject(it.id) === it) }
            val expected = changes.associate { it.before!!.id to it.after!!.transform }
            for (stroke in strokes) {
                val published = checkNotNull(current.scene.find(stroke.id))
                check(published.samples === stroke.samples)
                check(published.transform == if (moved) expected[stroke.id] ?: stroke.transform else stroke.transform)
            }
        }
        val committed = owner.commit(apply) as DocumentCommit.Accepted
        check((owner.commit(apply) as DocumentCommit.Accepted).receipt === committed.receipt)
        checkRoot(owner.snapshot(), true)
        args.getOrNull(1)?.let { path ->
            val output = File(path)
            check(output.isDirectory)
            S2CheckpointRecords.write(root, output.resolve("s2-before.bin"))
            S2CheckpointRecords.write(owner.snapshot(), output.resolve("s2-after.bin"))
        }
        val changed = owner.status()
        check(changed.undoCount == 1 && changed.liveByteCharge == initial.liveByteCharge)
        val revision = owner.snapshot().revision
        val delete = owner.commit(DocumentCommand.DeletePage(CommandId("s2-delete"), id, revision, page.id))
        check((delete as DocumentCommit.Rejected).reason == DocumentRejection.INVALID_PAGE)
        val copy = DocumentCommand.CopyPage(CommandId("s2-copy"), id, revision, page.id, revision,
            PageId("copy"), LayerId("copy"), emptyMap())
        check((owner.commit(copy) as DocumentCommit.Rejected).reason == DocumentRejection.INVALID_PAGE)
        val wrongObject = DocumentCommand.Canvas(page.id,
            CanvasCommand.TransformStroke(CommandId("move-image-as-ink"), id, revision, mixed.first().id,
                1, Affine2D(tx = 2.0)))
        val denied = owner.commit(wrongObject) as DocumentCommit.Rejected
        check(denied.reason == DocumentRejection.SCENE_REJECTED && denied.sceneReason == Rejection.MISSING_OBJECT)
        check(owner.snapshot().revision == revision)
        check(owner.commit(DocumentCommand.Undo(CommandId("s2-undo"), id, revision, patch.commandId)) is DocumentCommit.Accepted)
        checkRoot(owner.snapshot(), false)
        check(owner.commit(DocumentCommand.Redo(CommandId("s2-redo"), id, owner.snapshot().revision, patch.commandId))
            is DocumentCommit.Accepted)
        checkRoot(owner.snapshot(), true)
        owner.retireEditingState()
        val constrained = MemoryDocumentAuthority(root, spacious.copy(historyBytes = changed.historyByteCharge - 1))
        val refusal = constrained.commit(apply) as DocumentCommit.Rejected
        check(refusal.reason == DocumentRejection.HISTORY_CAPACITY)
        check(constrained.snapshot() === root && constrained.status().operationCount == 0)
        constrained.retireEditingState()
        val journalLimited = MemoryDocumentAuthority(root, spacious.copy(journalBytes = changed.journalByteCharge - 1))
        check((journalLimited.commit(apply) as DocumentCommit.Rejected).reason == DocumentRejection.JOURNAL_CAPACITY)
        check(journalLimited.snapshot() === root && journalLimited.status().operationCount == 0)

        val decodedBytes = images.sumOf { it.pixelWidth.toLong() * it.pixelHeight * 4L }
        val encodedBytes = images.sumOf { it.byteCount }
        println("""{"ink_objects":$STROKES,"real_points":${STROKES * POINTS_PER_STROKE},"text_objects":50,"image_objects":50,"unique_encoded_sources":${images.size},"unique_encoded_bytes":$encodedBytes,"unique_rgba_pixel_payload_bytes":$decodedBytes,"live_logical_bytes":${initial.liveByteCharge},"identity_logical_bytes":${initial.identityByteCharge},"transformed_ink_objects":${changes.size},"history_logical_bytes":${changed.historyByteCharge},"journal_logical_bytes":${changed.journalByteCharge},"one_byte_below_live_refused":true,"one_byte_below_history_kept_original":true,"one_byte_below_journal_kept_original":true,"transform_undo_redo_kept_mixed_objects":true,"legacy_preview_refused":true}""")
    }
}
