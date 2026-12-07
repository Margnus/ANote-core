package dev.notecore.canvas.prototype

import java.security.MessageDigest

object AtlasCompositionProbe {
    @JvmStatic fun main(args: Array<String>) {
        val grid = BrushTileGridPoc(PointD(0.0, 0.0), 32, 32)
        val layer = LayerId("ink")
        val frame = FrameToken(SceneId("composition-test"), 1, 1, 1, 1, 1)
        val samples = StrokeSamples.copyOf(doubleArrayOf(2.0, 12.0, 20.0, 28.0),
            doubleArrayOf(2.0, 23.0, 11.0, 29.0), floatArrayOf(0.0f, 1.0f, 0.5f, 1.0f), longArrayOf(0, 1, 2, 3))
        val kinds = listOf(BrushKind.PRESSURE, BrushKind.MONOLINE, BrushKind.HIGHLIGHTER)
        val masks = kinds.mapIndexed { i, kind ->
            val stroke = StrokeObject(ObjectId("stroke-$i"), 1, layer, BrushSpec(kind, 1, 8.0, 0xff224466.toInt()), samples)
            val catalog = (ChunkedBrushPoc.build(frame, stroke) as ChunkedBrushBuild.Ready).catalog
            (catalog.renderSwept(frame, grid, reuseCrossingRows = true) as BrushTileBuild.Ready).tile
        }
        val colors = listOf(0xf0bc13, 0xc020de, 0x10349a)
        fun run(): Pair<Long, String> {
            val atlas = BrushTilePixelsPoc.Companion.Composition(frame, layer, grid)
            val start = System.nanoTime()
            repeat(5000) { for (i in masks.indices) check(atlas.over(masks[i], colors[i], { false })) }
            val elapsed = System.nanoTime() - start
            val pixels = atlas.finish()
            val data = ByteArray(pixels.logicalBytes.toInt()) { pixels.byteAt(it).toByte() }
            val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            return elapsed to sha
        }
        repeat(4) { run() }
        val measured = List(7) { run() }
        check(measured.map { it.second }.toSet().size == 1)
        println(measured.joinToString(",") { it.first.toString() })
        println(measured[0].second)
        println(masks.map { mask ->
            val counts = (mask.coverageRectangle.top until mask.coverageRectangle.bottom).flatMap { y ->
                (mask.coverageRectangle.left until mask.coverageRectangle.right).map { x ->
                    val a = mask.alphaByte(x, y)
                    if (a == 0 || a == 255) a else 1
                }
            }.groupingBy { it }.eachCount()
            counts.toSortedMap()
        })
    }
}
