package dev.notecore.canvas.prototype

import dev.notecore.canvas.preview.PreviewViewport
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile

/** Runs the App's staged CPU raster with its fixed 1,900-stroke fixture and viewport. */
object StagedDensePrefixProfile {
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @JvmStatic fun main(args: Array<String>) {
        val fixture = File(args[0])
        val sha = MessageDigest.getInstance("SHA-256")
        val fixtureSha = sha.digest(fixture.readBytes()).hex()
        check(fixtureSha == "22eea352e0ded47f34cabc0c8b543de0126a658377a6ea286cf60130a17c6725")
        val scene = SceneSnapshot.restored(SceneId("dense-profile"), 1, SweptDensePageProbe.read(fixture, 1900, true))
        val frame = FrameToken(scene.id, scene.revision, 1, 1, 1, 1)
        val viewport = PreviewViewport().apply { configurePage(595.0, 2400.0); resize(1024.0, 768.0) }
        val grid = BrushFrameGridPoc(viewport.toScene(0.0, 0.0), 1024, 768, 1 / viewport.scale)

        fun render(): Triple<Long, StagedBrushPagePoc, BrushTilePixelsPoc> {
            val staged = StagedBrushPagePoc(scene, frame, LayerId("ink"), grid, 2L * 1024 * 1024, 100_000_000)
            val start = System.nanoTime()
            var step: StagedBrushPagePoc.Step
            do { step = staged.advance { false } } while (step.more)
            val elapsed = System.nanoTime() - start
            return Triple(elapsed, staged, checkNotNull(step.pixels) { "Staged render failed: $step" })
        }

        repeat(2) { render() }
        val runs = List(5) { render() }
        val path = File(args[1]).toPath()
        Recording().use { recording ->
            recording.enable("jdk.ExecutionSample").withStackTrace().withPeriod(Duration.ofMillis(4))
            recording.start()
            repeat(4) { render() }
            recording.stop()
            recording.dump(path)
        }
        val samples = mutableMapOf<String, Int>()
        RecordingFile(path).use { events ->
            while (events.hasMoreEvents()) {
                val frames = events.readEvent().stackTrace?.frames ?: continue
                val classes = frames.map { it.method.type.name.substringAfterLast('.') }
                val methods = frames.map { it.method.name }
                if ("StagedBrushPagePoc" !in classes) continue
                val phase = when {
                    "SweptDiscGeometryPoc" in classes || "BrushPathPlanner" in classes -> "geometry_or_path"
                    "queryChunks" in methods || "PackedRTreePoc" in classes -> "spatial_index"
                    "renderUnion" in methods -> "raster_union"
                    "over" in methods -> "composition"
                    "build" in methods && "ChunkedBrushPoc\$Companion" in classes -> "catalog_build"
                    else -> "other_staged"
                }
                samples[phase] = (samples[phase] ?: 0) + 1
            }
        }
        val atlasSha = runs.map { (_, _, atlas) -> sha.digest(ByteArray(atlas.logicalBytes.toInt()) { atlas.byteAt(it).toByte() }).hex() }
        check(atlasSha.distinct().size == 1)
        val staged = runs.first().second
        check(runs.all { it.second.work == staged.work && it.second.slices == staged.slices })
        val counts = samples.toSortedMap().entries.joinToString(",") { "\"${it.key}\":${it.value}" }
        println("""{"fixture_sha256":"$fixtureSha","atlas_sha256":"${atlasSha.first()}","slices":${staged.slices},"work":${staged.work},"sample_ns":${runs.map { it.first }},"jfr_counts":{$counts}}""")
    }
}
