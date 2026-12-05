package dev.notecore.app

import android.app.Instrumentation
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import dev.notecore.canvas.prototype.*
import dev.notecore.document.*
import java.io.File
import java.util.UUID

@OptIn(ExperimentalAndroidInkFrame::class)
internal object MixedPressureToolChecks {
    fun verify(test: Instrumentation, context: Context) {
        val directory = File(context.cacheDir, "mixed-pressure-" + UUID.randomUUID())
        check(directory.mkdir())
        lateinit var store: NoteStore
        fun onMain(block: () -> Unit) {
            var result: Result<Unit>? = null
            test.runOnMainSync { result = runCatching(block) }
            checkNotNull(result).getOrThrow()
        }
        try {
            onMain {
                val layer = LayerId("ink")
                fun pressure(id: String, x: Double) = StrokeObject(ObjectId(id), 1, layer, BrushSpec(BrushKind.PRESSURE, 1, 8.0, -1),
                    StrokeSamples.copyOf(doubleArrayOf(x), doubleArrayOf(100.0), floatArrayOf(0f), longArrayOf(0)))
                val first = pressure("z-first", 40.0)
                val second = pressure("a-second", 80.0)
                val text = MixedPreviewObjects.singleStyleText(ObjectId("text"), layer, 1, Affine2D(), "Mixed", 90.0, 120.0, 12.0, -1, false)
                val root = DocumentRoot.compose("Mixed", SceneSnapshot.restoredObjects(SceneId("pressure-tools"), 1, listOf(first, text, second)),
                    listOf(PageDescriptor(PageId("page"), layer, 595.0, 842.0, contentRevision = 1)))
                store = NoteStore.isolated(context, directory, observeWriteBoundary = { error("Controlled tool session attempted a write") })
                val note = store.adoptMixedMemory(root, object : AndroidMixedInkRaster {
                    override val retainedResourceBytes = 0L
                    override fun retainedObjectBytes(obj: SceneObject): Long? = if (obj === text) 512L else null
                    override fun draw(obj: SceneObject, canvas: Canvas, remainingScratchBytes: Long, maxWork: Long): Long =
                        error("This test adopts a document without attaching a canvas")
                })
                fun box(top: Double, bottom: Double) =
                    listOf(PointD(35.0, top), PointD(85.0, top), PointD(85.0, bottom), PointD(35.0, bottom))
                check(note.eraseStrokes(listOf(PointD(40.0, 103.5)), .5) && note.snapshot() === root)
                check(note.lassoSelect(box(103.0, 104.0)) && note.selectedStrokeIds.isEmpty())
                check(note.lassoSelect(box(99.0, 101.0)) && note.selectedStrokeIds == listOf(first.id, second.id))
                check(note.transformSelection(0.0, 10.0) && note.changeVersion == 2L)
                check(note.lassoSelect(box(99.0, 101.0)) && note.selectedStrokeIds.isEmpty())
                check(note.undo() && note.changeVersion == 3L)
                check(note.eraseStrokes(listOf(PointD(35.0, 100.0), PointD(85.0, 100.0)), .5))
                check(note.changeVersion == 4L && note.snapshot().scene.sceneObjects() == listOf(text))
                check(note.undo() && note.changeVersion == 5L && !note.canUndo)
                check(note.snapshot().scene.sceneObjects().map { it.id } == listOf(first.id, text.id, second.id))
                check(note.redo() && note.changeVersion == 6L && note.snapshot().scene.sceneObjects() == listOf(text))
                check(store.finishMixedMemory(note)?.scene?.findObject(text.id) === text)
                check(store.beginOwnerRetirement() == StoreRetirementRequest.STARTED)
            }
            val deadline = SystemClock.uptimeMillis() + 10_000
            var retired = false
            do {
                onMain { retired = store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
                if (!retired) SystemClock.sleep(24)
            } while (!retired && SystemClock.uptimeMillis() < deadline)
            check(retired && directory.listFiles()!!.isEmpty())
        } finally {
            directory.delete()
        }
    }
}
