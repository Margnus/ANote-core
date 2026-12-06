package dev.notecore.canvas.prototype

import dev.notecore.canvas.preview.PreviewViewport
import dev.notecore.document.ImageSceneObject
import dev.notecore.document.S2MixedAuthorityProbe
import dev.notecore.document.TextSceneObject
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO

/** JVM fixture adapter for the same worker used by the mobile hosts. */
object S2MixedStagedRender {
    private const val HOST_WORK_LIMIT = 100_000_000L
    private const val MEASUREMENT_WORK_LIMIT = 400_000_000L

    private fun ByteArray.sha() = MessageDigest.getInstance("SHA-256").digest(this)
        .joinToString("") { "%02x".format(it) }

    private class FixtureRaster(private val originals: Map<String, BufferedImage>, private val font: Font) : MixedPageRasterPoc {
        override val retainedResourceBytes = originals.values.sumOf { it.width * it.height * 4L }
        val painted = mutableSetOf<ObjectId>()

        override fun retainedObjectBytes(obj: SceneObject): Long? = when (obj) {
            is ImageSceneObject -> obj.payloadCharge.takeIf { obj.original.sha256 in originals }
            is TextSceneObject -> obj.payload.logicalByteCharge.takeIf { obj.payload.runCount == 1 }
            else -> null
        }

        override fun rasterize(obj: SceneObject, grid: BrushTileGridPoc, target: ByteArray,
            scratchBytes: Long, maxWork: Long, cancelled: () -> Boolean,
        ): Long? {
            // Logical fixture charge for the raster allocation, clear, draw and byte transfer.
            val work = target.size * 3L
            if (scratchBytes < target.size || maxWork < work || cancelled()) return null
            val image = BufferedImage(grid.width, grid.height, BufferedImage.TYPE_INT_ARGB_PRE)
            val graphics = image.createGraphics()
            try {
                graphics.scale(1 / grid.pixelSize, 1 / grid.pixelSize)
                graphics.translate(-grid.origin.x, -grid.origin.y)
                val t = obj.transform
                graphics.transform(AffineTransform(t.a, t.b, t.c, t.d, t.tx, t.ty))
                when (obj) {
                    is ImageSceneObject -> {
                        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                        graphics.drawImage(originals.getValue(obj.original.sha256), 0, 0, null)
                    }
                    is TextSceneObject -> {
                        val payload = obj.payload
                        val style = payload.run(0).style
                        graphics.clip(Rectangle2D.Double(0.0, 0.0, payload.width, payload.height))
                        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                        check(style.fontRequest == null)
                        graphics.font = font.deriveFont(if (style.bold) Font.BOLD else Font.PLAIN, style.size.toFloat())
                        graphics.color = Color(style.argb, true)
                        graphics.drawString(payload.text, 0f, graphics.fontMetrics.ascent.toFloat())
                    }
                    else -> return null
                }
            } finally {
                graphics.dispose()
            }
            if (cancelled()) return null
            val pixels = (image.raster.dataBuffer as DataBufferInt).data
            if (pixels.any { it ushr 24 != 0 }) painted.add(obj.id)
            for ((index, argb) in pixels.withIndex()) {
                val offset = index * 4
                target[offset] = (argb ushr 16).toByte()
                target[offset + 1] = (argb ushr 8).toByte()
                target[offset + 2] = argb.toByte()
                target[offset + 3] = (argb ushr 24).toByte()
            }
            return work
        }
    }

    private fun measurePressure(fixture: S2MixedAuthorityProbe.Fixture, grid: BrushPixelGridPoc,
        raster: FixtureRaster, fontHash: String,
    ) {
        val layer = fixture.root.page(0).layerId
        val mixedIds = fixture.mixed.map { it.id }.toSet()
        val profiles = listOf(25 to 4.0, 50 to 4.0, 75 to 4.0, 100 to 4.0, 100 to 8.0, 100 to 16.0)
        val observations = profiles.map { (percent, pressureWidth) ->
            var index = 0
            var pressureStrokes = 0
            val objects = fixture.order.map { obj ->
                if (obj is StrokeObject && index++ * 37 % 100 < percent) {
                    pressureStrokes++
                    obj.copy(brush = obj.brush.copy(kind = BrushKind.PRESSURE, width = pressureWidth))
                } else obj
            }
            check(index == 10_000 && pressureStrokes == 100 * percent)
            val thin = pressureWidth == 16.0
            val pageObjects = if (thin) {
                val samples = StrokeSamples.copyOf(doubleArrayOf(480.0, 544.0).map { grid.origin.x + it * grid.pixelSize }.toDoubleArray(),
                    DoubleArray(2) { grid.origin.y + 354.25 * grid.pixelSize }, FloatArray(2), longArrayOf(0, 1))
                val horizontal = StrokeObject(ObjectId("s2-thin-pressure"), 1, layer,
                    BrushSpec(BrushKind.PRESSURE, 1, 1.5, 0xffff00ff.toInt()), samples)
                val affineSamples = StrokeSamples.copyOf(DoubleArray(3) { it * 32 * grid.pixelSize },
                    DoubleArray(3), floatArrayOf(0f, .125f, 0f), longArrayOf(0, 1, 2))
                val reflected = StrokeObject(ObjectId("s2-affine-pressure"), 1, layer,
                    BrushSpec(BrushKind.PRESSURE, 1, 8.0, 0xffff00ff.toInt()), affineSamples,
                    Affine2D(-1.0, -.5, .25, .3125, grid.origin.x + 544 * grid.pixelSize, grid.origin.y + 422.125 * grid.pixelSize))
                objects + listOf(horizontal, reflected)
            } else objects
            val scene = SceneSnapshot.restoredObjects(fixture.root.scene.id, fixture.root.revision, pageObjects)
            val frame = FrameToken(scene.id, scene.revision, 1, 1, 1, 1)
            val owner = BrushRenderOwnerPoc(frame, layer, 48L * 1024 * 1024, 64L * 1024 * 1024)
            fun execute(limit: Long, target: BrushPixelGridPoc = grid, retry: Boolean = false): BrushRenderJobPoc {
                val previousCharge = owner.chargedBytes
                val admission = owner.admitPage(scene, frame, layer, target, 2L * 1024 * 1024,
                    maxEdgeTests = limit, staged = true, mixedRaster = raster, retryAtLowerSampling = retry)
                val job = (admission as BrushRenderAdmissionPoc.Accepted).job
                var result: BrushRenderComputationPoc
                do {
                    result = job.executeSlice()
                    check(owner.borrow(job) == null && owner.chargedBytes == previousCharge + job.peakBytes)
                } while (result.more)
                val failure = result.failure
                if (failure != null) {
                    check(failure in setOf("page-work-budget", "raster-work-budget", "page-object-raster")) { failure }
                    check(result.pixels == null)
                }
                check(owner.receive(job, WorkResult.Succeeded(result)))
                val expectedAck = if (failure == null) BrushRenderAckPoc.PUBLISHED else BrushRenderAckPoc.FAILED
                check(owner.acknowledge(job) == expectedAck)
                if (failure != null) check(owner.chargedBytes == previousCharge)
                return job
            }
            raster.painted.clear()
            val host = execute(HOST_WORK_LIMIT)
            val job = if (host.pageFailure == null) host else execute(MEASUREMENT_WORK_LIMIT)
            check(job.pageFailure == null && raster.painted == mixedIds) {
                "Pressure $percent% at width $pressureWidth: ${job.pageFailure}"
            }
            check((job.pageWork <= HOST_WORK_LIMIT) == (host.pageFailure == null))
            fun digest(source: BrushRenderJobPoc = job): String {
                val reader = checkNotNull(owner.borrow(source))
                return try { ByteArray(grid.width * grid.height * 4) { reader.byteAt(it).toByte() }.sha() }
                finally { owner.returnReader(reader) }
            }
            fun strip(source: BrushRenderJobPoc, row: (Int) -> Int): List<List<Int>> {
                val reader = checkNotNull(owner.borrow(source))
                return try { (480 until 544).map { x -> (0..3).map { reader.byteAt((row(x) * grid.width + x) * 4 + it) } } }
                finally { owner.returnReader(reader) }
            }
            val affineRow: (Int) -> Int = { 390 + (it - 480) / 2 }
            val rgba = digest()
            if (percent == 100) {
                val denied = execute(job.pageWork - 1)
                check(denied.pageFailure != null && rgba == digest())
            }
            val retryResult = if (percent == 100) {
                val exact = execute(MEASUREMENT_WORK_LIMIT, retry = true)
                check(exact.pageFailure == null && exact.primaryBudgetFailureWork == 0L && digest(exact) == rgba)
                val exactStrip = if (thin) strip(exact) { 354 } else emptyList()
                val exactAffine = if (thin) strip(exact, affineRow) else emptyList()
                val capped = execute(HOST_WORK_LIMIT, retry = true)
                val cappedRgba = if (capped.pageFailure == null) digest(capped) else null
                val cappedStrip = if (thin && cappedRgba != null) strip(capped) { 354 } else emptyList()
                val cappedAffine = if (thin && cappedRgba != null) strip(capped, affineRow) else emptyList()
                if (thin) {
                    check(cappedAffine == exactAffine && cappedAffine.all { it == listOf(64, 0, 64, 64) }) { cappedAffine }
                    for (offset in listOf(-1, 1)) {
                        check(strip(capped) { affineRow(it) + offset }.all { it == listOf(0, 0, 0, 0) })
                    }
                }
                val lowered = exact.pageWork > HOST_WORK_LIMIT
                val current = if (lowered) {
                    val oneSample = BrushFrameGridPoc(grid.origin, grid.width, grid.height, grid.pixelSize, 1)
                    val cold = execute(MEASUREMENT_WORK_LIMIT, oneSample)
                    check(cold.pageFailure == null)
                    check(thin && cappedRgba != null && capped.pageWork in (cold.pageWork + 1)..HOST_WORK_LIMIT)
                    check(cappedStrip == exactStrip && cappedStrip.all { it == listOf(128, 0, 128, 128) })
                    check((strip(cold) { 354 } + strip(cold, affineRow)).all { it == listOf(0, 0, 0, 0) })
                    check(cappedRgba != digest(cold))
                    cold
                } else {
                    check(cappedRgba == rgba && capped.pageWork == exact.pageWork)
                    capped
                }
                check((capped.primaryBudgetFailureWork > 0) == lowered)
                val currentRgba = digest(current)
                val denied = execute(1L, retry = true)
                check(denied.pageFailure == "page-work-budget" && denied.primaryBudgetFailureWork > 0)
                check(digest(current) == currentRgba)
                """, "exact_pressure_spans": {"work":${exact.pageWork},"rgba_sha256":"$rgba","matches_previous":true,"capped_work":${capped.pageWork},"published":${cappedRgba != null},"lowered_sampling":$lowered,"thin_columns_preserved":${cappedStrip.size},"affine_columns_preserved":${cappedAffine.size},"failed_retries_preserve_previous_frame":true}"""
            } else ""
            owner.close()
            check(owner.isDrained && owner.chargedBytes == 0L)
            val failure = host.pageFailure?.let { "\"$it\"" } ?: "null"
            """{"pressure_percent":$percent,"pressure_strokes":$pressureStrokes,"pressure_width":$pressureWidth,"work":${job.pageWork},"slices":${job.completedPageSlices},"peak_logical_reservation":${job.peakBytes},"host_failure":$failure,"host_slices":${host.completedPageSlices},"rgba_sha256":"$rgba"$retryResult}"""
        }
        println("""{"status":"passed","stroke_objects":${fixture.strokes.size},"points":${fixture.strokes.sumOf { it.samples.size }},"mixed_objects":${mixedIds.size},"originals":${fixture.images.size},"viewport":[${grid.width},${grid.height}],"host_work_limit":$HOST_WORK_LIMIT,"measurement_work_limit":$MEASUREMENT_WORK_LIMIT,"full_pressure_one_below_refused_and_previous_frame_preserved":true,"fixture_font_sha256":"$fontHash","observations":[${observations.joinToString(",")}]}""")
    }

    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 2 || (args.size == 3 && args.last() in setOf("--app-viewport", "--pressure-matrix")))
        val appViewport = args.size == 3
        val directory = File(args[0])
        val fontFile = File(args[1])
        val font = Font.createFonts(fontFile).first()
        check(font.canDisplay('课'))
        val fontHash = fontFile.readBytes().sha()
        val fixture = S2MixedAuthorityProbe.fixture(directory)
        val scene = fixture.root.scene
        val expected = fixture.images.associateBy { it.sha256 }
        val originals = directory.resolve("fixtures/image-orientation").listFiles()!!.mapNotNull { file ->
            val bytes = file.readBytes()
            val key = bytes.sha()
            val source = expected[key] ?: return@mapNotNull null
            val image = checkNotNull(ImageIO.read(bytes.inputStream()))
            check(image.width == source.pixelWidth && image.height == source.pixelHeight)
            key to image
        }.toMap()
        check(expected.keys == originals.keys)
        val raster = FixtureRaster(originals, font)
        val grid = if (appViewport) {
            val viewport = PreviewViewport().apply { configurePage(fixture.root.page(0).width, fixture.root.page(0).height); resize(1024.0, 768.0) }
            BrushFrameGridPoc(viewport.toScene(0.0, 0.0), 1024, 768, pixelSize = 1 / viewport.scale, samplesPerAxis = 2)
        } else BrushFrameGridPoc(PointD(0.0, 0.0), 128, 512, pixelSize = 5.0, samplesPerAxis = 2)
        if (args.last() == "--pressure-matrix") return measurePressure(fixture, grid, raster, fontHash)
        val layer = fixture.root.page(0).layerId
        val frame = FrameToken(scene.id, scene.revision, 1, 1, 1, 1)
        val total = 64L * 1024 * 1024
        val working = 2L * 1024 * 1024
        val owner = BrushRenderOwnerPoc(frame, layer, 48L * 1024 * 1024, total)
        check((owner.admitPage(scene, frame, layer, grid, working, staged = true) as BrushRenderAdmissionPoc.Rejected)
            .reason == "page-object-budget")
        fun execute(maxWork: Long): Pair<BrushRenderJobPoc, BrushRenderComputationPoc> {
            val previouslyCharged = owner.chargedBytes
            val admission = owner.admitPage(scene, frame, layer, grid, working, maxEdgeTests = maxWork, staged = true,
                mixedRaster = raster)
            val job = (admission as BrushRenderAdmissionPoc.Accepted).job
            var result: BrushRenderComputationPoc
            do {
                result = job.executeSlice()
                check(owner.borrow(job) == null && owner.chargedBytes == previouslyCharged + job.peakBytes)
            } while (result.more)
            return job to result
        }

        val hostWorkLimit = HOST_WORK_LIMIT
        val (job, result) = execute(hostWorkLimit)
        check(result.failure == null) { "${result.failure}: work=${job.pageWork}, slices=${job.completedPageSlices}" }
        check(raster.painted == fixture.mixed.map { it.id }.toSet()) { "Painted ${raster.painted.size} mixed objects" }
        check(owner.receive(job, WorkResult.Succeeded(result)))
        check(owner.acknowledge(job) == BrushRenderAckPoc.PUBLISHED)
        val reader = checkNotNull(owner.borrow(job))
        val digest = ByteArray(grid.width * grid.height * 4) { reader.byteAt(it).toByte() }.sha()
        val expectedDigest = if (appViewport) "ce44c649af8c3f50a3d03be5a06c3aa1bc5b69527db04a56606e2ba771e260ad"
            else "0c7e08be1a8dc79efb7e5d94e4eb2c6b2dcce6d25183477a778480d852df0f58"
        check(digest == expectedDigest) { "Unexpected full-frame digest: $digest" }
        owner.returnReader(reader)
        val (denied, failure) = execute(job.pageWork - 1)
        check(failure.failure in setOf("page-work-budget", "raster-work-budget") && failure.pixels == null)
        check(owner.receive(denied, WorkResult.Succeeded(failure)))
        check(owner.acknowledge(denied) == BrushRenderAckPoc.FAILED)
        val previous = checkNotNull(owner.borrow(job))
        owner.close()
        check(!owner.isDrained)
        owner.returnReader(previous)
        check(owner.isDrained && owner.chargedBytes == 0L)
        println("""{"status":"passed","stroke_objects":${fixture.strokes.size},"points":${fixture.strokes.sumOf { it.samples.size }},"mixed_objects_rasterized":${raster.painted.size},"originals":${originals.size},"viewport":[${grid.width},${grid.height}],"page_units_per_pixel":${grid.pixelSize},"work":${job.pageWork},"host_work_limit":$hostWorkLimit,"fits_host_limit":true,"one_below_measured_work_refused":true,"failed_retry_retained_previous_frame":true,"slices":${job.completedPageSlices},"peak_logical_reservation":${job.peakBytes},"rgba_sha256":"$digest","fixture_font_sha256":"$fontHash","single_publication_after_last_slice":true,"reader_retirement_drained":true,"scope":"JVM full canonical S2, Java2D fixture image/text adapter, existing common staged renderer and owner. Mobile host wiring, glyph parity and physical memory are unmeasured."}""")
    }
}
