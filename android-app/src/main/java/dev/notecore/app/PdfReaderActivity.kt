package dev.notecore.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Current-page raster and normalized ink host for internal PDF review. */
internal class PdfReaderActivity : Activity() {
    private lateinit var store: PdfLibraryStore
    private lateinit var base: dev.notecore.storage.StoredPdf
    internal var openFailure: Exception? = null
        private set
    private var saving = false
    private lateinit var titleView: TextView
    internal lateinit var pageLabel: TextView
    internal lateinit var renderStatus: TextView
    internal lateinit var annotationStatus: TextView
    internal lateinit var previousButton: Button
    internal lateinit var nextButton: Button
    internal lateinit var saveButton: Button
    internal lateinit var exportButton: Button
    internal lateinit var imageView: ImageView
    internal lateinit var annotationOverlay: PdfAnnotationOverlayView
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NoteCore-pdf-reader")
    }
    private val main = Handler(Looper.getMainLooper())
    private var renderer: PdfRenderer? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var currentBitmap: Bitmap? = null
    private var currentIndex = 0
    private var pageCount = 1
    private var ready = false
    private var closeQueued = false
    private var sourceSha256 = ""
    private var strokesByPage: Array<MutableList<PdfInkStroke>> = emptyArray()
    private var annotationsLoaded = false
    private var dirty = false
    private var activePointerId = -1
    private var discardDialog: AlertDialog? = null
    private var rangeDialog: AlertDialog? = null
    private var pendingExport: PendingExport? = null
    private val exportOwnership = PdfExportOwnership()
    @Volatile private var generation = 0L
    @Volatile private var destroyed = false

    internal val pageStrokeCount: Int
        get() = strokesByPage.getOrNull(currentIndex)?.size ?: 0
    internal val hasUnsavedAnnotations: Boolean get() = dirty

    private data class PendingExport(val revision: Long, val selection: List<Int>, val quality: PdfExportQuality)

    private class RetainedState(
        val base: dev.notecore.storage.StoredPdf,
        val pageIndex: Int,
        val pages: Array<MutableList<PdfInkStroke>>,
        val dirty: Boolean,
        val pendingExport: PendingExport?,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PdfLibraryStore(this)
        val id = requireNotNull(intent.getStringExtra(EXTRA_ID))
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "PDF 笔记"
        pageCount = intent.getIntExtra(EXTRA_PAGE_COUNT, 1).coerceAtLeast(1)
        sourceSha256 = intent.getStringExtra(EXTRA_SHA256).orEmpty()
        val retained = lastNonConfigurationInstance as? RetainedState
        if (retained != null) {
            currentIndex = retained.pageIndex.coerceIn(0 until pageCount)
            strokesByPage = retained.pages
            dirty = retained.dirty
            pendingExport = retained.pendingExport
            base = retained.base
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xffe9edf2.toInt())
        }
        setContentView(root)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        header.addView(button("返回") { requestExit() }.apply { contentDescription = "pdf-back" })
        titleView = TextView(this).apply {
            text = title; textSize = 17f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setTextColor(0xff253247.toInt()); setPadding(dp(8), 0, dp(8), 0)
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(header)
        val pages = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), dp(4))
        }
        previousButton = button("上一页") { showPage(currentIndex - 1) }
        previousButton.contentDescription = "pdf-previous"
        nextButton = button("下一页") { showPage(currentIndex + 1) }
        nextButton.contentDescription = "pdf-next"
        pageLabel = TextView(this).apply {
            text = "1/$pageCount"; textSize = 15f; gravity = Gravity.CENTER
            setTextColor(0xff253247.toInt()); setPadding(dp(12), 0, dp(12), 0)
            contentDescription = "pdf-page-label"
        }
        pages.addView(previousButton); pages.addView(pageLabel); pages.addView(nextButton)
        root.addView(pages)
        renderStatus = TextView(this).apply {
            text = "正在打开 PDF…"; textSize = 13f; setTextColor(0xff5d6b7c.toInt())
            setPadding(dp(20), 0, dp(20), dp(6)); contentDescription = "pdf-render-status"
        }
        root.addView(renderStatus)
        val annotationBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), dp(6))
        }
        saveButton = button("保存批注") { saveAnnotations() }.apply {
            contentDescription = "pdf-save-annotations"
            isEnabled = false
        }
        exportButton = button("导出 PDF") { requestExport() }.apply {
            contentDescription = "pdf-export"
            isEnabled = false
        }
        annotationStatus = TextView(this).apply {
            text = "正在校验 PDF 和批注…"
            textSize = 13f
            setTextColor(0xff5d6b7c.toInt())
            setPadding(dp(12), 0, 0, 0)
            contentDescription = "pdf-annotation-status"
        }
        annotationBar.addView(saveButton)
        annotationBar.addView(exportButton)
        annotationBar.addView(annotationStatus, LinearLayout.LayoutParams(0, dp(44), 1f))
        root.addView(annotationBar)
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            contentDescription = "PDF 页面位图"
        }
        annotationOverlay = PdfAnnotationOverlayView(this).apply {
            contentDescription = "pdf-annotation-canvas"
            setOnTouchListener { _, event -> handleAnnotationTouch(event) }
        }
        val frame = FrameLayout(this).apply { setPadding(dp(12), 0, dp(12), dp(12)) }
        frame.addView(imageView, FrameLayout.LayoutParams(-1, -1))
        frame.addView(annotationOverlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        updateControls()
        worker.execute {
            var pfd: ParcelFileDescriptor? = null
            var pdf: PdfRenderer? = null
            try {
                val loaded = store.open(id, sourceSha256, pageCount)
                val decoded = store.codec.decode(id, sourceSha256, pageCount, loaded.checkpoint.annotations)
                val file = store.file(id)
                val openedDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                pfd = openedDescriptor
                val openedRenderer = PdfRenderer(openedDescriptor)
                pdf = openedRenderer
                if (openedRenderer.pageCount != pageCount) {
                    throw IllegalStateException("PDF page count changed")
                }
                descriptor = openedDescriptor; renderer = openedRenderer
                main.post {
                    if (destroyed) return@post
                    if (!dirty) {
                        base = loaded
                        strokesByPage = decoded
                    }
                    annotationsLoaded = true
                    ready = true
                    updateAnnotationPageStatus()
                    renderStatus.text = "正在渲染第 ${currentIndex + 1} 页…"
                    renderCurrentPage()
                }
            } catch (failure: Exception) {
                // PdfRenderer's constructor ownership differs across API levels;
                // close both locals on every failure before publication.
                try { pdf?.close() } catch (_: Exception) {}
                try { pfd?.close() } catch (_: Exception) {}
                main.post {
                    if (!destroyed) {
                        openFailure = failure
                        renderStatus.text = "无法打开本机 PDF 副本，请返回资料库重试"
                        annotationStatus.text = "批注读取失败或与 PDF 不匹配；为避免覆盖，暂不能编辑"
                    }
                }
            }
        }
    }

    private fun showPage(index: Int) {
        if (index !in 0 until pageCount || index == currentIndex) return
        currentIndex = index
        generation++
        activePointerId = -1
        val oldBitmap = currentBitmap
        currentBitmap = null
        imageView.setImageDrawable(null)
        annotationOverlay.clearPage()
        oldBitmap?.recycle()
        updateControls()
        updateAnnotationPageStatus()
        renderStatus.text = "正在渲染第 ${currentIndex + 1} 页…"
        renderCurrentPage()
    }

    private fun updateControls() {
        pageLabel.text = "${currentIndex + 1}/$pageCount"
        previousButton.isEnabled = currentIndex > 0
        nextButton.isEnabled = currentIndex < pageCount - 1
    }

    private fun renderCurrentPage() {
        if (!ready || destroyed) return
        val requestedIndex = currentIndex
        val requestedGeneration = generation
        worker.execute {
            val pdf = renderer ?: return@execute
            if (destroyed || requestedGeneration != generation || requestedIndex != currentIndex) return@execute
            var page: PdfRenderer.Page? = null
            var bitmap: Bitmap? = null
            try {
                page = pdf.openPage(requestedIndex)
                val scale = min(2.0, 1800.0 / max(page.width, page.height).toDouble())
                val width = max(1, ceil(page.width * scale).toInt())
                val height = max(1, ceil(page.height * scale).toInt())
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val rendered = bitmap
                main.post { publishRendered(requestedIndex, requestedGeneration, rendered) }
            } catch (_: Exception) {
                bitmap?.recycle()
                main.post {
                    if (!destroyed && requestedGeneration == generation) {
                        annotationOverlay.clearPage()
                        renderStatus.text = "第 ${requestedIndex + 1} 页渲染失败，请重试或返回"
                    }
                }
            } finally {
                page?.close()
            }
        }
    }

    internal fun publishRendered(index: Int, token: Long, rendered: Bitmap): Boolean {
        if (destroyed || token != generation || index != currentIndex) {
            rendered.recycle()
            return false
        }
        val old = currentBitmap
        imageView.setImageBitmap(rendered)
        currentBitmap = rendered
        annotationOverlay.showPage(rendered.width, rendered.height, strokesByPage[index])
        if (old != null && old !== rendered) old.recycle()
        renderStatus.text = "第 ${index + 1} 页已渲染"
        imageView.contentDescription = "PDF 第 ${index + 1} 页位图"
        updateAnnotationPageStatus()
        return true
    }

    private fun handleAnnotationTouch(event: MotionEvent): Boolean {
        if (saving || !annotationsLoaded || currentBitmap == null || destroyed || exportOwnership.inProgress) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (activePointerId != -1) return false
                val point = annotationOverlay.toPagePoint(event.x, event.y) ?: return false
                activePointerId = event.getPointerId(0)
                strokesByPage[currentIndex].add(PdfInkStroke(mutableListOf(point)))
                markDirty()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == -1) return false
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return true
                val stroke = strokesByPage[currentIndex].lastOrNull() ?: return false
                for (history in 0 until event.historySize) {
                    annotationOverlay.toPagePoint(
                        event.getHistoricalX(pointerIndex, history),
                        event.getHistoricalY(pointerIndex, history),
                    )?.let { stroke.points.add(it) }
                }
                annotationOverlay.toPagePoint(event.getX(pointerIndex), event.getY(pointerIndex))
                    ?.let { stroke.points.add(it) }
                markDirty()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activePointerId == -1) return false
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex >= 0) {
                    val stroke = strokesByPage[currentIndex].lastOrNull()
                    annotationOverlay.toPagePoint(event.getX(pointerIndex), event.getY(pointerIndex))
                        ?.let { stroke?.points?.add(it) }
                }
                activePointerId = -1
                markDirty()
                return true
            }
            else -> return false
        }
    }

    private fun markDirty() {
        dirty = true
        updateAnnotationPageStatus()
        annotationOverlay.invalidate()
    }

    private fun updateAnnotationPageStatus() {
        if (!annotationsLoaded) return
        val count = pageStrokeCount
        annotationStatus.text = if (dirty) {
            "第 ${currentIndex + 1} 页 $count 笔 · 有未保存修改"
        } else {
            "第 ${currentIndex + 1} 页 $count 笔"
        }
        saveButton.isEnabled = !saving && dirty && activePointerId == -1
        exportButton.isEnabled = !saving && !exportOwnership.inProgress
    }

    private fun saveAnnotations(exit: Boolean = false) {
        if (!annotationsLoaded || saving || activePointerId != -1 || !dirty) return
        saving = true
        updateAnnotationPageStatus()
        annotationStatus.text = "正在保存批注…"
        val expected = base
        val snapshot = strokesByPage.map { page ->
            page.map { it.copy(points = it.points.toMutableList()) }
        }
        worker.execute {
            val saved = try { store.save(expected, snapshot) } catch (_: Exception) { null }
            main.post {
                if (destroyed) return@post
                saving = false
                if (saved != null) {
                    base = saved
                    dirty = false
                    updateAnnotationPageStatus()
                    annotationStatus.text = "批注已保存 · 共 ${snapshot.sumOf { it.size }} 笔"
                    if (exit) finish()
                } else {
                    updateAnnotationPageStatus()
                    annotationStatus.text = "批注保存失败，当前笔迹仍保留，请重试"
                }
            }
        }
    }

    private fun requestExport() {
        if (exportOwnership.inProgress) return
        if (!annotationsLoaded) {
            annotationStatus.text = "批注数据不可用，为避免误导出，请先修复批注文件"
            return
        }
        if (activePointerId != -1 || dirty) {
            annotationStatus.text = "请先结束当前笔画并保存批注，再导出"
            return
        }
        val input = EditText(this).apply {
            setText("1-$pageCount")
            setSelection(text.length)
            hint = "例如 1-3,5"
        }
        val standard = RadioButton(this).apply {
            text = PdfExportQuality.STANDARD.label
            contentDescription = "pdf-export-quality-standard"
        }
        val high = RadioButton(this).apply {
            text = PdfExportQuality.HIGH.label
            contentDescription = "pdf-export-quality-high"
        }
        val qualityGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(standard)
            addView(high)
            // RadioGroup's checked-id tracking depends on the child IDs assigned
            // while being added; check the default only after both addView calls.
            check(standard.id)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(input)
            addView(qualityGroup)
        }
        rangeDialog?.dismiss()
        rangeDialog = AlertDialog.Builder(this)
            .setTitle("导出页范围与清晰度")
            .setMessage("按 PDF 原页序合并重复页；导出为逐页合成的不可搜索 PDF。")
            .setView(content)
            .setNegativeButton("取消", null)
            .setPositiveButton("选择保存位置", null)
            .create()
        rangeDialog?.setOnDismissListener { rangeDialog = null }
        rangeDialog?.show()
        rangeDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val selection = try {
                PdfPageRangeParser.parse(input.text.toString(), pageCount)
            } catch (failure: PdfRangeException) {
                val message = PdfPageRangeParser.message(failure.failure, pageCount)
                input.error = message
                annotationStatus.text = message
                return@setOnClickListener
            }
            pendingExport = PendingExport(
                revision = base.revision,
                selection = selection,
                quality = if (high.isChecked) PdfExportQuality.HIGH else PdfExportQuality.STANDARD,
            )
            rangeDialog?.dismiss()
            launchExportPicker()
        }
    }

    private fun launchExportPicker() {
        val pending = pendingExport ?: return
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/pdf"
                putExtra(Intent.EXTRA_TITLE, suggestedExportName())
            }, REQUEST_EXPORT)
        } catch (_: Exception) {
            pendingExport = null
            annotationStatus.text = "系统文件选择器不可用，尚未导出：${pending.selection.size} 页未写出"
        }
    }

    private fun suggestedExportName(): String {
        val base = intent.getStringExtra(EXTRA_TITLE)
            ?.substringBeforeLast('.')
            ?.replace(Regex("[\\r\\n/]"), " ")
            ?.trim()
            .orEmpty()
            .ifEmpty { "PDF" }
        return "$base-export.pdf"
    }

    @Deprecated("Framework result callback keeps the preview dependency-free")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_EXPORT) return
        val pending = pendingExport
        pendingExport = null
        if (resultCode != Activity.RESULT_OK) {
            if (pending != null) annotationStatus.text = "已取消导出，原 PDF 和批注未更改"
            return
        }
        val uri = data?.data
        if (pending == null || uri == null) {
            annotationStatus.text = "导出会话已失效或未获取保存位置，请重新导出"
            return
        }
        exportPages(pending, uri)
    }

    private fun exportPages(pending: PendingExport, uri: android.net.Uri) {
        val token = exportOwnership.begin() ?: return
        val selection = pending.selection
        updateAnnotationPageStatus()
        annotationStatus.text = "正在生成 ${selection.size} 页${pending.quality.label}合成 PDF…"
        val source = try {
            store.file(intent.getStringExtra(EXTRA_ID).orEmpty())
        } catch (_: Exception) {
            if (exportOwnership.finish(token)) {
                updateAnnotationPageStatus()
                annotationStatus.text = "无法读取私有 PDF，导出未开始"
            }
            return
        }
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        val temporary = File(cacheDir, "pdf-export-${System.nanoTime()}.pdf")
        worker.execute {
            var failure: PdfExportFailure? = null
            var failed = false
            try {
                val committed = store.open(id, sourceSha256, pageCount)
                check(committed.revision == pending.revision)
                val snapshot = store.codec.decode(id, sourceSha256, pageCount, committed.checkpoint.annotations)
                PdfCompositeExporter.export(
                    source = source,
                    expectedSha256 = sourceSha256,
                    expectedPageCount = pageCount,
                    selectedPages = selection,
                    strokesByPage = snapshot.toList(),
                    temporary = temporary,
                    quality = pending.quality,
                    isCancelled = { destroyed || !exportOwnership.isActive(token) },
                ) {
                    contentResolver.openOutputStream(uri, "wt")
                        ?: throw java.io.IOException("Could not open export destination")
                }
            } catch (error: PdfExportException) {
                failed = true
                failure = error.failure
            } catch (_: Exception) {
                failed = true
            }
            main.post {
                if (destroyed || !exportOwnership.finish(token)) return@post
                updateAnnotationPageStatus()
                annotationStatus.text = when (failure) {
                    PdfExportFailure.PIXEL_CAPACITY ->
                        "页面尺寸超过 ${PdfExportQuality.MAX_PAGE_PIXELS / 10_000} 万像素上限，当前清晰度无法导出；尚未写出文件"
                    PdfExportFailure.SOURCE_GEOMETRY -> "源 PDF 页面尺寸无效，未生成导出文件"
                    PdfExportFailure.CANCELLED -> "导出已取消，原 PDF 和批注未更改，可重新导出"
                    null -> if (failed) {
                        "导出失败，原 PDF 和批注未更改；请重试"
                    } else {
                        "已导出 ${selection.size} 页${pending.quality.label}合成 PDF，原 PDF 未更改"
                    }
                }
            }
        }
    }

    private fun requestExit() {
        if (saving) return
        if (!dirty) {
            finish()
            return
        }
        if (discardDialog?.isShowing == true) return
        discardDialog = AlertDialog.Builder(this)
            .setTitle("有未保存批注")
            .setMessage("保存后返回，或放弃本次未保存的修改。")
            .setPositiveButton("保存并返回") { _, _ -> saveAnnotations(exit = true) }
            .setNegativeButton("放弃并返回") { _, _ ->
                dirty = false
                finish()
            }
            .setNeutralButton("继续编辑", null)
            .show()
    }

    @Deprecated("Framework back handling keeps the preview dependency-free")
    override fun onBackPressed() {
        requestExit()
    }

    private fun closeOnWorker() {
        // A late open callback and onDestroy can both reach this method on the
        // main thread. Only the first may submit after worker.shutdown().
        if (closeQueued) return
        closeQueued = true
        worker.execute {
            try { renderer?.close() } catch (_: Exception) {}
            try { descriptor?.close() } catch (_: Exception) {}
            renderer = null; descriptor = null; ready = false
        }
        worker.shutdown()
    }

    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; minHeight = dp(44); minimumWidth = dp(72)
        setTextColor(0xff253247.toInt()); elevation = 0f; stateListAnimator = null
        setOnClickListener { action() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onRetainNonConfigurationInstance(): Any? {
        if (!::base.isInitialized) return null
        return RetainedState(base, currentIndex, strokesByPage, dirty, pendingExport)
    }

    override fun onDestroy() {
        destroyed = true
        generation++
        exportOwnership.destroy()
        discardDialog?.dismiss()
        discardDialog = null
        rangeDialog?.dismiss()
        rangeDialog = null
        main.removeCallbacksAndMessages(null)
        closeOnWorker()
        super.onDestroy()
    }

    internal companion object {
        const val EXTRA_ID = "pdf_id"
        const val EXTRA_TITLE = "pdf_title"
        const val EXTRA_PAGE_COUNT = "pdf_page_count"
        const val EXTRA_SHA256 = "pdf_sha256"
        private const val REQUEST_EXPORT = 4402
    }
}

/** FIT_CENTER mapping shared by touch input and ink drawing; coordinates remain normalized. */
internal class PdfAnnotationOverlayView(context: Context) : View(context) {
    private var strokes: List<PdfInkStroke> = emptyList()
    private var pageWidth = 0
    private var pageHeight = 0
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun clearPage() {
        strokes = emptyList()
        pageWidth = 0
        pageHeight = 0
        invalidate()
    }

    fun showPage(width: Int, height: Int, pageStrokes: List<PdfInkStroke>) {
        pageWidth = width
        pageHeight = height
        strokes = pageStrokes
        invalidate()
    }

    fun toPagePoint(x: Float, y: Float): PdfInkPoint? {
        val rect = contentRect() ?: return null
        return PdfInkPoint(
            ((x - rect.left) / rect.width()).coerceIn(0f, 1f).toDouble(),
            ((y - rect.top) / rect.height()).coerceIn(0f, 1f).toDouble(),
        )
    }

    private fun contentRect(): RectF? {
        if (width <= 0 || height <= 0 || pageWidth <= 0 || pageHeight <= 0) return null
        val scale = min(width.toFloat() / pageWidth, height.toFloat() / pageHeight)
        val renderedWidth = pageWidth * scale
        val renderedHeight = pageHeight * scale
        return RectF(
            (width - renderedWidth) / 2f,
            (height - renderedHeight) / 2f,
            (width + renderedWidth) / 2f,
            (height + renderedHeight) / 2f,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = contentRect() ?: return
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val strokeWidth = (stroke.widthRatio * min(rect.width(), rect.height())).toFloat()
            strokePaint.color = Color.parseColor(stroke.color)
            strokePaint.strokeWidth = strokeWidth
            val path = Path()
            val first = stroke.points.first()
            path.moveTo(rect.left + (first.x * rect.width()).toFloat(),
                rect.top + (first.y * rect.height()).toFloat())
            for (point in stroke.points.drop(1)) {
                path.lineTo(rect.left + (point.x * rect.width()).toFloat(),
                    rect.top + (point.y * rect.height()).toFloat())
            }
            if (stroke.points.size == 1) {
                pointPaint.color = Color.parseColor(stroke.color)
                canvas.drawCircle(rect.left + (first.x * rect.width()).toFloat(),
                    rect.top + (first.y * rect.height()).toFloat(), strokeWidth / 2f, pointPaint)
            } else {
                canvas.drawPath(path, strokePaint)
            }
        }
    }
}
