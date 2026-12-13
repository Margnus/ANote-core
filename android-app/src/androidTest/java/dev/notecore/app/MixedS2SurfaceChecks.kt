package dev.notecore.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.app.Instrumentation
import android.graphics.*
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import android.widget.FrameLayout
import dev.notecore.canvas.preview.PreviewViewport
import dev.notecore.canvas.prototype.*
import dev.notecore.document.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import org.json.JSONObject

/** Uses the pinned checkpoint fixture only; does not decode a user note or open its storage. */
@OptIn(ExperimentalAndroidInkFrame::class)
@android.annotation.TargetApi(33)
internal class MixedS2SurfaceChecks(
    private val test: Instrumentation,
    private val activity: Activity,
    private val directory: File = File(activity.cacheDir, "mixed-s2"),
) {
    private val width = 1024
    private val height = 768
    private val layer = LayerId("ink")
    private val fixtureSha = "2c13f54f3747e1f1e62a1691cc6214f3fb215fe2f6a6a4ef7709546cac3dd524"

    companion object {
        private fun awaitProfileCapture(test: Instrumentation, token: String?, phase: String) {
            if (token == null) return
            val action = "dev.notecore.app.M1_S2_$phase"
            val resume = CountDownLatch(1)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.getStringExtra("token") == token) resume.countDown()
                }
            }
            val target = test.targetContext
            target.registerReceiver(receiver, IntentFilter(action), "android.permission.DUMP", null,
                Context.RECEIVER_EXPORTED)
            try {
                test.sendStatus(0, Bundle().apply {
                    putString("m1_s2_capture_phase", phase)
                    putInt("m1_s2_capture_pid", android.os.Process.myPid())
                })
                check(resume.await(10, TimeUnit.MINUTES)) { "Profile S2 capture timed out at $phase" }
            } finally {
                target.unregisterReceiver(receiver)
            }
        }

        fun verifyPackagedProfile(test: Instrumentation, activity: Activity, captureToken: String?): String {
            check(activity.packageName == "dev.notecore.preview.profile")
            check(activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
            require(captureToken == null || captureToken.matches(Regex("[a-f0-9]{32}")))
            awaitProfileCapture(test, captureToken, "BEFORE")
            val assets = test.context.assets
            val names = checkNotNull(assets.list("m1-s2")).toSet()
            check("body" in names && names.size == 17)
            check((names - "body").all { it.matches(Regex("[a-f0-9]{64}")) })
            val folder = Files.createTempDirectory(activity.cacheDir.toPath(), "m1-s2-").toFile()
            try {
                for (name in names) {
                    assets.open("m1-s2/$name").use { input ->
                        File(folder, name).outputStream().use { output -> input.copyTo(output) }
                    }
                }
                val result = MixedS2SurfaceChecks(test, activity, folder).verifyStore()
                awaitProfileCapture(test, captureToken, "AFTER")
                return JSONObject(result).put("profilePackage", activity.packageName)
                    .put("profileProcessPid", android.os.Process.myPid()).put("packagedFixture", true).toString()
            } finally {
                check(folder.deleteRecursively())
            }
        }
    }

    private fun sha() = MessageDigest.getInstance("SHA-256")
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private class Artwork(override val id: ObjectId, override val layerId: LayerId, override val objectRevision: Long,
        override val transform: Affine2D, val width: Double, val height: Double, val image: String? = null,
        val text: String = "", val size: Float = 0f, val argb: Int = 0, val bold: Boolean = false,
    ) : SceneObject {
        override fun bounds() = transform.mapBounds(BoundsD(0.0, 0.0, width, height))
    }

    private fun DataInputStream.text(): String {
        val size = readInt()
        check(size in 0..4096)
        return ByteArray(size).also(::readFully).decodeToString(throwOnInvalidSequence = true)
    }

    private fun load(images: MutableMap<String, Bitmap>, artwork: MutableMap<ObjectId, Artwork>? = null,
                     body: File = File(directory, "body"), pressureWidth: Double? = null): SceneSnapshot {
        val hash = sha()
        return DataInputStream(DigestInputStream(body.inputStream().buffered(), hash)).use { input ->
            with(input) {
                check(ByteArray(8).also(::readFully).decodeToString() == "NCS2BIN1")
                val id = SceneId(text())
                check(readLong() == 1L && text() == "S2 with images and text" && readInt() == 1)
                check(text() == "s2-page" && text() == layer.value && readDouble() == 595.0 &&
                    readDouble() == 2400.0 && text() == "BLANK" && readLong() == 1L)
                check(readInt() == 10100)
                val objects = List(10100) {
                    val type = readUnsignedByte()
                    val key = ObjectId(text())
                    check(text() == layer.value)
                    val revision = readLong()
                    val pose = Affine2D(readDouble(), readDouble(), readDouble(), readDouble(), readDouble(), readDouble())
                    when (type) {
                        1 -> {
                            val seedBrush = BrushSpec(BrushKind.valueOf(text()), readInt(), readDouble(), readInt())
                            val brush = pressureWidth?.let { seedBrush.copy(kind = BrushKind.PRESSURE, width = it) } ?: seedBrush
                            check(readInt() == 100)
                            val x = DoubleArray(100); val y = DoubleArray(100)
                            val p = FloatArray(100); val t = LongArray(100)
                            repeat(100) { i -> x[i] = readDouble(); y[i] = readDouble(); p[i] = readFloat(); t[i] = readLong() }
                            StrokeObject(key, revision, layer, brush, StrokeSamples.copyOf(x, y, p, t), pose)
                        }
                        2 -> {
                            val digest = text(); check(digest.matches(Regex("[a-f0-9]{64}")))
                            val bytes = readLong(); val format = text()
                            val w = readInt(); val h = readInt(); val orientation = readInt()
                            check(bytes in 1..1024 * 1024 && format in setOf("JPEG", "PNG") && orientation in 1..8)
                            val image = images.getOrPut(digest) {
                                val file = File(directory, digest)
                                check(file.length() == bytes)
                                val original = file.readBytes(); check(sha().digest(original).hex() == digest)
                                checkNotNull(BitmapFactory.decodeByteArray(original, 0, original.size,
                                    BitmapFactory.Options().apply { inScaled = false; inPreferredConfig = Bitmap.Config.ARGB_8888 }))
                            }
                            check(image.width == w && image.height == h)
                            val plan = Artwork(key, layer, revision, pose, w.toDouble(), h.toDouble(), image = digest)
                            if (artwork == null) plan else {
                                artwork[key] = plan
                                MixedPreviewObjects.image(key, layer, revision, pose, digest, bytes, format, w, h, orientation)
                            }
                        }
                        3 -> {
                            val value = text(); val w = readDouble(); val h = readDouble()
                            val size = readDouble(); val color = readInt(); val bold = readBoolean()
                            check(!readBoolean() && readInt() == 1 && readInt() == 0 && readInt() == value.length)
                            check(readDouble() == size && readInt() == color && readBoolean() == bold && !readBoolean())
                            val plan = Artwork(key, layer, revision, pose, w, h, text = value,
                                size = size.toFloat(), argb = color, bold = bold)
                            if (artwork == null) plan else {
                                artwork[key] = plan
                                MixedPreviewObjects.singleStyleText(key, layer, revision, pose, value, w, h, size, color, bold)
                            }
                        }
                        else -> error("Unknown fixture object type")
                    }
                }
                check(read() == -1 && hash.digest().hex() == fixtureSha && images.size == 16)
                check(objects.count { it !is StrokeObject } == 100)
                SceneSnapshot.restoredObjects(id, 1, objects)
            }
        }
    }

    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        test.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun eventually(message: String, timeoutMillis: Long = 60_000L, condition: () -> Boolean) {
        val expires = SystemClock.uptimeMillis() + timeoutMillis
        do {
            var done = false
            onMain { done = condition() }
            if (done) return
            SystemClock.sleep(24)
        } while (SystemClock.uptimeMillis() < expires)
        error(message)
    }

    private fun raster(images: Map<String, Bitmap>, drawn: MutableSet<ObjectId>, artwork: Map<ObjectId, Artwork> = emptyMap()) =
        object : AndroidMixedInkRaster {
            override val retainedResourceBytes = images.values.sumOf { it.allocationByteCount.toLong() }
            private fun plan(obj: SceneObject) = obj as? Artwork ?: artwork[obj.id]
            override fun retainedObjectBytes(obj: SceneObject) = plan(obj)?.let { 256L + it.text.length * 2 }
            override fun draw(obj: SceneObject, canvas: Canvas, remainingScratchBytes: Long, maxWork: Long): Long? {
                val art = plan(obj) ?: return null
                val cost = canvas.width * canvas.height * 4L
                if (cost > maxWork) return null
                val t = art.transform
                canvas.concat(Matrix().apply { setValues(floatArrayOf(t.a.toFloat(), t.c.toFloat(), t.tx.toFloat(),
                    t.b.toFloat(), t.d.toFloat(), t.ty.toFloat(), 0f, 0f, 1f)) })
                canvas.clipRect(0f, 0f, art.width.toFloat(), art.height.toFloat())
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                val image = art.image?.let(images::getValue)
                if (image != null) canvas.drawBitmap(image, 0f, 0f, paint)
                else {
                    paint.color = art.argb; paint.textSize = art.size
                    paint.typeface = if (art.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    canvas.drawText(art.text, 0f, -paint.ascent(), paint)
                }
                drawn.add(obj.id)
                return cost
            }
        }

    fun verify(): String {
        val images = mutableMapOf<String, Bitmap>()
        val scene = load(images)
        val drawn = mutableSetOf<ObjectId>()
        val raster = raster(images, drawn)
        val viewport = PreviewViewport()
        viewport.configurePage(595.0, 2400.0)
        viewport.resize(width.toDouble(), height.toDouble())
        val origin = viewport.toScene(0.0, 0.0)
        val target = RectF(0f, 0f, width.toFloat(), height.toFloat())
        lateinit var executor: BoundedOwnerExecutor
        lateinit var renderer: AndroidInkFrameExperiment
        lateinit var presentation: View
        var surface: SurfaceControl? = null
        var image: AndroidInkFrameExperiment.SurfaceImage? = null
        var outcome: String? = null
        var work = 0L
        var slices = 0
        var displayed = false
        var nativeClosed = 0
        val token = FrameToken(scene.id, scene.revision, 1, 1, 1, 1)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        onMain {
            executor = BoundedOwnerExecutor(2, 64L * 1024 * 1024, "NoteCore-S2-mixed") {}
            renderer = AndroidInkFrameExperiment(token, layer, executor,
                wakeOwner = { handler.post { presentation.invalidate() } }, afterNativeClose = { nativeClosed++ })
            val root = FrameLayout(activity)
            val underlay = SurfaceView(activity)
            underlay.holder.setFormat(PixelFormat.TRANSLUCENT)
            underlay.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = Unit
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                    if (surface != null || w != width || h != height) return
                    val canvas = holder.lockHardwareCanvas()
                    try { canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR) }
                    finally { holder.unlockCanvasAndPost(canvas) }
                    surface = SurfaceControl.Builder().setName("NoteCore-mixed-S2")
                        .setBufferSize(w, h).setParent(underlay.surfaceControl).build()
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
            })
            presentation = object : View(activity) {
                override fun onDraw(canvas: Canvas) {
                    val child = surface ?: return
                    val attachment = rootSurfaceControl ?: return
                    val frame = image ?: return
                    if (!displayed && frame.ready) displayed = frame.schedule(child, attachment)
                }
            }
            root.addView(underlay, FrameLayout.LayoutParams(width, height))
            root.addView(presentation, FrameLayout.LayoutParams(width, height))
            activity.setContentView(root)
        }
        try {
            eventually("Missing original-sized surface") { surface?.isValid == true && presentation.rootSurfaceControl != null }
            onMain {
                checkNotNull(renderer.submit(scene, token, layer, origin.x, origin.y, width, height, 1 / viewport.scale, raster))
            }
            eventually("Mixed S2 did not publish: $outcome") {
                executor.drainResults(limit = 1)
                renderer.settleAfterDrain { request, ack ->
                    outcome = ack; work = request.work; slices = request.completedSlices
                    if (ack == "PUBLISHED") image = renderer.prepare(request, { it.drawColor(Color.WHITE) }, Matrix(), target, target)
                }
                image?.poll()
                presentation.invalidate()
                check(outcome == null || outcome == "PUBLISHED") { "Unexpected frame result $outcome, work=$work, slices=$slices" }
                displayed
            }
            check(work in 1..100_000_000 && drawn.size == 100)
            val bounds = IntArray(2)
            onMain { presentation.getLocationOnScreen(bounds) }
            SystemClock.sleep(250)
            val screen = checkNotNull(test.uiAutomation.takeScreenshot())
            val presentedColors = try {
                check(bounds[0] + width <= screen.width && bounds[1] + height <= screen.height)
                val colors = mutableSetOf<Int>()
                for (y in 0 until 650 step 3) for (x in 415..480) colors.add(screen.getPixel(bounds[0] + x, bounds[1] + y))
                check(Color.WHITE in colors && colors.size > 20) { "Compositor did not show mixed frame: ${colors.size} colors" }
                colors.size
            } finally { screen.recycle() }
            onMain { checkNotNull(image).closeWithoutView(); renderer.close() }
            eventually("Mixed S2 release did not drain") {
                image?.poll()
                renderer.isDrained && renderer.chargedBytes == 0L
            }
            val releasedImage = checkNotNull(image)
            check(releasedImage.callbackCount == 1 && nativeClosed == 1)
            return JSONObject().put("checkpointSha256", fixtureSha).put("strokes", 10000).put("points", 1000000)
                .put("nativeMixedDrawn", drawn.size).put("originals", images.size).put("work", work).put("slices", slices)
                .put("presentedSampleColors", presentedColors).put("uploadedRowStride", releasedImage.rowStride).put("releaseCallbacks", releasedImage.callbackCount)
                .put("chargedBytesAfterReceipt", 0).toString()
        } finally {
            onMain {
                image?.closeWithoutView()
                renderer.close()
                executor.stopAccepting()
                surface?.release()
            }
            eventually("Mixed S2 worker did not stop") { executor.status().workerStopped }
            images.values.forEach(Bitmap::recycle)
        }
    }

    fun verifySqliteStore(): String =
        MixedS2SnapshotHandoff(directory, fixtureSha).verify { body, whileBufferHeld ->
            verifyStore(body = body, whileBufferHeld = whileBufferHeld)
        }

    fun verifyPressurePage(brushWidth: Double, edit: Boolean = false, undoDuringEdit: Boolean = false,
                           appendBurst: Boolean = false): String {
        val images = mutableMapOf<String, Bitmap>()
        val artwork = mutableMapOf<ObjectId, Artwork>()
        val seed = load(images, artwork, pressureWidth = brushWidth)
        val thin = brushWidth == 16.0
        val scene = if (thin) {
            val viewport = PreviewViewport().apply { configurePage(595.0, 2400.0); resize(1024.0, 768.0) }
            val start = viewport.toScene(480.0, 354.25)
            val end = viewport.toScene(544.0, 354.25)
            val samples = StrokeSamples.copyOf(doubleArrayOf(start.x, end.x), doubleArrayOf(start.y, end.y),
                FloatArray(2), longArrayOf(0, 1))
            val mark = StrokeObject(ObjectId("s2-thin-pressure"), 1, layer,
                BrushSpec(BrushKind.PRESSURE, 1, 1.5, 0xffff00ff.toInt()), samples)
            val anchor = viewport.toScene(544.0, 422.125)
            val affineSamples = StrokeSamples.copyOf(DoubleArray(3) { it * 32 / viewport.scale },
                DoubleArray(3), floatArrayOf(0f, .125f, 0f), longArrayOf(0, 1, 2))
            val reflected = StrokeObject(ObjectId("s2-affine-pressure"), 1, layer,
                BrushSpec(BrushKind.PRESSURE, 1, 8.0, 0xffff00ff.toInt()), affineSamples,
                Affine2D(-1.0, -.5, .25, .3125, anchor.x, anchor.y))
            SceneSnapshot.restoredObjects(seed.id, seed.revision, seed.sceneObjects() + listOf(mark, reflected))
        } else seed
        val page = PageDescriptor(PageId("s2-page"), layer, 595.0, 2400.0, contentRevision = 1)
        val root = DocumentRoot.compose("S2 with images and text", scene, listOf(page))
        val drawn = ConcurrentHashMap.newKeySet<ObjectId>()
        val isolated = File(activity.cacheDir, "mixed-s2-pressure-" + UUID.randomUUID())
        val started = java.util.concurrent.atomic.AtomicBoolean()
        val holdNextFrame = java.util.concurrent.atomic.AtomicBoolean()
        val editFrameHeld = java.util.concurrent.CountDownLatch(1)
        val releaseEditFrame = java.util.concurrent.CountDownLatch(1)
        val holdLatestFrame = java.util.concurrent.atomic.AtomicBoolean()
        val latestFrameHeld = java.util.concurrent.CountDownLatch(1)
        val releaseLatestFrame = java.util.concurrent.CountDownLatch(1)
        lateinit var store: NoteStore
        lateinit var note: PagedPreviewNotebook
        lateinit var view: InkCanvasView
        lateinit var surface: InkSurfaceHost
        onMain {
            store = NoteStore.isolated(activity, isolated, beforeInkCompute = {
                started.set(true)
                if (holdNextFrame.compareAndSet(true, false)) {
                    editFrameHeld.countDown()
                    check(releaseEditFrame.await(30, java.util.concurrent.TimeUnit.SECONDS))
                }
                if (holdLatestFrame.compareAndSet(true, false)) {
                    latestFrameHeld.countDown()
                    check(releaseLatestFrame.await(30, java.util.concurrent.TimeUnit.SECONDS))
                }
            }, afterInkBufferSubmitted = {
                if (appendBurst && store.inkFramePublications == 1) holdLatestFrame.set(true)
            },
                observeWriteBoundary = { error("Dense pressure preview wrote to storage") })
            note = store.adoptMixedMemory(root, raster(images, drawn, artwork))
            check(note.strokeCount == if (thin) 10002 else 10000)
            check(note.stroke(9999).brush.width == brushWidth)
            view = InkCanvasView(activity, note, {}, { error(it) })
            surface = InkSurfaceHost(view, store)
            val parent = FrameLayout(activity)
            parent.addView(surface, FrameLayout.LayoutParams(width, height))
            activity.setContentView(parent)
            view.refreshPage()
        }
        fun windowProbes(): Pair<IntArray, IntArray> {
            val location = IntArray(2)
            val probes = IntArray(4)
            onMain {
                view.getLocationOnScreen(location)
                val v = view.viewport
                probes[0] = (v.offsetX + 2 * v.scale).toInt() + location[0]
                probes[1] = (v.offsetX + 14 * v.scale).toInt() + location[0]
                probes[2] = (v.offsetY + 900 * v.scale).toInt() + location[1]
                probes[3] = (v.offsetY + 1040 * v.scale).toInt() + location[1]
            }
            return location to probes
        }
        fun findDenseInk(image: Bitmap, probes: IntArray): Pair<Int, Int>? {
            for (y in probes[2]..probes[3]) for (x in probes[0]..probes[1]) {
                val pixel = image.getPixel(x, y)
                if (Color.blue(pixel) - Color.red(pixel) >= 40 && Color.red(pixel) < 170) return x to y
            }
            return null
        }
        fun visibleInk(): Boolean {
            val (location, probes) = windowProbes()
            val deadline = SystemClock.uptimeMillis() + 20_000L
            do {
                val image = test.uiAutomation.takeScreenshot()
                if (image != null) {
                    try {
                        val denseInk = findDenseInk(image, probes) != null
                        val thinInk = !thin || (480 until 544).all { x ->
                            fun color(y: Int) = image.getPixel(location[0] + x, location[1] + y)
                            val horizontal = color(354)
                            val row = 390 + (x - 480) / 2
                            val affine = color(row)
                            Color.red(horizontal) >= 240 && Color.blue(horizontal) >= 240 && Color.green(horizontal) in 113..143 &&
                                Color.red(affine) >= 240 && Color.blue(affine) >= 240 && Color.green(affine) in 176..207 &&
                                Color.green(color(row - 1)) >= 245 && Color.green(color(row + 1)) >= 245
                        }
                        if (denseInk && thinInk) return true
                    } finally { image.recycle() }
                }
                SystemClock.sleep(200)
            } while (SystemClock.uptimeMillis() < deadline)
            return false
        }
        val wide = brushWidth == 8.0
        val resize = wide && !edit
        var handedBack = false
        val transition = org.json.JSONArray()
        val burstRows = listOf(354, 408, 455)
        val burstProbes = JSONObject()
        var originalArgb = 0L
        var finalStrokeCount = 0
        try {
            val publicationTimeout = if (wide || thin) 240_000L else 120_000L
            eventually("Pressure page did not publish to SurfaceControl", timeoutMillis = publicationTimeout) {
                store.inkFramePublications == 1 && store.inkFrameDraws > 0 && view.width == width
            }
            check(visibleInk()) { "Committed ink missing from initial native window" }
            if (edit) {
                val (location, probes) = windowProbes()
                val baseline = checkNotNull(test.uiAutomation.takeScreenshot())
                val oldProbe = try {
                    checkNotNull(findDenseInk(baseline, probes)).also { (x, y) ->
                        originalArgb = Integer.toUnsignedLong(baseline.getPixel(x, y))
                    }
                } finally { baseline.recycle() }
                holdNextFrame.set(true)
                val committedAt = editDensePressurePage(note, view, store, burstRows.first(), 10000)
                check(editFrameHeld.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
                    "The committed revision did not enter the worker"
                }
                repeat(3) {
                    SystemClock.sleep(100)
                    val image = checkNotNull(test.uiAutomation.takeScreenshot())
                    try {
                        transition.put(JSONObject()
                            .put("afterCommitMs", SystemClock.uptimeMillis() - committedAt)
                            .put("originalArgb", Integer.toUnsignedLong(image.getPixel(oldProbe.first, oldProbe.second)))
                            .put("editArgb", Integer.toUnsignedLong(image.getPixel(location[0] + 505, location[1] + 354))))
                    } finally { image.recycle() }
                }
                onMain { check(store.inkFramePublications == 1 && note.snapshot().revision == 2L) }
                if (appendBurst) {
                    editDensePressurePage(note, view, store, burstRows[1], 10001)
                    editDensePressurePage(note, view, store, burstRows[2], 10002)
                    onMain { check(store.inkFramePublications == 1 && note.snapshot().revision == 4L) }
                    check(visibleInk())
                    burstProbes.put("beforePrefix", org.json.JSONArray(captureDenseEditPixels(view, burstRows)))
                }
                if (undoDuringEdit) {
                    onMain {
                        check(note.undo() && note.snapshot().revision == 3L)
                        view.refreshPage()
                    }
                    awaitDenseEditPixel(view, "Undone pressure edit is still visible", visible = false)
                }
                releaseEditFrame.countDown()
                if (appendBurst) {
                    check(latestFrameHeld.await(publicationTimeout, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        "The latest revision did not start after presenting the complete prefix"
                    }
                    onMain { check(store.inkFramePublications == 2 && note.snapshot().revision == 4L) }
                    check(visibleInk())
                    burstProbes.put("afterPrefix", org.json.JSONArray(captureDenseEditPixels(view, burstRows)))
                    releaseLatestFrame.countDown()
                }
                eventually("Dense pressure edit did not publish", timeoutMillis = publicationTimeout) {
                    store.inkFramePublications == (if (appendBurst) 3 else 2) && store.inkFrameDraws > 1
                }
                check(visibleInk()) { "Original pressure ink missing after edit" }
                awaitDenseEditPixel(view, "Replacement frame has wrong pressure edit visibility", visible = !undoDuringEdit)
                if (appendBurst) burstProbes.put("afterFinal", org.json.JSONArray(captureDenseEditPixels(view, burstRows)))
            }
            if (resize) {
                onMain { surface.layoutParams = FrameLayout.LayoutParams(960, 720) }
                eventually("Pressure page did not republish at the resized viewport", timeoutMillis = 120_000) {
                    store.inkFramePublications == 2 && store.inkFrameDraws > 1 && view.width == 960
                }
                check(visibleInk()) { "Committed ink missing after resize" }
            }
            onMain {
                val current = note.snapshot()
                if (edit) {
                    val expectedRevision = if (appendBurst) 4L else if (undoDuringEdit) 3L else 2L
                    val expectedObjects = if (appendBurst) 10103 else if (undoDuringEdit) 10100 else 10101
                    check(current.revision == expectedRevision && current.scene.objectCount == expectedObjects)
                    check(scene.sceneObjects().all { current.scene.findObject(it.id) === it })
                    finalStrokeCount = note.totalStrokeCount
                } else check(current === root)
                check(store.finishMixedMemory(note) === current)
                check(ControlledMixedToolSession.requiresStagedPressure(note)) // The old window may draw before native retirement settles.
                handedBack = true
            }
            eventually("Pressure page did not release its native buffer") { !store.inkOwnerRetained }
            onMain { check(store.beginOwnerRetirement() == StoreRetirementRequest.STARTED) }
            eventually("Pressure store did not retire") { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
            val frameCount = if (appendBurst) 3 else if (wide) 2 else 1
            check(store.inkReleaseCallbacks == frameCount && store.inkChargedBytes == 0L && drawn.size == 100)
            check(started.get())
            check(isolated.listFiles().orEmpty().isEmpty())
            return JSONObject().put("checkpointSha256", fixtureSha).put("width", brushWidth)
                .put("publications", frameCount).put("releases", frameCount).put("resizedCommittedPixel", resize)
                .put("thinColumns", if (thin) 64 else 0)
                .put("affineColumns", if (thin) 64 else 0)
                .put("rootPreserved", true).put("filesWritten", 0).apply {
                    if (edit) {
                        put("editedRevision", if (appendBurst) 4 else if (undoDuringEdit) 3 else 2)
                            .put("strokeCount", finalStrokeCount)
                            .put("originalArgbBeforeEdit", originalArgb).put("heldTransition", transition)
                        if (undoDuringEdit) put("staleAppendClearedBeforeRelease", true)
                        if (appendBurst) put("burstProbeRows", org.json.JSONArray(burstRows)).put("burstProbes", burstProbes)
                    }
                }.toString()
        } finally {
            releaseEditFrame.countDown()
            releaseLatestFrame.countDown()
            onMain {
                if (!handedBack) {
                    store.finishMixedMemory(note)
                    store.beginOwnerRetirement()
                }
                activity.setContentView(FrameLayout(activity))
            }
        }
    }

    private fun editDensePressurePage(note: PagedPreviewNotebook, view: InkCanvasView, store: NoteStore,
                                      row: Int, oldStrokeCount: Int): Long {
        val color = 0xffff2200.toInt()
        val down = SystemClock.uptimeMillis()
        fun stylus(action: Int, x: Float, ordinal: Long) {
            val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS }
            val position = MotionEvent.PointerCoords().apply { this.x = x; y = row + .5f; pressure = 1f; size = 1f }
            val event = MotionEvent.obtain(down, down + ordinal, action, 1, arrayOf(pointer), arrayOf(position),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
            try { check(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        check(!denseEditPixel(view, row)) { "The edit probe already matches before input" }
        onMain {
            val root = note.snapshot()
            check(note.totalStrokeCount == oldStrokeCount)
            check(note.selectPen(color, 16.0, BrushKind.PRESSURE))
            view.penColor = color
            view.penWidth = 16.0
            view.penKind = BrushKind.PRESSURE
            stylus(MotionEvent.ACTION_DOWN, 480f, 0)
            stylus(MotionEvent.ACTION_MOVE, 525f, 1)
            check(note.hasActiveStroke && note.snapshot() === root && store.inkFramePublications == 1)
        }
        awaitDenseEditPixel(view, "Active pressure ink missing from native window", row = row)
        var committedAt = 0L
        onMain {
            stylus(MotionEvent.ACTION_UP, 540f, 2)
            committedAt = SystemClock.uptimeMillis()
            check(!note.hasActiveStroke && !note.hasPendingStroke && note.totalStrokeCount == oldStrokeCount + 1)
            val stroke = note.stroke(oldStrokeCount)
            check(stroke.brush.kind == BrushKind.PRESSURE && stroke.samples.size == 3)
            check((0 until stroke.samples.size).all { stroke.samples.pressure(it) == 1f })
        }
        return committedAt
    }

    private fun awaitDenseEditPixel(view: InkCanvasView, failure: String, visible: Boolean = true, row: Int = 354) {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (denseEditPixel(view, row) != visible) {
            check(SystemClock.uptimeMillis() < deadline) { failure }
            SystemClock.sleep(100)
        }
    }

    private fun denseEditPixel(view: InkCanvasView, row: Int): Boolean {
        val color = captureDenseEditPixels(view, listOf(row)).single().toInt()
        return Color.red(color) >= 224 && Color.green(color) < 80 && Color.blue(color) < 80
    }

    private fun captureDenseEditPixels(view: InkCanvasView, rows: List<Int>): List<Long> {
        val location = IntArray(2)
        onMain { view.getLocationOnScreen(location) }
        val image = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            return rows.map { Integer.toUnsignedLong(image.getPixel(location[0] + 505, location[1] + it)) }
        } finally {
            image.recycle()
        }
    }

    fun verifyStore(detachAfterSchedule: Boolean = false, retireAfterSchedule: Boolean = false, highlighter: Boolean = false,
                    body: File = File(directory, "body"), pressure: Boolean = false,
                    whileBufferHeld: (() -> Unit)? = null): String {
        // This is a correctness observation on debug emulators, not a frame latency threshold.
        val frameObservationMillis = 240_000L
        val images = mutableMapOf<String, Bitmap>()
        val artwork = mutableMapOf<ObjectId, Artwork>()
        val scene = load(images, artwork, body)
        val page = PageDescriptor(PageId("s2-page"), layer, 595.0, 2400.0, contentRevision = 1)
        val root = DocumentRoot.compose("S2 with images and text", scene, listOf(page))
        check(PagedPreviewNotebook.open(root, "legacy-refusal").notebook == null)
        val drawn = ConcurrentHashMap.newKeySet<ObjectId>()
        val raster = raster(images, drawn, artwork)
        val isolated = File(activity.cacheDir, "mixed-s2-store-" + UUID.randomUUID())
        lateinit var store: NoteStore
        lateinit var note: PagedPreviewNotebook
        lateinit var view: InkCanvasView
        lateinit var surfaceHost: InkSurfaceHost
        var handedBack: DocumentRoot? = null
        var finishRequested = false
        var connectedAtRetirement = false
        var removalStayedQueued = false
        var allowRetirementSettlement = false
        var retirementRequested: StoreRetirementRequest? = null
        val penKind = when { pressure -> BrushKind.PRESSURE; highlighter -> BrushKind.HIGHLIGHTER; else -> BrushKind.MONOLINE }
        val pen = 0xffff2200.toInt()
        onMain {
            store = NoteStore.isolated(activity, isolated, afterInkBufferSubmitted = {
                if ((detachAfterSchedule || retireAfterSchedule) && store.inkFramePublications == 2 && !finishRequested) {
                    finishRequested = true
                    Handler(Looper.getMainLooper()).postAtFrontOfQueue {
                        if (detachAfterSchedule) {
                            activity.finish()
                        } else {
                            connectedAtRetirement = view.isAttachedToWindow && view.rootSurfaceControl != null
                            handedBack = store.finishMixedMemory(note)
                            retirementRequested = store.beginOwnerRetirement()
                            val image = NoteStore::class.java.getDeclaredField("inkImage")
                                .apply { isAccessible = true }.get(store)
                            removalStayedQueued = image?.let {
                                it.javaClass.getDeclaredField("removalQueuedOnDraw")
                                    .apply { isAccessible = true }.getBoolean(it)
                            } == true
                        }
                    }
                }
            }, maySettleInkRelease = { !retireAfterSchedule || !finishRequested || allowRetirementSettlement })
            note = store.adoptMixedMemory(root, raster)
            check(note.strokeCount == 10000 && note.totalStrokeCount == 10000)
            check(runCatching { note.captureRecovery() }.exceptionOrNull() is IllegalArgumentException)
            val parent = FrameLayout(activity)
            view = InkCanvasView(activity, note, {}, { error(it) })
            check(note.selectPen(pen, 16.0, penKind))
            view.penColor = pen
            view.penWidth = 16.0
            view.penKind = penKind
            surfaceHost = InkSurfaceHost(view, store)
            parent.addView(surfaceHost, FrameLayout.LayoutParams(width, height))
            activity.setContentView(parent)
            view.refreshPage()
        }
        try {
            eventually("NoteStore did not publish the canonical mixed frame", frameObservationMillis) {
                store.inkFramePublications == 1 && store.inkFrameDraws > 0
            }
            val location = IntArray(2)
            val down = SystemClock.uptimeMillis()
            fun touch(phase: Int, y: Float, x: Float = 500f) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), phase, x, y, 0)
                try { check(view.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            fun stylus(phase: Int, x: Float, force: Float, ordinal: Long) {
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_STYLUS }
                val position = MotionEvent.PointerCoords().apply {
                    this.x = x; y = 354.5f; this.pressure = force; size = 1f
                }
                val event = MotionEvent.obtain(down, down + ordinal, phase, 1, arrayOf(pointer), arrayOf(position),
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
                try { check(view.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            fun samplePixels(points: List<Pair<Int, Int>>): List<Int> {
                val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
                try { return points.map { (x, y) -> bitmap.getPixel(location[0] + x, location[1] + y) } }
                finally { bitmap.recycle() }
            }
            val samples = when {
                pressure -> listOf(490 to 354, 490 to 356, 535 to 356, 535 to 354)
                highlighter -> listOf(510 to 354, 514 to 354)
                else -> listOf(500 to 354)
            }
            fun channels(pixel: Int) = listOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            fun agrees(first: List<Int>, second: List<Int>) = first.zip(second).all { (a, b) ->
                channels(a).zip(channels(b)).all { (x, y) -> kotlin.math.abs(x - y) <= 6 }
            }
            fun once(color: Int): Int {
                val blend = channels(color).zip(channels(pen)).map { (background, foreground) ->
                    (background * 128 + foreground * 127 + 127) / 255
                }
                return Color.rgb(blend[0], blend[1], blend[2])
            }
            onMain { view.getLocationOnScreen(location) }
            val original = if (highlighter || pressure) samplePixels(samples) else emptyList()
            onMain {
                if (pressure) {
                    stylus(MotionEvent.ACTION_DOWN, 480f, 0f, 0)
                    for (i in 1..128) stylus(MotionEvent.ACTION_MOVE, 480f + 25f * i / 128, 0f, i.toLong())
                    stylus(MotionEvent.ACTION_MOVE, 520f, 1f, 129)
                    stylus(MotionEvent.ACTION_MOVE, 540f, 1f, 130)
                } else if (highlighter) {
                    touch(MotionEvent.ACTION_DOWN, 354f, 480f)
                    touch(MotionEvent.ACTION_MOVE, 354f, 545f)
                    touch(MotionEvent.ACTION_MOVE, 354f, 488f)
                } else {
                    touch(MotionEvent.ACTION_DOWN, 345f)
                    touch(MotionEvent.ACTION_MOVE, 365f)
                }
                check(note.hasActiveStroke && note.snapshot() === root)
            }
            SystemClock.sleep(180)
            if (highlighter) {
                eventually("Active highlighter did not release the static SurfaceControl frame") {
                    note.hasActiveStroke && view.needsUnifiedInkComposition && !store.inkOwnerRetained
                }
            }
            var active = samplePixels(samples)
            if (pressure) {
                fun pressureVisible(pixels: List<Int>) = agrees(listOf(pixels[1], pixels[3]), listOf(original[1], pen)) &&
                    listOf(0, 2).all { Color.blue(original[it]) - Color.blue(pixels[it]) >= 150 }
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (!pressureVisible(active) && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(100)
                    active = samplePixels(samples)
                }
                check(pressureVisible(active)) { "Unexpected active pressure pixels: ${active.map(::channels)}" }
            } else if (highlighter) {
                val expected = original.map(::once)
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (!agrees(active, expected) && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(100)
                    active = samplePixels(samples)
                }
                check(agrees(active, expected) && !agrees(active, original.map { once(once(it)) })) {
                    "Unexpected active brush pixels: " +
                        "actual=${active.map(::channels)}, once=${expected.map(::channels)}"
                }
            } else {
                val color = active.single()
                check(Color.red(color) >= 224 && Color.green(color) < 80 && Color.blue(color) < 80) {
                    "Missing active overlay pixel: ${Integer.toHexString(color)}"
                }
            }
            onMain {
                check(store.inkFramePublications == 1 && note.hasActiveStroke)
                if (pressure) stylus(MotionEvent.ACTION_UP, 545f, 1f, 131)
                else if (highlighter) touch(MotionEvent.ACTION_UP, 354f, 545f) else touch(MotionEvent.ACTION_UP, 370f)
                check(!note.hasActiveStroke && !note.hasPendingStroke && note.changeVersion == 2L)
                check(note.totalStrokeCount == 10001 && note.strokeCount == 10001)
                val stroke = note.stroke(10000)
                check(stroke.brush.kind == penKind)
                if (pressure) check((0 until stroke.samples.size).map(stroke.samples::pressure) == List(129) { 0f } + List(3) { 1f })
                val current = note.snapshot().scene
                check(artwork.keys.all { current.findObject(it) === scene.findObject(it) })
            }
            eventually("NoteStore did not republish edit revision", frameObservationMillis) { store.inkFramePublications == 2 }
            var pressureEdgeDelta = 0
            val committed = if (highlighter || pressure) {
                SystemClock.sleep(250)
                samplePixels(samples).also { pixels ->
                    val stable = if (pressure) {
                        pressureEdgeDelta = listOf(0, 2).maxOf { index ->
                            channels(active[index]).zip(channels(pixels[index])).maxOf { (a, b) -> kotlin.math.abs(a - b) }
                        }
                        agrees(listOf(pixels[1], pixels[3]), listOf(original[1], pen)) && pressureEdgeDelta <= 16
                    } else agrees(active, pixels)
                    check(stable) {
                        "Brush presentation changed at commit: active=${active.map(::channels)}, " +
                            "committed=${pixels.map(::channels)}"
                    }
                }
            } else emptyList()
            onMain { surfaceHost.layoutParams = FrameLayout.LayoutParams(960, 720) }
            eventually("NoteStore did not publish the resized viewport", frameObservationMillis) {
                view.width == 960 && view.height == 720 && store.inkFramePublications == 3
            }
            if (detachAfterSchedule) {
                eventually("Scheduled frame did not lose its actual window") {
                    finishRequested && !view.isAttachedToWindow && view.rootSurfaceControl == null
                }
                eventually("Detached window did not release its scheduled buffer") { !store.inkOwnerRetained }
            } else if (retireAfterSchedule) {
                eventually("Connected retirement was not requested") { retirementRequested != null }
                onMain {
                    check(connectedAtRetirement && removalStayedQueued && store.inkChargedBytes > 0) {
                        "Attached ViewRoot retirement overtook the queued buffer or released without settlement"
                    }
                    allowRetirementSettlement = true
                }
                eventually("Connected retirement did not return its queued frame", 15_000) {
                    retirementRequested == StoreRetirementRequest.STARTED && !store.inkOwnerRetained
                }
                onMain {
                    check(connectedAtRetirement && view.isAttachedToWindow && view.rootSurfaceControl != null)
                    check(store.activeDocumentId == null && handedBack?.revision == 2L)
                    check(handedBack?.scene?.objectCount == 10101)
                }
            } else {
                val resized = IntArray(2)
                onMain {
                    check(note.changeVersion == 2L && note.totalStrokeCount == 10001)
                    val stroke = note.stroke(10000)
                    val x = when {
                        pressure -> stroke.samples.x(130)
                        highlighter -> (stroke.samples.x(0) + stroke.samples.x(1)) / 2
                        else -> stroke.samples.x(1)
                    }
                    val center = view.viewport.toView(x, stroke.samples.y(1))
                    view.getLocationOnScreen(resized)
                    resized[0] += center.x.toInt()
                    resized[1] += center.y.toInt()
                }
                SystemClock.sleep(250)
                val resizedImage = checkNotNull(test.uiAutomation.takeScreenshot())
                try {
                    val ink = resizedImage.getPixel(resized[0], resized[1])
                    val visible = if (highlighter) Color.red(ink) > Color.green(ink) + 50 && Color.blue(ink) < 161
                        else Color.red(ink) > 180 && Color.green(ink) < 120 && Color.blue(ink) < 120
                    check(visible) {
                        "Resized window did not show committed ink: ${Integer.toHexString(ink)}"
                    }
                } finally { resizedImage.recycle() }
            }
            if (!retireAfterSchedule) {
                onMain {
                    if (whileBufferHeld != null) {
                        check(store.inkOwnerRetained && store.inkChargedBytes > 0 && store.inkReleaseCallbacks == 2)
                        whileBufferHeld()
                    }
                    handedBack = checkNotNull(store.finishMixedMemory(note))
                    check(store.activeDocumentId == null && handedBack?.revision == 2L)
                }
                eventually("Resized frame release did not drain") { !store.inkOwnerRetained }
                onMain { check(store.beginOwnerRetirement() == StoreRetirementRequest.STARTED) }
            }
            eventually("Store did not settle") { store.ownerRetirementStatus().phase == StoreOwnerPhase.RETIRED }
            check(drawn.size == 100 && store.inkReleaseCallbacks == 3 && store.inkChargedBytes == 0L)
            check(isolated.listFiles().orEmpty().isEmpty())
            return JSONObject().put("checkpointSha256", fixtureSha).put("beforeStrokes", 10000)
                .put("afterStrokes", 10001).put("mixedObjects", drawn.size).put("revision", handedBack?.revision)
                .put("windowPublications", store.inkFramePublications).put("releaseCallbacks", store.inkReleaseCallbacks)
                .put("resizedViewport", "960x720").put("resizedCommittedPixel", !detachAfterSchedule && !retireAfterSchedule)
                .put("windowConnectedAtQueuedRetirement", connectedAtRetirement)
                .put("connectedRemovalStayedQueued", removalStayedQueued)
                .put("windowDetachedAfterBufferQueued", detachAfterSchedule).put("activeOverlayPixel", true)
                .put("legacyCaptureRejected", true).put("filesWritten", 0).apply {
                    if (pressure) put("pressure", JSONObject()
                        .put("sampleCount", 132)
                        .put("probes", org.json.JSONArray(samples.map { listOf(it.first, it.second) }))
                        .put("backgroundRgb", org.json.JSONArray(original.map(::channels)))
                        .put("activeRgb", org.json.JSONArray(active.map(::channels)))
                        .put("committedRgb", org.json.JSONArray(committed.map(::channels)))
                        .put("maxEdgeChannelDelta", pressureEdgeDelta))
                    if (highlighter) put("highlighter", JSONObject()
                        .put("alpha", 127).put("retrace", true)
                        .put("sampleXs", org.json.JSONArray(samples.map { it.first }))
                        .put("backgroundRgb", org.json.JSONArray(original.map(::channels)))
                        .put("activeRgb", org.json.JSONArray(active.map(::channels)))
                        .put("committedRgb", org.json.JSONArray(committed.map(::channels))))
                }.toString()
        } finally {
            onMain {
                allowRetirementSettlement = true
                if (handedBack == null) {
                    note.cancelStroke()
                    store.finishMixedMemory(note)
                    store.beginOwnerRetirement()
                }
            }
            eventually("Store retained rendering resources") { !store.inkOwnerRetained }
            images.values.forEach(Bitmap::recycle)
        }
    }
}
