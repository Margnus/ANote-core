package dev.notecore.document

import dev.notecore.canvas.prototype.*
import kotlin.test.*

class ControlledMixedToolSessionTest {
    private val layer = LayerId("ink")
    private val page = PageDescriptor(PageId("page"), layer, 595.0, 842.0, contentRevision = 1)
    private val first = pressure("z-first", 40.0)
    private val second = pressure("a-second", 80.0)
    private val text = MixedPreviewObjects.singleStyleText(ObjectId("text"), layer, 1, Affine2D(tx = 60.0),
        "Mix", 60.0, 25.0, 12.0, -1, false)
    private val root = DocumentRoot.compose("mixed", SceneSnapshot.restoredObjects(SceneId("mixed-tool"), 1,
        listOf(first, text, second)), listOf(page))

    @Test fun controlledToolsUsePressureGeometryAndKeepOneCommandPerGesture() {
        val note = ControlledMixedToolSession.open(root, "mixed-tool", {})
        assertTrue(note.eraseStrokes(listOf(PointD(40.0, 103.5)), .5))
        assertSame(root, note.snapshot())
        assertTrue(note.lassoSelect(box(103.0, 104.0)))
        assertTrue(note.selectedStrokeIds.isEmpty())
        assertTrue(note.lassoSelect(box(99.0, 101.0)))
        assertEquals(listOf(first.id, second.id), note.selectedStrokeIds)
        assertSame(root, note.snapshot()); assertFalse(note.canUndo)
        assertTrue(note.transformSelection(0.0, 10.0))
        assertEquals(2L, note.changeVersion)
        assertTrue(note.lassoSelect(box(99.0, 101.0)))
        assertTrue(note.selectedStrokeIds.isEmpty())
        assertTrue(note.lassoSelect(box(109.0, 111.0)))
        assertEquals(listOf(first.id, second.id), note.selectedStrokeIds)
        assertTrue(note.undo()); assertEquals(3L, note.changeVersion)
        assertTrue(note.eraseStrokes(listOf(PointD(35.0, 100.0), PointD(85.0, 100.0)), .5))
        assertEquals(4L, note.changeVersion)
        assertEquals(listOf(text), note.snapshot().scene.sceneObjects())
        assertTrue(note.undo()); assertEquals(5L, note.changeVersion)
        assertEquals(listOf(first.id, text.id, second.id), note.snapshot().scene.sceneObjects().map { it.id })
        assertSame(text, note.snapshot().scene.findObject(text.id))
        assertSame(first.samples, note.snapshot().scene.find(first.id)?.samples)
        assertFalse(note.canUndo)
        assertTrue(note.redo()); assertEquals(6L, note.changeVersion)
        assertEquals(listOf(text), note.snapshot().scene.sceneObjects())
        assertFailsWith<IllegalArgumentException> { note.captureRecovery() }
    }

    @Test fun interruptedOrOverBudgetQueryCannotPublishPriorHits() {
        val note = PagedPreviewNotebook.openMixedMemoryPreview(root, "interrupted", {})
        var changed = false
        note.installMixedStrokeHitQuery { _, _, _, _ ->
            if (!changed) {
                changed = true
                assertTrue(note.rename("new content while query was pending"))
                MixedStrokeHitResult(listOf(first.id, second.id), null)
            } else MixedStrokeHitResult(listOf(first.id), PreviewFailureKind.CAPACITY)
        }
        val gesture = listOf(PointD(40.0, 100.0))
        assertFalse(note.eraseStrokes(gesture, .5))
        assertEquals(PreviewFailureKind.DOCUMENT_REJECTED, note.lastFailure?.kind)
        val renamed = note.snapshot()
        assertEquals(2L, renamed.revision)
        assertTrue(root.scene.sceneObjects().zip(renamed.scene.sceneObjects()).all { (a, b) -> a === b })
        assertFalse(note.eraseStrokes(gesture, .5))
        assertEquals(PreviewFailureKind.CAPACITY, note.lastFailure?.kind)
        assertSame(renamed, note.snapshot())
        assertTrue(note.beginStroke(200.0, 200.0, 1f, 0))
        assertFalse(note.eraseStrokes(gesture, .5))
        assertEquals(PreviewFailureKind.ACTIVE_STROKE, note.lastFailure?.kind)
        assertTrue(note.hasActiveStroke)
        note.cancelStroke()
    }

    @Test fun controlledPressurePlanReadsTheAcceptedPrefixAndLeavesSamplesForCommit() {
        val note = ControlledMixedToolSession.open(root, "pressure-render", {})
        assertTrue(note.selectPen(-16777216, 16.0, BrushKind.PRESSURE))
        assertTrue(note.beginStroke(110.0, 100.0, 0f, 1))
        assertTrue(note.appendStroke(130.0, 100.0, 1f, 2))
        val preview = ControlledActivePressurePreview()
        val first = assertNotNull(preview.update(note))
        assertSame(first, preview.update(note))
        assertSame(root, note.snapshot())
        assertTrue(note.endStroke(150.0, 100.0, .5f, 3))
        assertNull(preview.update(note))
        val stroke = note.stroke(2)
        assertEquals(listOf(0f, 1f, .5f), (0 until stroke.samples.size).map(stroke.samples::pressure))
        assertNotNull(ControlledMixedToolSession.committedPressurePlans(stroke))
        assertFailsWith<IllegalArgumentException> { note.captureRecovery() }
    }

    @Test fun longPressurePreviewReusesSealedSegmentsAndMatchesCommitAcrossArenaChunks() {
        val note = ControlledMixedToolSession.open(root, "pressure-long", {})
        val preview = ControlledActivePressurePreview()
        assertTrue(note.selectPen(0x80000000.toInt(), 16.0, BrushKind.PRESSURE))
        assertTrue(note.beginStroke(0.0, 150.0, 0f, 0))
        fun pressure(i: Int) = (i % 17) / 16f
        var previous: ControlledPressureFrame? = null
        var previousPoints = 0
        for (i in 1..1022) {
            assertTrue(note.appendStroke(i / 2.0, 150.0, pressure(i), i.toLong()))
            if (i !in listOf(128, 129, 256, 257, 512, 513, 1022)) continue
            val frame = assertNotNull(preview.update(note))
            assertEquals(i / 128, frame.sealedSegmentCount)
            assertSame(frame, preview.update(note))
            previous?.let {
                val sealed = (previousPoints - 1) / 128
                for (segment in 0 until sealed) assertSame(it.plans[segment], frame.plans[segment])
            }
            previous = frame
            previousPoints = i + 1
        }
        assertSame(root, note.snapshot())
        val active = assertNotNull(previous)
        assertEquals(8, active.plans.size)
        // Duplicate terminal sample makes the centreline and pressure identical at the retained prefix.
        assertTrue(note.endStroke(1022 / 2.0, 150.0, pressure(1022), 1023))
        val stroke = note.stroke(2)
        assertEquals(1024, stroke.samples.size)
        for (i in 0..1022) assertEquals(pressure(i), stroke.samples.pressure(i))
        val committed = assertNotNull(ControlledMixedToolSession.committedPressurePlans(stroke))
        assertEquals(active.plans.size, committed.size)
        for (segment in 0..6) {
            val before = active.plans[segment]; val after = committed[segment]
            assertEquals(before.vertexCount, after.vertexCount)
            for (vertex in 0 until before.vertexCount) {
                assertEquals(before.x(vertex), after.x(vertex)); assertEquals(before.y(vertex), after.y(vertex))
            }
        }
        assertNull(preview.update(note))
        assertTrue(note.beginStroke(12.0, 130.0, 0f, 0))
        assertNotSame(active.plans[0], assertNotNull(preview.update(note)).plans.single())
        note.cancelStroke()
        assertNull(preview.update(note))
        println("C1 pressure tail: 1024 committed samples, 8 segments, 7 sealed plans preserved")
    }

    private fun box(top: Double, bottom: Double) =
        listOf(PointD(35.0, top), PointD(85.0, top), PointD(85.0, bottom), PointD(35.0, bottom))

    private fun pressure(id: String, x: Double) = StrokeObject(ObjectId(id), 1, layer, BrushSpec(BrushKind.PRESSURE, 1, 8.0, -1),
        StrokeSamples.copyOf(doubleArrayOf(x), doubleArrayOf(100.0), floatArrayOf(0f), longArrayOf(0)))
}
