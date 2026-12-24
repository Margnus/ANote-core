package dev.notecore.app

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** Internal PDF entry point; separate from the NCP handwritten-note authority. */
internal class PdfLibraryActivity : Activity() {
    private lateinit var store: PdfLibraryStore
    private lateinit var root: LinearLayout
    internal lateinit var entries: LinearLayout
    private lateinit var importButton: Button
    internal lateinit var statusView: TextView
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NoteCore-pdf-library")
    }
    private val main = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var importInFlight = false
    private var shareError: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PdfLibraryStore(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xfff6f8fb.toInt())
        }
        setContentView(root)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        header.addView(button("返回") { finish() })
        header.addView(TextView(this).apply {
            text = "PDF 笔记（internal 预览）"; textSize = 18f; maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(0xff253247.toInt())
            setPadding(dp(8), 0, dp(8), 0)
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        importButton = button("导入 PDF") { choosePdf() }
        header.addView(importButton)
        root.addView(header)
        statusView = TextView(this).apply {
            text = "选择 PDF 后复制到本机并校验；不会修改原文件。"
            textSize = 13f
            setTextColor(0xff5d6b7c.toInt())
            setPadding(dp(20), dp(4), dp(20), dp(10))
            contentDescription = "pdf-status"
        }
        root.addView(statusView)
        entries = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this)
        scroll.addView(entries)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        refresh()
        if (savedInstanceState == null) handleSharedIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
    }

    private fun handleSharedIntent(intent: Intent?) {
        if (!PdfShareIntents.isShare(intent)) return

        val uri = PdfShareIntents.uri(intent)
        if (uri == null) {
            shareError = if (PdfShareIntents.isPdf(intent)) "未获取分享的 PDF，请重试" else "仅支持导入分享的 PDF 文件"
            statusView.text = shareError
            return
        }
        beginImport(uri)
    }

    private fun refresh(finalStatus: String? = null) {
        statusView.text = "正在读取 PDF 资料库…"
        worker.execute {
            val result = runCatching { store.list() }
            main.post {
                if (destroyed || isFinishing) return@post
                result.onSuccess { records ->
                    showRecords(records)
                    if (!importInFlight) {
                        statusView.text = shareError ?: finalStatus ?: if (records.isEmpty()) {
                            "导入成功后会显示在这里。"
                        } else {
                            "共 ${records.size} 份 PDF；可翻页、批注、保存并导出合成 PDF。"
                        }
                    }
                }.onFailure {
                    if (!importInFlight) {
                        statusView.text = "PDF 列表读取失败，原文件仍保留"
                        Toast.makeText(this, statusView.text, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showRecords(records: List<PdfDocumentRecord>) {
        entries.removeAllViews()
        if (records.isEmpty()) {
            entries.addView(TextView(this).apply {
                text = "还没有导入 PDF。"; textSize = 16f
                setTextColor(0xff5d6b7c.toInt()); setPadding(dp(20), dp(24), dp(20), dp(12))
            })
        } else {
            records.forEach { record ->
                val view = button("${record.title}\n${record.pageCount} 页 · ${record.sha256.take(12)}") {
                    startActivity(Intent(this, PdfReaderActivity::class.java).apply {
                        putExtra(PdfReaderActivity.EXTRA_ID, record.id)
                        putExtra(PdfReaderActivity.EXTRA_TITLE, record.title)
                        putExtra(PdfReaderActivity.EXTRA_PAGE_COUNT, record.pageCount)
                        putExtra(PdfReaderActivity.EXTRA_SHA256, record.sha256)
                    })
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    textSize = 15f
                    maxLines = 2
                    contentDescription = "打开 PDF：${record.title}"
                }
                entries.addView(view, LinearLayout.LayoutParams(-1, dp(64)).apply {
                    setMargins(dp(20), 0, dp(20), dp(10))
                })
            }
        }
    }

    private fun choosePdf() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/pdf"
            }, REQUEST_IMPORT)
        } catch (_: Exception) {
            statusView.text = "系统文件选择器不可用"
        }
    }

    @Deprecated("Framework result callback keeps the preview dependency-free")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_IMPORT) handleImportResult(resultCode, data)
    }

    internal fun handleImportResult(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK) return
        val uri = data?.data
        if (uri == null) {
            statusView.text = "未获取所选 PDF，请重试"
            return
        }
        beginImport(uri)
    }

    private fun beginImport(uri: Uri) {
        if (importInFlight) {
            statusView.text = "另一份 PDF 正在导入，请完成后再试"
            return
        }
        shareError = null
        importInFlight = true
        importButton.isEnabled = false
        statusView.text = "正在复制、计算 SHA-256 并检查页数…"
        worker.execute {
            val result = runCatching { store.import(uri, queryDisplayName(uri)) }
            main.post {
                if (destroyed) return@post
                importInFlight = false
                importButton.isEnabled = true
                result.onSuccess { record ->
                    val message = "已导入：${record.pageCount} 页，SHA-256 ${record.sha256.take(12)}…"
                    startActivity(Intent(this, PdfReaderActivity::class.java).apply {
                        putExtra(PdfReaderActivity.EXTRA_ID, record.id)
                        putExtra(PdfReaderActivity.EXTRA_TITLE, record.title)
                        putExtra(PdfReaderActivity.EXTRA_PAGE_COUNT, record.pageCount)
                        putExtra(PdfReaderActivity.EXTRA_SHA256, record.sha256)
                    })
                    refresh(message)
                }.onFailure { failure ->
                    val message = PdfLibraryStore.message((failure as? PdfImportException)?.failure ?: PdfImportFailure.IO)
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    refresh(message)
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: SecurityException) {
        null
    }

    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; minHeight = dp(44)
        setPadding(dp(14), 0, dp(14), 0)
        setTextColor(0xff253247.toInt())
        elevation = 0f; stateListAnimator = null
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat(); setColor(0xffe9eff6.toInt())
        }
        setOnClickListener { action() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        destroyed = true
        worker.shutdown()
        super.onDestroy()
    }

    private companion object { const val REQUEST_IMPORT = 4301 }
}

internal object PdfShareIntents {
    const val MIME_TYPE = "application/pdf"

    fun isShare(intent: Intent?): Boolean = intent?.action == Intent.ACTION_SEND

    fun isPdf(intent: Intent?): Boolean =
        intent?.type?.substringBefore(';')?.trim()?.equals(MIME_TYPE, ignoreCase = true) == true

    @Suppress("DEPRECATION")
    fun uri(intent: Intent?): Uri? {
        if (!isShare(intent) || !isPdf(intent)) return null
        return try {
            if (intent == null || (intent.clipData?.itemCount ?: 0) > 1) return null
            val stream = intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri ?: return null
            stream.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }
        } catch (_: android.os.BadParcelableException) {
            null
        }
    }
}
