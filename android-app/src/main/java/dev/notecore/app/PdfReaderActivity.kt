package dev.notecore.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Current-page raster host for internal PDF reading; no ink annotation is wired yet. */
internal class PdfReaderActivity : Activity() {
    private lateinit var store: PdfLibraryStore
    private lateinit var titleView: TextView
    internal lateinit var pageLabel: TextView
    internal lateinit var renderStatus: TextView
    internal lateinit var previousButton: Button
    internal lateinit var nextButton: Button
    internal lateinit var imageView: ImageView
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
    @Volatile private var generation = 0L
    @Volatile private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PdfLibraryStore(this)
        val id = requireNotNull(intent.getStringExtra(EXTRA_ID))
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "PDF 笔记"
        pageCount = intent.getIntExtra(EXTRA_PAGE_COUNT, 1).coerceAtLeast(1)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xffe9edf2.toInt())
        }
        setContentView(root)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        header.addView(button("返回") { finish() })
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
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            contentDescription = "PDF 页面位图"
        }
        val frame = FrameLayout(this).apply { setPadding(dp(12), 0, dp(12), dp(12)) }
        frame.addView(imageView, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        updateControls()
        worker.execute {
            var pfd: ParcelFileDescriptor? = null
            var pdf: PdfRenderer? = null
            try {
                val file = store.file(id)
                val openedDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                pfd = openedDescriptor
                val openedRenderer = PdfRenderer(openedDescriptor)
                pdf = openedRenderer
                if (openedRenderer.pageCount != pageCount) {
                    throw IllegalStateException("PDF page count changed")
                }
                descriptor = openedDescriptor; renderer = openedRenderer; ready = true
                main.post {
                    if (destroyed) return@post
                    renderStatus.text = "正在渲染第 1 页…"
                    renderCurrentPage()
                }
            } catch (_: Exception) {
                // PdfRenderer's constructor ownership differs across API levels;
                // close both locals on every failure before publication.
                try { pdf?.close() } catch (_: Exception) {}
                try { pfd?.close() } catch (_: Exception) {}
                main.post {
                    if (!destroyed) renderStatus.text = "无法打开本机 PDF 副本，请返回资料库重试"
                }
            }
        }
    }

    private fun showPage(index: Int) {
        if (index !in 0 until pageCount || index == currentIndex) return
        currentIndex = index
        generation++
        val oldBitmap = currentBitmap
        currentBitmap = null
        imageView.setImageDrawable(null)
        oldBitmap?.recycle()
        updateControls()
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
        if (old != null && old !== rendered) old.recycle()
        renderStatus.text = "第 ${index + 1} 页已渲染"
        imageView.contentDescription = "PDF 第 ${index + 1} 页位图"
        return true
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

    override fun onDestroy() {
        destroyed = true
        generation++
        main.removeCallbacksAndMessages(null)
        closeOnWorker()
        super.onDestroy()
    }

    internal companion object {
        const val EXTRA_ID = "pdf_id"
        const val EXTRA_TITLE = "pdf_title"
        const val EXTRA_PAGE_COUNT = "pdf_page_count"
    }
}
