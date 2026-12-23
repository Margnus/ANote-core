package dev.notecore.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import dev.notecore.document.TextBoxStyle
import dev.notecore.document.TextBoxViewModel

/**
 * Inline Chinese-IME-friendly textbox editor overlay (OBJ-01/02 MVP).
 *
 * Strictly distinguishes composing IME text (`getComposingSpanStart != -1`) from confirmed text;
 * never writes unconfirmed composing spans into the canonical document authority.
 */
@android.annotation.SuppressLint("ViewConstructor")
internal class TextBoxOverlayView(
    context: Context,
    private val onCommit: (id: String, text: String, style: TextBoxStyle, compositionConfirmed: Boolean) -> Boolean,
    private val onDelete: (id: String) -> Unit,
    private val onClosed: () -> Unit,
) : LinearLayout(context) {
    private val navy = 0xff253247.toInt()
    private val palette = listOf(
        "黑" to navy,
        "蓝" to 0xff3568be.toInt(),
        "红" to 0xffce4d52.toInt(),
        "绿" to 0xff21816b.toInt(),
    )
    private val sizePresets = listOf(14.0, 18.0, 26.0)

    private var activeId: String? = null
    private var activeStyle: TextBoxStyle = TextBoxStyle()
    private val noticeView: TextView
    val editor: EditText
    private val boldButton: Button
    private val sizeButtons = mutableListOf<Pair<Double, Button>>()

    val currentBoxId: String? get() = activeId
    val isOpen: Boolean get() = activeId != null && visibility == View.VISIBLE

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    init {
        orientation = VERTICAL
        visibility = View.GONE
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0xffcbd5e1.toInt())
        }

        noticeView = TextView(context).apply {
            textSize = 12f
            setTextColor(0xffb45309.toInt())
            visibility = View.GONE
            setPadding(0, 0, 0, dp(4))
        }
        addView(noticeView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        editor = EditText(context).apply {
            hint = "输入文字（支持中文输入法）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            minLines = 2
            maxLines = 5
            textSize = 16f
            setTextColor(navy)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(0xfff8fafc.toInt())
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), 0xffdbe3ee.toInt())
            }
        }
        addView(editor, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val toolbar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        for (size in sizePresets) {
            val btn = compactButton("${size.toInt()}") {
                activeStyle = activeStyle.copy(sizePoints = size)
                refreshStyleControls()
            }
            sizeButtons.add(size to btn)
            toolbar.addView(btn)
        }
        boldButton = compactButton("B") {
            activeStyle = activeStyle.copy(bold = !activeStyle.bold)
            refreshStyleControls()
        }
        toolbar.addView(boldButton)
        for ((label, color) in palette) {
            val btn = compactButton(label) {
                activeStyle = activeStyle.copy(argb = color)
                refreshStyleControls()
            }.apply { setTextColor(color) }
            toolbar.addView(btn)
        }
        toolbar.addView(compactButton("删除") {
            val id = activeId ?: return@compactButton
            onDelete(id)
            closeInternal()
        }.apply { setTextColor(0xffb91c1c.toInt()) })
        toolbar.addView(compactButton("完成") {
            if (commitCurrent(forceFinish = true)) {
                closeInternal()
            }
        })
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(toolbar)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun compactButton(label: String, action: () -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minHeight = dp(36)
        minWidth = dp(42)
        minimumWidth = dp(42)
        setPadding(dp(8), 0, dp(8), 0)
        elevation = 0f
        stateListAnimator = null
        setTextColor(navy)
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(0xffe9eff6.toInt())
        }
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(4) }
        setOnClickListener { action() }
    }

    fun isCompositionConfirmed(): Boolean {
        val text = editor.text ?: return true
        return BaseInputConnection.getComposingSpanStart(text) == -1 &&
            BaseInputConnection.getComposingSpanEnd(text) == -1
    }

    fun openFor(box: TextBoxViewModel) {
        activeId = box.id
        activeStyle = box.style
        editor.setText(box.text)
        editor.setSelection(editor.text?.length ?: 0)
        val notice = box.resolvedFont.notice
        if (notice != null) {
            noticeView.text = notice
            noticeView.visibility = View.VISIBLE
        } else {
            noticeView.text = ""
            noticeView.visibility = View.GONE
        }
        refreshStyleControls()
        visibility = View.VISIBLE
        editor.requestFocus()
    }

    private fun refreshStyleControls() {
        editor.setTextColor(activeStyle.argb)
        editor.textSize = activeStyle.sizePoints.toFloat().coerceIn(12f, 32f)
        boldButton.text = if (activeStyle.bold) "B✓" else "B"
        for ((size, btn) in sizeButtons) {
            btn.text = if (activeStyle.sizePoints == size) "${size.toInt()}✓" else "${size.toInt()}"
        }
    }

    /**
     * Commits the current textbox text/style to the canonical document authority.
     * When [forceFinish] is true, finishes active IME composing before validating.
     */
    fun commitCurrent(forceFinish: Boolean = false): Boolean {
        val id = activeId ?: return true
        if (forceFinish) {
            editor.clearComposingText()
        }
        val confirmed = isCompositionConfirmed()
        val ok = onCommit(id, editor.text?.toString() ?: "", activeStyle, confirmed)
        return ok
    }

    fun commitAndClose(forceFinish: Boolean = false): Boolean {
        if (!isOpen) return true
        if (!commitCurrent(forceFinish)) return false
        closeInternal()
        return true
    }

    private fun closeInternal() {
        activeId = null
        visibility = View.GONE
        editor.clearFocus()
        onClosed()
    }
}
