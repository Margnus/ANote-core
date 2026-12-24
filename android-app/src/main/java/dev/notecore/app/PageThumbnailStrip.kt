package dev.notecore.app

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.notecore.canvas.prototype.BrushDisplayRules
import dev.notecore.canvas.prototype.LayerId
import dev.notecore.canvas.prototype.StrokeObject
import dev.notecore.document.PageDescriptor
import dev.notecore.document.PagedPreviewNotebook
import dev.notecore.document.PreviewEdit
import dev.notecore.document.PreviewEditResult
import kotlin.math.min

internal data class PageDragMove(val sourceId: String, val beforePageId: String?)

internal object PageDragReorder {
    fun applyMove(note: PagedPreviewNotebook, move: PageDragMove): PreviewEditResult {
        val current = note.currentPageId.value
        val selected = note.edit(PreviewEdit.SelectPage(move.sourceId))
        if (!selected.accepted) return selected
        val result = note.edit(PreviewEdit.MovePage(move.beforePageId))
        // A drag moves an existing page. Keep the reader on the original page even on rejection.
        if (current != move.sourceId) note.edit(PreviewEdit.SelectPage(current))
        return result
    }

    fun plan(pageIds: List<String>, sourceId: String, targetId: String): PageDragMove? {
        val from = pageIds.indexOf(sourceId)
        val to = pageIds.indexOf(targetId)
        if (from < 0 || to < 0 || from == to) return null
        val before = if (from < to) pageIds.getOrNull(to + 1) else targetId
        return PageDragMove(sourceId, before)
    }
}

internal class PageThumbnailStrip(
    private val context: Context,
    private val container: LinearLayout,
    private val onSelect: (String) -> Unit,
    private val onReorder: (String, String) -> Unit,
) {
    fun render(note: PagedPreviewNotebook) {
        container.removeAllViews()
        val root = note.snapshot()
        val byLayer = mutableMapOf<LayerId, MutableList<StrokeObject>>()
        root.scene.forEachSceneObject { obj ->
            if (obj is StrokeObject) byLayer.getOrPut(obj.layerId) { mutableListOf() }.add(obj)
        }
        root.pages().forEachIndexed { index, page ->
            val pageId = page.id.value
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(3), dp(3), dp(3), dp(3))
            }
            val thumbnail = PageThumbnailView(context, page, byLayer[page.layerId].orEmpty(), page.id == note.currentPageId, index + 1)
            thumbnail.setOnClickListener { onSelect(pageId) }
            thumbnail.setOnLongClickListener { view ->
                if (note.isReadOnly) return@setOnLongClickListener false
                val clip = ClipData.newPlainText("page-id", pageId)
                view.startDragAndDrop(clip, View.DragShadowBuilder(view), pageId, 0)
                true
            }
            val dragListener = View.OnDragListener { view, event ->
                when (event.action) {
                    DragEvent.ACTION_DRAG_STARTED -> true
                    DragEvent.ACTION_DROP -> {
                        val source = event.localState as? String
                        if (source != null) onReorder(source, pageId)
                        true
                    }
                    else -> true
                }
            }
            thumbnail.setOnDragListener(dragListener)
            item.setOnDragListener(dragListener)
            item.addView(thumbnail, LinearLayout.LayoutParams(dp(78), dp(104)))
            item.addView(TextView(context).apply {
                text = if (page.id == note.currentPageId) "第 ${index + 1} 页 · 当前" else "第 ${index + 1} 页"
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(0xff5d6b7c.toInt())
            })
            container.addView(item, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}

@SuppressLint("ViewConstructor")
private class PageThumbnailView(
    context: Context,
    private val page: PageDescriptor,
    objects: List<StrokeObject>,
    private val current: Boolean,
    private val pageNumber: Int,
) : View(context) {
    private data class ThumbStroke(val path: Path, val color: Int, val width: Float, val point: FloatArray?)

    private val paper = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xffffffff.toInt() }
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffdce4eb.toInt(); strokeWidth = 0.7f
    }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = if (current) 0xff3568be.toInt() else 0xffb7c3cf.toInt()
        strokeWidth = if (current) dp(2).toFloat() else dp(1).toFloat()
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (current) 0xff3568be.toInt() else 0xff5d6b7c.toInt()
        textSize = dp(11).toFloat()
        textAlign = Paint.Align.CENTER
    }
    private val strokes = buildList {
        objects.forEach { obj ->
            val samples = obj.samples
            if (samples.size == 0) return@forEach
            val path = Path()
            path.moveTo(samples.x(0).toFloat(), samples.y(0).toFloat())
            for (index in 1 until samples.size) path.lineTo(samples.x(index).toFloat(), samples.y(index).toFloat())
            val transform = obj.transform
            val matrix = Matrix().apply {
                setValues(floatArrayOf(
                    transform.a.toFloat(), transform.c.toFloat(), transform.tx.toFloat(),
                    transform.b.toFloat(), transform.d.toFloat(), transform.ty.toFloat(),
                    0f, 0f, 1f,
                ))
            }
            path.transform(matrix)
            val point = if (samples.size == 1) floatArrayOf(samples.x(0).toFloat(), samples.y(0).toFloat()).also {
                matrix.mapPoints(it)
            } else null
            add(ThumbStroke(path, BrushDisplayRules.displayArgb(obj.brush), obj.brush.width.toFloat(), point))
        }
    }

    init {
        contentDescription = "第 $pageNumber 页${if (current) "，当前页" else ""}；点击打开，长按拖动排序"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val padding = dp(3).toFloat()
        val labelHeight = dp(15).toFloat()
        val availableWidth = width - padding * 2
        val availableHeight = height - padding * 2 - labelHeight
        if (availableWidth <= 0f || availableHeight <= 0f) return
        val scale = min(availableWidth / page.width.toFloat(), availableHeight / page.height.toFloat())
        val pageWidth = page.width.toFloat() * scale
        val pageHeight = page.height.toFloat() * scale
        val left = padding + (availableWidth - pageWidth) / 2
        val top = padding + (availableHeight - pageHeight) / 2
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.drawRect(0f, 0f, page.width.toFloat(), page.height.toFloat(), paper)
        canvas.clipRect(0f, 0f, page.width.toFloat(), page.height.toFloat())
        val spacing = 24f
        if (page.paper == dev.notecore.document.PaperKind.RULED || page.paper == dev.notecore.document.PaperKind.GRID) {
            var y = spacing
            while (y < page.height) {
                canvas.drawLine(0f, y, page.width.toFloat(), y, guide)
                y += spacing
            }
        }
        if (page.paper == dev.notecore.document.PaperKind.GRID) {
            var x = spacing
            while (x < page.width) {
                canvas.drawLine(x, 0f, x, page.height.toFloat(), guide)
                x += spacing
            }
        }
        strokes.forEach { stroke ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = stroke.color
                strokeWidth = stroke.width
            }
            canvas.drawPath(stroke.path, paint)
            stroke.point?.let { canvas.drawCircle(it[0], it[1], stroke.width / 2, paint) }
        }
        canvas.restore()
        canvas.drawRect(left, top, left + pageWidth, top + pageHeight, border)
        canvas.drawText(pageNumber.toString(), width / 2f, height - dp(2).toFloat(), label)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
