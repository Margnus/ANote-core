package dev.notecore.document

import dev.notecore.canvas.prototype.ObjectId

/**
 * App-integration facade for basic text boxes (OBJ-01/02 MVP).
 *
 * Lives in `appIntegration` so it stays outside the reviewed C1-3 SDK candidate surface while
 * sharing one canonical `PagedPreviewNotebook` / `MemoryDocumentAuthority` across Android and iOS.
 */
data class TextBoxStyle(
    val sizePoints: Double = 18.0,
    val argb: Int = 0xff253247.toInt(),
    val bold: Boolean = false,
    val fontRequest: String? = null,
)

data class ResolvedTextFont(
    val requested: String?,
    val resolved: String,
    val substituted: Boolean,
    val notice: String?,
)

data class TextBoxViewModel(
    val id: String,
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
    val text: String,
    val style: TextBoxStyle,
    val resolvedFont: ResolvedTextFont,
    val objectRevision: Long,
)

object TextBoxFontRules {
    const val DEFAULT_FALLBACK_FONT = "sans-serif"

    /**
     * Resolves a requested font name against the host's available fonts.
     * Never mutates or discards the original `requested` value; emits an explicit notice on fallback.
     */
    fun resolve(
        requested: String?,
        availableFonts: Set<String>,
        fallbackFont: String = DEFAULT_FALLBACK_FONT,
    ): ResolvedTextFont {
        if (requested == null || requested.isBlank()) {
            return ResolvedTextFont(
                requested = null,
                resolved = fallbackFont,
                substituted = false,
                notice = null,
            )
        }
        val exact = availableFonts.firstOrNull { it.equals(requested, ignoreCase = true) }
        return if (exact != null) {
            ResolvedTextFont(
                requested = requested,
                resolved = exact,
                substituted = false,
                notice = null,
            )
        } else {
            ResolvedTextFont(
                requested = requested,
                resolved = fallbackFont,
                substituted = true,
                notice = "字体「$requested」缺失，已临时替代为 $fallbackFont（原字体名已保留）",
            )
        }
    }
}

object TextBoxSessionFacade {
    const val DEFAULT_WIDTH = 220.0
    const val DEFAULT_HEIGHT = 72.0

    fun listTextBoxes(
        notebook: PagedPreviewNotebook,
        availableFonts: Set<String> = emptySet(),
        fallbackFont: String = TextBoxFontRules.DEFAULT_FALLBACK_FONT,
    ): List<TextBoxViewModel> = notebook.pageTextBoxes().map { obj ->
        val p = obj.payload
        val style = TextBoxStyle(
            sizePoints = p.defaultStyle.size,
            argb = p.defaultStyle.argb,
            bold = p.defaultStyle.bold,
            fontRequest = p.defaultStyle.fontRequest,
        )
        TextBoxViewModel(
            id = obj.id.value,
            x = obj.transform.tx,
            y = obj.transform.ty,
            width = p.width,
            height = p.height,
            text = p.text,
            style = style,
            resolvedFont = TextBoxFontRules.resolve(style.fontRequest, availableFonts, fallbackFont),
            objectRevision = obj.objectRevision,
        )
    }

    fun findTextBox(
        notebook: PagedPreviewNotebook,
        id: String,
        availableFonts: Set<String> = emptySet(),
    ): TextBoxViewModel? = listTextBoxes(notebook, availableFonts).firstOrNull { it.id == id }

    /** Topmost-first hit test in page coordinates. */
    fun hitTestTextBox(
        notebook: PagedPreviewNotebook,
        sceneX: Double,
        sceneY: Double,
        availableFonts: Set<String> = emptySet(),
    ): TextBoxViewModel? = listTextBoxes(notebook, availableFonts).asReversed().firstOrNull { box ->
        sceneX >= box.x && sceneX <= box.x + box.width &&
            sceneY >= box.y && sceneY <= box.y + box.height
    }

    fun createTextBox(
        notebook: PagedPreviewNotebook,
        x: Double,
        y: Double,
        width: Double = DEFAULT_WIDTH,
        height: Double = DEFAULT_HEIGHT,
        text: String = "",
        style: TextBoxStyle = TextBoxStyle(),
        compositionConfirmed: Boolean = true,
    ): String? = notebook.createTextBox(
        x = x,
        y = y,
        width = width,
        height = height,
        text = text,
        size = style.sizePoints,
        argb = style.argb,
        bold = style.bold,
        fontRequest = style.fontRequest,
        compositionConfirmed = compositionConfirmed,
    )?.value

    fun updateTextBox(
        notebook: PagedPreviewNotebook,
        id: String,
        text: String,
        style: TextBoxStyle,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        compositionConfirmed: Boolean,
    ): Boolean = notebook.updateTextBox(
        objectId = ObjectId(id),
        text = text,
        width = width,
        height = height,
        size = style.sizePoints,
        argb = style.argb,
        bold = style.bold,
        fontRequest = style.fontRequest,
        x = x,
        y = y,
        compositionConfirmed = compositionConfirmed,
    )

    fun moveTextBox(
        notebook: PagedPreviewNotebook,
        id: String,
        newX: Double,
        newY: Double,
    ): Boolean {
        val existing = findTextBox(notebook, id) ?: return false
        return updateTextBox(
            notebook = notebook,
            id = id,
            text = existing.text,
            style = existing.style,
            x = newX,
            y = newY,
            width = existing.width,
            height = existing.height,
            compositionConfirmed = true,
        )
    }

    fun deleteTextBox(notebook: PagedPreviewNotebook, id: String): Boolean =
        notebook.deleteTextBox(ObjectId(id))
}
