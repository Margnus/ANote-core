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

    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 2 || (args.size == 3 && args.last() == "--app-viewport"))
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

        val hostWorkLimit = 100_000_000L
        val workLimit = if (appViewport) {
            val (job, failure) = execute(hostWorkLimit)
            check(failure.failure in setOf("raster-work-budget", "page-work-budget") && failure.pixels == null)
            check(owner.receive(job, WorkResult.Succeeded(failure)))
            check(owner.acknowledge(job) == BrushRenderAckPoc.FAILED)
            check(owner.chargedBytes == 0L)
            raster.painted.clear()
            200_000_000L // Finish only to measure the missing margin at the actual viewport geometry.
        } else hostWorkLimit
        val (job, result) = execute(workLimit)
        check(result.failure == null) { "${result.failure}: work=${job.pageWork}, slices=${job.completedPageSlices}" }
        check(raster.painted == fixture.mixed.map { it.id }.toSet()) { "Painted ${raster.painted.size} mixed objects" }
        check(owner.receive(job, WorkResult.Succeeded(result)))
        check(owner.acknowledge(job) == BrushRenderAckPoc.PUBLISHED)
        val reader = checkNotNull(owner.borrow(job))
        val digest = ByteArray(grid.width * grid.height * 4) { reader.byteAt(it).toByte() }.sha()
        if (!appViewport) check(digest == "0c7e08be1a8dc79efb7e5d94e4eb2c6b2dcce6d25183477a778480d852df0f58")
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
        println("""{"status":"passed","stroke_objects":${fixture.strokes.size},"points":${fixture.strokes.sumOf { it.samples.size }},"mixed_objects_rasterized":${raster.painted.size},"originals":${originals.size},"viewport":[${grid.width},${grid.height}],"page_units_per_pixel":${grid.pixelSize},"work":${job.pageWork},"host_work_limit":$hostWorkLimit,"fits_host_limit":${!appViewport},"completed_run_work_limit":$workLimit,"one_below_measured_work_refused":true,"failed_retry_retained_previous_frame":true,"slices":${job.completedPageSlices},"peak_logical_reservation":${job.peakBytes},"rgba_sha256":"$digest","fixture_font_sha256":"$fontHash","single_publication_after_last_slice":true,"reader_retirement_drained":true,"scope":"JVM full canonical S2, Java2D fixture image/text adapter, existing common staged renderer and owner. Mobile host wiring, glyph parity and physical memory are unmeasured."}""")
    }
}
