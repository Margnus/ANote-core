package dev.notecore.app

import android.app.Instrumentation
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.FrameLayout
import dev.notecore.canvas.prototype.*
import dev.notecore.document.*
import java.io.File
import java.util.UUID

@OptIn(ExperimentalAndroidInkFrame::class)
internal object MixedPressureToolChecks {
    fun verifyPresentation(test: Instrumentation, host: Activity) {
        val directory = File(host.cacheDir, "pressure-presentation-" + UUID.randomUUID())
        check(directory.mkdir())
        lateinit var store: NoteStore
        lateinit var note: PagedPreviewNotebook
        lateinit var view: InkCanvasView
        lateinit var root: DocumentRoot
        fun onMain(block: () -> Unit) {
            var result: Result<Unit>? = null
            test.runOnMainSync { result = runCatching(block) }
            checkNotNull(result).getOrThrow()
        }
        fun waitFor(condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            do {
                var ready = false
                onMain { ready = condition() }
                if (ready) return
                SystemClock.sleep(25)
            } while (SystemClock.uptimeMillis() < deadline)
            error("Pressure presentation did not settle")
        }
        fun pressurePixels(bitmap: Bitmap, x: Int, y: Int, highPressure: Boolean = true): Boolean {
            fun halfDark(px: Int, py: Int): Boolean {
                val color = bitmap.getPixel(x + px, y + py)
                return Color.red(color) in 125..130 && Color.green(color) in 125..130 && Color.blue(color) in 125..130
            }
            return halfDark(50, 100) && halfDark(65, 100) &&
                bitmap.getPixel(x + 50, y + 105) == Color.WHITE &&
                (if (highPressure) halfDark(130, 105) else bitmap.getPixel(x + 130, y + 105) == Color.WHITE)
        }
        fun fallback(highPressure: Boolean = true) {
            val image = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(image))
                check(pressurePixels(image, 0, 0, highPressure)) { "Incorrect active or fallback pressure pixels" }
            } finally { image.recycle() }
        }
        try {
            onMain {
                val layer = LayerId("ink")
                val text = MixedPreviewObjects.singleStyleText(ObjectId("text"), layer, 1, Affine2D(), "Mixed", 16.0, 16.0, 12.0, -1, false)
                root = DocumentRoot.compose("Pressure", SceneSnapshot.restoredObjects(SceneId("pressure-presentation"), 1, listOf(text)),
                    listOf(PageDescriptor(PageId("page"), layer, 200.0, 200.0, contentRevision = 1)))
                store = NoteStore.isolated(host, directory, observeWriteBoundary = { error("Controlled session attempted a write") })
                note = store.adoptMixedMemory(root, object : AndroidMixedInkRaster {
                    override val retainedResourceBytes = 0L
                    override fun retainedObjectBytes(obj: SceneObject): Long? = if (obj === text) 512L else null
                    override fun draw(obj: SceneObject, canvas: Canvas, remainingScratchBytes: Long, maxWork: Long): Long = 1
                })
                view = InkCanvasView(host, note, {}, { error(it) })
                view.penKind = BrushKind.PRESSURE; view.penWidth = 16.0; view.penColor = 0x80000000.toInt()
                val parent = FrameLayout(host)
                parent.addView(InkSurfaceHost(view, store), FrameLayout.LayoutParams(200, 200))
                host.setContentView(parent)
                view.refreshPage()
            }
            waitFor { store.inkFramePublications == 1 }
            onMain {
                val start = SystemClock.uptimeMillis()
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS }
                fun touch(action: Int, x: Float, pressure: Float, offset: Long) {
                    val position = MotionEvent.PointerCoords().apply { this.x = x; y = 100f; this.pressure = pressure; size = 1f }
                    val event = MotionEvent.obtain(start, start + offset, action, 1, arrayOf(pointer), arrayOf(position),
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
                    try { check(view.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN, 30f, 0f, 0)
                for (sample in 1..128) touch(MotionEvent.ACTION_MOVE, 30f + sample * 35f / 128, 0f, sample.toLong())
                fallback(highPressure = false) // Present the first sealed segment before adding the tail.
                check(view.pressurePathConversions == (1 to 0))
                touch(MotionEvent.ACTION_MOVE, 80f, 1f, 129)
                fallback(highPressure = false)
                check(view.pressurePathConversions == (1 to 1))
                touch(MotionEvent.ACTION_MOVE, 150f, 1f, 130)
                check(note.snapshot() === root && note.hasActiveStroke)
                fallback()
                check(view.pressurePathConversions == (1 to 2))
                fallback()
                check(view.pressurePathConversions == (1 to 2))
                touch(MotionEvent.ACTION_UP, 170f, 1f, 131)
                check(view.pressurePathConversions == (0 to 0))
                check(note.changeVersion == 2L && !note.hasActiveStroke)
                val stroke = note.stroke(0)
                check(stroke.brush.kind == BrushKind.PRESSURE)
                check((0 until stroke.samples.size).map(stroke.samples::pressure) == List(129) { 0f } + List(3) { 1f })
                fallback()
            }
            waitFor { store.inkFramePublications == 2 }
            val location = IntArray(2)
            onMain { view.getLocationOnScreen(location) }
            val deadline = SystemClock.uptimeMillis() + 5_000
            var visible: Boolean
            do {
                val image = checkNotNull(test.uiAutomation.takeScreenshot())
                try { visible = pressurePixels(image, location[0], location[1]) } finally { image.recycle() }
                if (!visible) SystemClock.sleep(100)
            } while (!visible && SystemClock.uptimeMillis() < deadline)
            check(visible) { "Incorrect pressure pixels in the published SurfaceControl frame" }
            onMain {
                check(store.finishMixedMemory(note)?.revision == 2L)
                check(store.beginOwnerRetirement() == StoreRetirementRequest.STARTED)
            }
            waitFor { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
            check(directory.listFiles()!!.isEmpty())
        } finally {
            directory.delete()
        }
    }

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
