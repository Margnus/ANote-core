package dev.notecore.document

import dev.notecore.canvas.prototype.*
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

internal data class MixedStrokeHitResult(val ids: List<ObjectId>, val failure: PreviewFailureKind?)
internal const val CONTROLLED_PRESSURE_POINT_LIMIT = 1024

/** UI-owner preview session. Exactly one authority; selected-page projection is a read-only cache. */
class PagedPreviewNotebook private constructor(initial: DocumentRoot, private val sessionNonce: String,
    budget: DocumentBudget, private val ownerCheck: () -> Unit, private val mixedMemory: Boolean,
) {
    @Throws(IllegalArgumentException::class)
    constructor(initial: DocumentRoot, sessionNonce: String, budget: DocumentBudget = DocumentBudget(),
        ownerCheck: () -> Unit = {},
    ) : this(initial, sessionNonce, budget, ownerCheck, false)

    val isMixedMemoryPreview: Boolean get() = mixedMemory
    private val documentPointLimit = if (mixedMemory) MIXED_POINT_LIMIT else PagedPreviewCodec.MAX_POINTS
    private val memory: MemoryDocumentAuthority
    private val inputObjectLimit = budget.maxObjects
    private val inputByteLimit = budget.inputBytes
    private var selected = initial.page(0).id
    private var sequence = 0L
    private var input: InputReplaySession? = null
    private var inputReservation = 0L
    private var inputPointLimit = 0
    private var inputSequence = 0L
    private var preparedStroke: NewStrokePlan.Ready? = null
    private var strokePage: PageId? = null
    private var strokeCommand: CommandId? = null
    private var strokeObject: ObjectId? = null
    private var pending: DocumentCommand.Canvas? = null
    private var color = 0xff253247.toInt()
    private var width = 2.5
    private var penKind = BrushKind.MONOLINE
    private var lassoSelection: List<ObjectId> = emptyList()
    private var mixedStrokeHitQuery: ((SceneSnapshot, LayerId, List<PointD>, Double?) -> MixedStrokeHitResult)? = null
    private var controlledPressure = false
    /** Presentation-only lasso selection; invalidated by page switches and history traversal. */
    val selectedStrokeIds: List<ObjectId> get() { ownerCheck(); return lassoSelection.toList() }
    private var error = ""
    private var failure: PreviewSessionFailure? = null
    private var readOnly = false
    private var retired = false
    private var projectionRevision = -1L
    private var projectionPage: PageId? = null
    private var projection: List<StrokeObject> = emptyList()
    private var stagedPressureRevision = -1L
    private var stagedPressurePage: PageId? = null
    private var stagedPressure = false
    @JvmSynthetic
    internal fun requiresStagedPressure(classify: (SceneSnapshot, LayerId) -> Boolean): Boolean {
        if (!mixedMemory) return false
        val current = root()
        if (stagedPressureRevision != current.revision || stagedPressurePage != selected) {
            stagedPressure = classify(current.scene, current.findPage(selected)!!.layerId)
            stagedPressureRevision = current.revision
            stagedPressurePage = selected
        }
        return stagedPressure
    }
    /** Retained references only; the authority prepays a maximum list in its live envelope. */
    internal val retainedProjectionByteCharge: Long get() {
        ownerCheck(); return MemoryDocumentAuthority.projectionCapacityCharge(projection.size)
    }
    init {
        ownerCheck()
        require(validSessionNonce(sessionNonce))
        if (!mixedMemory) {
            require(budget.maxPages <= PagedPreviewCodec.MAX_PAGES && budget.maxObjects <= PagedPreviewCodec.MAX_OBJECTS &&
                budget.liveBytes <= 8L * 1024 * 1024)
            require(PreviewDocumentReader.accept(initial).failure == null) { "Unsupported preview content" }
        }
        memory = MemoryDocumentAuthority(initial, budget, ownerCheck)
    }
    private fun root(): DocumentRoot { ownerCheck(); return memory.snapshot() }
    val documentId: String get() = root().id.value
    val title: String get() = root().title
    val changeVersion: Long get() = root().revision
    val pageCount: Int get() = root().pageCount
    val currentPageId: PageId get() { ownerCheck(); return selected }
    val currentPageIndex: Int get() = root().pages().indexOfFirst { it.id == selected }
    val currentPage: PageDescriptor get() = root().findPage(selected)!!
    val totalStrokeCount: Int get() {
        val current = root()
        var count = 0
        current.scene.forEachSceneObject { if (it is StrokeObject) count++ }
        return count
    }
    val strokeCount: Int get() = visible().size
    @OptIn(ExperimentalObjCRefinement::class)
    @HiddenFromObjC
    val lastError: String get() { ownerCheck(); return error }
    val lastFailure: PreviewSessionFailure? get() { ownerCheck(); return failure }
    val hasActiveStroke: Boolean get() { ownerCheck(); return input != null }
    /** Original accepted DOWN identity; a surface must match it before MOVE/UP/cancellation.
     * Null after cancellation/completion. This is not a content revision or a new authority.
     */
    val activeInputOperationId: String? get() { ownerCheck(); return if (input != null) strokeCommand?.value else null }
    val hasPendingStroke: Boolean get() { ownerCheck(); return pending != null }
    /** Input ownership only; document/history/save/render budgets remain separate. */
    val inputReservedByteCharge: Long get() {
        ownerCheck()
        return if (input != null) inputReservation else pending?.let { PreviewRecoveryCodec.pendingCharge(it) } ?: 0L
    }
    val canUndo: Boolean get() { ownerCheck(); return !retired && !readOnly && input == null && pending == null && memory.status().nextUndoOperationId != null }
    val canRedo: Boolean get() { ownerCheck(); return !retired && !readOnly && input == null && pending == null && memory.status().nextRedoOperationId != null }
    fun snapshot(): DocumentRoot = root()
    /** Original object order for mixed fallback and platform accessories. */
    fun forEachVisibleObject(visit: (SceneObject) -> Unit) {
        val layer = currentPage.layerId
        root().scene.forEachSceneObject { if (it.layerId == layer) visit(it) }
    }
    private fun project(root: DocumentRoot): List<StrokeObject> =
        root.pageStrokes(currentPage.layerId)

    fun page(index: Int): PageDescriptor = root().page(index)
    /** Owner-only lookup. An out-of-range index is absence and does not change the session. */
    fun pageAt(index: Int): PageDescriptor? = root().pageAt(index)
    fun authorityStatus(): DocumentAuthorityStatus { ownerCheck(); return memory.status() }
    private fun clearProjection() {
        projection = emptyList(); projectionRevision = -1L; projectionPage = null
        stagedPressureRevision = -1L; stagedPressurePage = null
    }
    private fun visible(): List<StrokeObject> {
        val root = root()
        if (retired) return project(root) // Do not reacquire a retained cache after retirement.
        if (projectionRevision != root.revision || projectionPage != selected) {
            projection = project(root); projectionRevision = root.revision; projectionPage = selected
        }
        return projection
    }
    fun stroke(index: Int): StrokeObject = visible()[index]
    /** Owner-only lookup in the selected page; the returned stroke is immutable. */
    fun strokeAt(index: Int): StrokeObject? = visible().getOrNull(index)
    fun strokeId(index: Int): String = stroke(index).id.value
    fun strokeColor(index: Int): Int = BrushDisplayRules.displayArgb(stroke(index).brush)
    fun strokeWidth(index: Int): Double = stroke(index).brush.width
    fun pointCount(index: Int): Int = stroke(index).samples.size
    fun pointX(index: Int, point: Int): Double = stroke(index).let { it.transform.a * it.samples.x(point) + it.transform.c * it.samples.y(point) + it.transform.tx }
    fun pointY(index: Int, point: Int): Double = stroke(index).let { it.transform.b * it.samples.x(point) + it.transform.d * it.samples.y(point) + it.transform.ty }
    fun pointPressure(index: Int, point: Int): Float = stroke(index).samples.pressure(point)
    private fun clearError() { error = ""; failure = null }
    private fun fail(message: String, kind: PreviewFailureKind, documentReason: DocumentRejection? = null): Boolean {
        error = message; failure = PreviewSessionFailure(kind, documentReason); return false
    }
    /** All request payloads are raw values. Validation precedes cancellation or identity allocation. */
    fun edit(request: PreviewEdit): PreviewEditResult {
        ownerCheck()
        if (retired) {
            fail("此会话已关闭，请重新打开笔记", PreviewFailureKind.CLOSED)
            return PreviewEditResult(false, failure, root().revision)
        }
        val accepted = when (request) {
            is PreviewEdit.Rename -> rename(request.title)
            is PreviewEdit.SetPaper -> setPaper(request.width, request.height, request.paper)
            is PreviewEdit.SelectPen -> selectPen(request.argb, request.width, request.kind)
            is PreviewEdit.EraseStrokes -> eraseStrokes(request.path, request.radius)
            is PreviewEdit.LassoSelect -> lassoSelect(request.polygon)
            is PreviewEdit.TransformSelection -> transformSelection(request.dx, request.dy, request.scaleFactor, request.anchor)
            PreviewEdit.DeleteSelection -> deleteSelection()
            is PreviewEdit.SelectPage -> {
                if (!validPageId(request.pageId)) fail("页面编号无效", PreviewFailureKind.INVALID_ARGUMENT)
                else selectPage(PageId(request.pageId))
            }
            is PreviewEdit.MovePage -> {
                if (request.beforePageId != null && !validPageId(request.beforePageId)) fail("页面编号无效", PreviewFailureKind.INVALID_ARGUMENT)
                else moveCurrentPage(request.beforePageId?.let(::PageId))
            }
            PreviewEdit.InsertPage -> insertPage()
            PreviewEdit.CopyPage -> copyCurrentPage()
            PreviewEdit.DeletePage -> deleteCurrentPage()
            PreviewEdit.Undo -> undo()
            PreviewEdit.Redo -> redo()
        }
        if (accepted) clearError()
        check(accepted || failure != null)
        return PreviewEditResult(accepted, failure, root().revision)
    }
    private fun validPageId(value: String) = value.isNotBlank() && value.length <= 128 && value.hasValidUnicode()
    private fun nextIdentity(kind: String, after: Long = sequence): Pair<String, Long>? {
        var next = after
        while (next < Long.MAX_VALUE) {
            val candidate = "$sessionNonce-$kind-${++next}"
            val retained = pending
            val pendingObject = (retained?.command as? CanvasCommand.AddStroke)?.objectId?.value
            if (!memory.identityWasUsed(candidate) && candidate != retained?.id?.value && candidate != pendingObject)
                return candidate to next
        }
        return null
    }
    private fun identity(kind: String): String? {
        nextIdentity(kind)?.let { (candidate, next) -> sequence = next; return candidate }
        fail("此会话编号已耗尽，请保留笔记并导出备份", PreviewFailureKind.IDENTITY_EXHAUSTED); return null
    }
    private fun operation(): CommandId? = identity("op")?.let(::CommandId)
    val isReadOnly: Boolean get() { ownerCheck(); return readOnly }
    /** Mode changes never cancel accepted input or resolve a retained completion implicitly. */
    fun setReadOnly(value: Boolean): Boolean {
        ownerCheck()
        if (retired) return fail("此会话已关闭，请重新打开笔记", PreviewFailureKind.CLOSED)
        if (value == readOnly) { clearError(); return true }
        if (pending != null) return fail("上一笔尚未提交，请先重试保存", PreviewFailureKind.PENDING_STROKE)
        if (input != null) return fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE)
        readOnly = value; clearError(); return true
    }
    private fun prepareEdit(contentChange: Boolean = true): Boolean {
        ownerCheck()
        if (retired) return fail("此会话已关闭，请重新打开笔记", PreviewFailureKind.CLOSED)
        if (readOnly && contentChange) return fail("阅读模式不能修改笔记", PreviewFailureKind.READ_ONLY)
        if (pending != null) return fail("上一笔尚未提交，请先重试保存", PreviewFailureKind.PENDING_STROKE)
        clearError(); return true
    }
    private fun commit(command: DocumentCommand): Boolean {
        ownerCheck()
        // Retire old derived references before any replacement root is published, including refusal.
        clearProjection()
        return when (val result = memory.commit(command)) {
            is DocumentCommit.Accepted -> { cancelStroke(); clearError(); true }
            is DocumentCommit.Rejected -> fail(when (result.reason) {
                DocumentRejection.JOURNAL_CAPACITY, DocumentRejection.HISTORY_CAPACITY, DocumentRejection.LIVE_BYTE_CAPACITY,
                DocumentRejection.IDENTITY_CAPACITY, DocumentRejection.OBJECT_CAPACITY, DocumentRejection.PAGE_CAPACITY -> "当前预览已达到编辑容量，请保留笔记并导出备份"
                else -> "操作未完成，原内容仍保留，请重试"
            }, PreviewFailureKind.DOCUMENT_REJECTED, result.reason)
        }
    }

    internal fun installMixedStrokeHitQuery(pressure: Boolean = false,
        query: (SceneSnapshot, LayerId, List<PointD>, Double?) -> MixedStrokeHitResult) {
        ownerCheck()
        check(mixedMemory && !retired && mixedStrokeHitQuery == null)
        mixedStrokeHitQuery = query
        controlledPressure = pressure
    }

    internal fun activePressureInput(): InputReplaySession? {
        ownerCheck()
        return if (controlledPressure && !retired) input else null
    }

    private fun applyMixedStrokeHits(root: DocumentRoot, path: List<PointD>, eraserRadius: Double?): Boolean {
        if (input != null) return fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE)
        val page = currentPage
        val result = checkNotNull(mixedStrokeHitQuery)(root.scene, page.layerId, path, eraserRadius)
        if (retired || root !== this.root() || selected != page.id || input != null || pending != null ||
            (eraserRadius != null && readOnly)) return fail("操作已过期，请重试", PreviewFailureKind.DOCUMENT_REJECTED)
        result.failure?.let {
            return fail(when (it) {
                PreviewFailureKind.INVALID_ARGUMENT -> "手势路径无效"
                PreviewFailureKind.CAPACITY -> "当前预览已达到编辑容量，请保留笔记并导出备份"
                else -> "操作未完成，原内容仍保留，请重试"
            }, it)
        }
        if (eraserRadius == null) {
            lassoSelection = result.ids
            return true
        }
        if (result.ids.isEmpty()) return true
        return commitStrokeDeletion(root, result.ids)
    }
    /** Lasso selection is presentation-only: no command, no revision change, no history entry. */
    fun lassoSelect(polygon: List<PointD>): Boolean {
        if (!prepareEdit(contentChange = false)) return false
        val root = root()
        if (mixedStrokeHitQuery != null) return applyMixedStrokeHits(root, polygon, null)
        val result = LassoRules.select(root, root.id, root.revision, selected, polygon, LASSO_PAIR_TEST_BUDGET)
        val plan = result.plan
        if (plan == null) {
            return when (result.failure) {
                LassoFailure.NO_HIT -> { lassoSelection = emptyList(); clearError(); true }
                LassoFailure.INVALID_PATH -> fail("套索路径无效", PreviewFailureKind.INVALID_ARGUMENT)
                LassoFailure.CAPACITY -> fail("当前预览已达到编辑容量，请保留笔记并导出备份", PreviewFailureKind.CAPACITY)
                else -> fail("操作未完成，原内容仍保留，请重试", PreviewFailureKind.DOCUMENT_REJECTED)
            }
        }
        lassoSelection = plan.objectIds(); clearError(); return true
    }

    /** One transform command for the whole selection, hence one undo entry; selection stays for further moves. */
    fun transformSelection(dx: Double, dy: Double, scaleFactor: Double = 1.0, anchor: PointD = PointD(0.0, 0.0)): Boolean {
        if (!prepareEdit()) return false
        if (lassoSelection.isEmpty()) return fail("请先圈选要操作的笔迹", PreviewFailureKind.EMPTY_SELECTION)
        val root = root()
        val result = LassoRules.transform(root, root.id, root.revision, selected, lassoSelection, dx, dy, scaleFactor, anchor)
        val plan = result.plan
        if (plan == null) {
            return when (result.failure) {
                LassoFailure.NO_CHANGE -> { clearError(); true }
                LassoFailure.INVALID_TRANSFORM -> fail("变换参数无效", PreviewFailureKind.INVALID_ARGUMENT)
                LassoFailure.MISSING_OBJECT, LassoFailure.WRONG_PAGE, LassoFailure.EMPTY_SELECTION -> {
                    lassoSelection = emptyList(); fail("选择已失效，请重新圈选", PreviewFailureKind.EMPTY_SELECTION)
                }
                else -> fail("操作未完成，原内容仍保留，请重试", PreviewFailureKind.DOCUMENT_REJECTED)
            }
        }
        val changes = plan.changes().map { (id, transform) ->
            val old = root.scene.find(id)!!
            ObjectChange(old, old.copy(objectRevision = old.objectRevision + 1, transform = transform))
        }
        val op = operation() ?: return false
        val prepared = SceneReducer.prepareChanges(root.scene, op, changes)
        if (prepared !is PrepareResult.Prepared) return fail("操作未完成，原内容仍保留，请重试", PreviewFailureKind.DOCUMENT_REJECTED)
        return commit(DocumentCommand.PreparedCanvas(selected, prepared.patch))
    }

    fun deleteSelection(): Boolean {
        if (!prepareEdit()) return false
        if (lassoSelection.isEmpty()) return fail("请先圈选要操作的笔迹", PreviewFailureKind.EMPTY_SELECTION)
        val root = root()
        val changes = mutableListOf<ObjectChange>()
        for (id in lassoSelection) {
            val old = root.scene.find(id) ?: run {
                lassoSelection = emptyList(); return fail("选择已失效，请重新圈选", PreviewFailureKind.EMPTY_SELECTION)
            }
            changes.add(ObjectChange(old, null))
        }
        val op = operation() ?: return false
        val prepared = SceneReducer.prepareChanges(root.scene, op, changes)
        if (prepared !is PrepareResult.Prepared) return fail("操作未完成，原内容仍保留，请重试", PreviewFailureKind.DOCUMENT_REJECTED)
        if (!commit(DocumentCommand.PreparedCanvas(selected, prepared.patch))) return false
        lassoSelection = emptyList(); return true
    }

    /** One eraser gesture deletes every hit as one PreparedCanvas command, hence one undo entry. */
    fun eraseStrokes(path: List<PointD>, radius: Double): Boolean {
        if (!prepareEdit()) return false
        val root = root()
        if (mixedStrokeHitQuery != null) return applyMixedStrokeHits(root, path, radius)
        val result = EraserRules.plan(root, root.id, root.revision, selected, path, radius, ERASER_PAIR_TEST_BUDGET)
        val plan = result.plan
        if (plan == null) {
            return when (result.failure) {
                EraserFailure.NO_HIT -> { clearError(); true }
                EraserFailure.INVALID_PATH -> fail("橡皮路径无效", PreviewFailureKind.INVALID_ARGUMENT)
                EraserFailure.CAPACITY -> fail("当前预览已达到编辑容量，请保留笔记并导出备份", PreviewFailureKind.CAPACITY)
                EraserFailure.MISSING_PAGE -> fail("页面不存在", PreviewFailureKind.MISSING_PAGE)
                else -> fail("操作未完成，原内容仍保留，请重试", PreviewFailureKind.DOCUMENT_REJECTED)
            }
        }
        return commitStrokeDeletion(root, plan.objectIds())
    }

    private fun commitStrokeDeletion(root: DocumentRoot, ids: List<ObjectId>): Boolean {
        val changes = ids.map { ObjectChange(root.scene.find(it)!!, null) }
        val op = operation() ?: return false
        val prepared = SceneReducer.prepareChanges(root.scene, op, changes)
        if (prepared !is PrepareResult.Prepared) return fail("操作未完成，原内容仍保留，请重试", PreviewFailureKind.DOCUMENT_REJECTED)
        return commit(DocumentCommand.PreparedCanvas(selected, prepared.patch))
    }
    fun selectPage(id: PageId): Boolean {
        ownerCheck()
        if (retired) return fail("此会话已关闭，请重新打开笔记", PreviewFailureKind.CLOSED)
        if (root().findPage(id) == null) return fail("页面不存在", PreviewFailureKind.MISSING_PAGE)
        if (id == selected) { clearError(); return true }
        if (!prepareEdit(contentChange = false)) return false
        cancelStroke(); clearProjection(); selected = id; lassoSelection = emptyList(); clearError(); return true // Presentation-only; no root commit.
    }
    fun insertPage(): Boolean {
        if (!prepareEdit()) return false
        val root = root(); val source = currentPage
        val page = PageId(identity("page") ?: return false); val layer = LayerId(identity("layer") ?: return false)
        val op = operation() ?: return false
        val before = root.pages().getOrNull(currentPageIndex + 1)?.id
        if (!commit(DocumentCommand.InsertPage(op, root.id, root.revision, PageDescriptor(page, layer, source.width, source.height, source.paper), before))) return false
        selected = page; lassoSelection = emptyList(); return true
    }
    fun moveCurrentPage(before: PageId?): Boolean {
        if (!prepareEdit()) return false
        val root = root(); val op = operation() ?: return false
        return commit(DocumentCommand.MovePage(op, root.id, root.revision, selected, before))
    }
    fun copyCurrentPage(): Boolean {
        if (!prepareEdit()) return false
        val root = root(); val source = currentPage; val objects = visible()
        val currentPoints = totalPoints(root)
        if (objects.sumOf { it.samples.size } > documentPointLimit - currentPoints) return fail("复制后将超过预览容量，原页面仍保留", PreviewFailureKind.CAPACITY)
        val page = PageId(identity("page") ?: return false); val layer = LayerId(identity("layer") ?: return false)
        val mapping = linkedMapOf<ObjectId, ObjectId>()
        for (obj in objects) mapping[obj.id] = ObjectId(identity("ink") ?: return false)
        val op = operation() ?: return false
        if (!commit(DocumentCommand.CopyPage(op, root.id, root.revision, selected, source.contentRevision, page, layer,
                mapping, root.pages().getOrNull(currentPageIndex + 1)?.id))) return false
        selected = page; lassoSelection = emptyList(); return true
    }
    fun deleteCurrentPage(): Boolean {
        if (!prepareEdit()) return false
        val root = root(); val index = currentPageIndex; val op = operation() ?: return false
        if (!commit(DocumentCommand.DeletePage(op, root.id, root.revision, selected))) return false
        repairSelection(index); lassoSelection = emptyList(); return true
    }
    private fun repairSelection(previousIndex: Int) {
        val root = root()
        if (root.findPage(selected) == null) selected = root.page(previousIndex.coerceIn(0, root.pageCount - 1)).id
    }
    fun setPaper(width: Double, height: Double, paper: PaperKind): Boolean {
        if (!prepareEdit()) return false
        if (!width.isFinite() || !height.isFinite() || width !in 1.0..14_400.0 || height !in 1.0..14_400.0)
            return fail("纸张尺寸无效", PreviewFailureKind.INVALID_ARGUMENT)
        val root = root(); val op = operation() ?: return false
        return commit(DocumentCommand.SetPaper(op, root.id, root.revision, selected, width, height, paper))
    }
    fun rename(value: String): Boolean {
        if (!prepareEdit()) return false
        val trimmed = value.trim(); var end = minOf(120, trimmed.length)
        if (end < trimmed.length && end > 0 && trimmed[end - 1].isHighSurrogate() && trimmed[end].isLowSurrogate()) end--
        val title = trimmed.substring(0, end).ifBlank { "未命名笔记" }
        if (!title.hasValidUnicode()) return fail("标题包含无效字符", PreviewFailureKind.INVALID_ARGUMENT)
        val root = root(); if (title == root.title) return true
        val op = operation() ?: return false
        return commit(DocumentCommand.Rename(op, root.id, root.revision, title))
    }
    fun undo(): Boolean = traverse(true)
    fun redo(): Boolean = traverse(false)
    private fun traverse(undo: Boolean): Boolean {
        if (!prepareEdit()) return false
        val status = memory.status(); val top = (if (undo) status.nextUndoOperationId else status.nextRedoOperationId) ?: return fail("没有可撤销或重做的操作", PreviewFailureKind.HISTORY_EMPTY)
        val root = root(); val index = currentPageIndex; val op = operation() ?: return false
        val command = if (undo) DocumentCommand.Undo(op, root.id, root.revision, top) else DocumentCommand.Redo(op, root.id, root.revision, top)
        if (!commit(command)) return false
        repairSelection(index); lassoSelection = emptyList(); return true
    }

    internal fun pageTextBoxes(): List<TextSceneObject> {
        ownerCheck()
        val layer = currentPage.layerId
        val out = mutableListOf<TextSceneObject>()
        root().scene.forEachSceneObject { obj ->
            if (obj is TextSceneObject && obj.layerId == layer) out.add(obj)
        }
        return out
    }

    internal fun createTextBox(
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        text: String,
        size: Double,
        argb: Int,
        bold: Boolean,
        fontRequest: String?,
        compositionConfirmed: Boolean = true,
    ): ObjectId? {
        if (!prepareEdit()) return null
        if (input != null) { fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE); return null }
        if (!compositionConfirmed) { fail("输入法尚未确认上屏，未创建文本框", PreviewFailureKind.INVALID_INPUT); return null }
        if (!x.isFinite() || !y.isFinite() || !width.isFinite() || !height.isFinite() || width !in 1.0..14_400.0 || height !in 1.0..14_400.0) {
            fail("文本框尺寸或位置无效", PreviewFailureKind.INVALID_ARGUMENT); return null
        }
        val style = TextStyleDraft(size, argb, bold, fontRequest)
        val runs = if (text.isEmpty()) emptyList() else listOf(TextRunDraft(0, text.length, style))
        val payload = TextPayloadDraft.create(1, text, width, height, style, runs, PagedPreviewCodec.TEXT_CODEC_BUDGET).payload
            ?: run { fail("文本内容或样式无效", PreviewFailureKind.INVALID_ARGUMENT); return null }
        val objectId = ObjectId(identity("txt") ?: return null)
        val op = operation() ?: return null
        val root = root()
        val transform = Affine2D(1.0, 0.0, 0.0, 1.0, x, y)
        return if (commit(UpsertTextBox(op, root.id, root.revision, selected, objectId, payload, transform, expectedObjectRevision = null))) {
            lassoSelection = emptyList()
            objectId
        } else null
    }

    internal fun updateTextBox(
        objectId: ObjectId,
        text: String,
        width: Double,
        height: Double,
        size: Double,
        argb: Int,
        bold: Boolean,
        fontRequest: String?,
        x: Double,
        y: Double,
        compositionConfirmed: Boolean,
    ): Boolean {
        if (!prepareEdit()) return false
        if (input != null) return fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE)
        if (!compositionConfirmed) return fail("输入法尚未确认上屏，未提交修改", PreviewFailureKind.INVALID_INPUT)
        if (!x.isFinite() || !y.isFinite() || !width.isFinite() || !height.isFinite() || width !in 1.0..14_400.0 || height !in 1.0..14_400.0) {
            return fail("文本框尺寸或位置无效", PreviewFailureKind.INVALID_ARGUMENT)
        }
        val root = root()
        val existing = root.scene.findObject(objectId) as? TextSceneObject
            ?: return fail("文本框不存在", PreviewFailureKind.INVALID_ARGUMENT)
        if (existing.layerId != currentPage.layerId) {
            return fail("文本框不在当前页", PreviewFailureKind.INVALID_ARGUMENT)
        }
        val style = TextStyleDraft(size, argb, bold, fontRequest)
        val runs = if (text.isEmpty()) emptyList() else listOf(TextRunDraft(0, text.length, style))
        val payload = TextPayloadDraft.create(1, text, width, height, style, runs, PagedPreviewCodec.TEXT_CODEC_BUDGET).payload
            ?: return fail("文本内容或样式无效", PreviewFailureKind.INVALID_ARGUMENT)
        val transform = Affine2D(1.0, 0.0, 0.0, 1.0, x, y)
        val next = existing.copy(payload = payload, transform = transform)
        if (sameTextContent(existing, next)) { clearError(); return true }
        val op = operation() ?: return false
        return commit(UpsertTextBox(op, root.id, root.revision, selected, objectId, payload, transform, existing.objectRevision))
    }

    internal fun deleteTextBox(objectId: ObjectId): Boolean {
        if (!prepareEdit()) return false
        if (input != null) return fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE)
        val root = root()
        val existing = root.scene.findObject(objectId) as? TextSceneObject
            ?: return fail("文本框不存在", PreviewFailureKind.INVALID_ARGUMENT)
        if (existing.layerId != currentPage.layerId) {
            return fail("文本框不在当前页", PreviewFailureKind.INVALID_ARGUMENT)
        }
        val op = operation() ?: return false
        return commit(DeleteTextBox(op, root.id, root.revision, selected, objectId, existing.objectRevision))
    }

    internal fun pageImages(): List<ImageSceneObject> {
        ownerCheck()
        val layer = currentPage.layerId
        val out = mutableListOf<ImageSceneObject>()
        root().scene.forEachSceneObject { obj ->
            if (obj is ImageSceneObject && obj.layerId == layer) out.add(obj)
        }
        return out
    }

    internal fun insertImage(
        original: OriginalImageRef,
        topLeft: PointD,
        pageUnitsPerPixel: Double,
        maxSourcePixels: Long = 32_000_000L,
    ): ObjectId? {
        if (!prepareEdit()) return null
        if (input != null) { fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE); return null }
        val objectId = ObjectId(identity("img") ?: return null)
        val op = operation() ?: return null
        val root = root()
        val request = ImageInsertRequest(op, root.id, root.revision, selected, objectId, topLeft, pageUnitsPerPixel)
        val prepared = ImageInsertRules.prepare(root, request, original, maxSourcePixels)
        val plan = (prepared as? ImageInsertResult.Prepared)?.plan
            ?: run { fail("图片参数或尺寸无效，未插入", PreviewFailureKind.INVALID_ARGUMENT); return null }
        val decodedTransform = plan.decodedToPage(original.pixelWidth, original.pixelHeight, DecodedImageOrientation.SOURCE)
            ?: run { fail("图片方向变换无效，未插入", PreviewFailureKind.INVALID_ARGUMENT); return null }
        return if (commit(UpsertImageObject(op, root.id, root.revision, selected, objectId, original, decodedTransform, null))) {
            lassoSelection = emptyList()
            objectId
        } else null
    }

    internal fun transformImage(
        objectId: ObjectId,
        dx: Double,
        dy: Double,
        scaleFactor: Double,
        rotationDegrees: Double,
    ): Boolean {
        if (!prepareEdit()) return false
        if (input != null) return fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE)
        if (!dx.isFinite() || !dy.isFinite() || !scaleFactor.isFinite() || scaleFactor <= 0.0 || !rotationDegrees.isFinite()) {
            return fail("图片变换参数无效", PreviewFailureKind.INVALID_ARGUMENT)
        }
        val root = root()
        val existing = root.scene.findObject(objectId) as? ImageSceneObject
            ?: return fail("图片不存在", PreviewFailureKind.INVALID_ARGUMENT)
        if (existing.layerId != currentPage.layerId) return fail("图片不在当前页", PreviewFailureKind.INVALID_ARGUMENT)
        val b = existing.bounds()
        val cx = (b.left + b.right) / 2.0
        val cy = (b.top + b.bottom) / 2.0
        val rad = rotationDegrees * kotlin.math.PI / 180.0
        val cos = kotlin.math.cos(rad)
        val sin = kotlin.math.sin(rad)
        val toOrigin = Affine2D(tx = -cx, ty = -cy)
        val scaleRotate = Affine2D(
            a = cos * scaleFactor,
            b = sin * scaleFactor,
            c = -sin * scaleFactor,
            d = cos * scaleFactor,
        )
        val back = Affine2D(tx = cx + dx, ty = cy + dy)
        val nextTransform = existing.transform.then(toOrigin).then(scaleRotate).then(back)
        if (nextTransform.inverseOrNull() == null) return fail("图片变换结果无效", PreviewFailureKind.INVALID_ARGUMENT)
        val next = existing.copy(transform = nextTransform)
        if (sameImageContent(existing, next)) { clearError(); return true }
        val op = operation() ?: return false
        return commit(UpsertImageObject(op, root.id, root.revision, selected, objectId, existing.original, nextTransform, existing.objectRevision))
    }

    internal fun deleteImage(objectId: ObjectId): Boolean {
        if (!prepareEdit()) return false
        if (input != null) return fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE)
        val root = root()
        val existing = root.scene.findObject(objectId) as? ImageSceneObject
            ?: return fail("图片不存在", PreviewFailureKind.INVALID_ARGUMENT)
        if (existing.layerId != currentPage.layerId) return fail("图片不在当前页", PreviewFailureKind.INVALID_ARGUMENT)
        val op = operation() ?: return false
        return commit(DeleteImageObject(op, root.id, root.revision, selected, objectId, existing.objectRevision))
    }

    internal fun reorderObjects(objectIds: List<ObjectId>, direction: ObjectOrderDirection): Boolean {
        if (!prepareEdit()) return false
        if (input != null) return fail("请先完成当前笔画", PreviewFailureKind.ACTIVE_STROKE)
        val root = root()
        val op = operation() ?: return false
        return commit(OrderObjects(op, root.id, root.revision, selected, objectIds, direction))
    }
    fun selectPen(argb: Int, width: Double, kind: BrushKind = BrushKind.MONOLINE): Boolean {
        ownerCheck()
        if (retired) return fail("此会话已关闭，请重新打开笔记", PreviewFailureKind.CLOSED)
        if (!width.isFinite() || width !in 0.5..16.0) return fail("笔宽无效", PreviewFailureKind.INVALID_ARGUMENT)
        // The draft pressure profile is confined to the original in-memory host.
        if (kind == BrushKind.PRESSURE && !controlledPressure)
            return fail("压感笔将在后续版本提供", PreviewFailureKind.UNSUPPORTED_BRUSH)
        if (kind != penKind) preparedStroke = null
        color = argb; this.width = width; this.penKind = kind; clearError(); return true
    }
    val inputBatchLimit: Int get() = PREVIEW_INPUT_BATCH_LIMIT
    private fun totalPoints(root: DocumentRoot): Int {
        var count = 0
        root.scene.forEachSceneObject { if (it is StrokeObject) count += it.samples.size }
        return count
    }
    /** Copy-before-admission guard for synchronous platform producers. Null permits preparation only:
     * no samples or identities are accepted, and offerRealBatch repeats the checks after copying.
     * Stay on the same owner; this is not a reservation token or a content receipt.
     * No platform event is retained, and intervening edits can invalidate this observation.
     */
    fun prepareRealBatch(phase: PointerPhase, count: Int): PreviewInputResult? {
        checkRealBatchShape(phase, count)?.let { return it }
        if (phase == PointerPhase.DOWN) {
            val plan = planNewStroke(count, root())
            if (plan is NewStrokePlan.Refused) return plan.result
        }
        return null
    }
    private fun checkRealBatchShape(phase: PointerPhase, count: Int): PreviewInputResult? {
        realBatchGate(phase)?.let { return it }
        if (count > PREVIEW_INPUT_BATCH_LIMIT) return rejectRealBatch(PreviewFailureKind.INPUT_BATCH_CAPACITY)
        if (count < 0 || (phase == PointerPhase.CANCEL && count != 0) ||
            ((phase == PointerPhase.DOWN || phase == PointerPhase.MOVE) && count == 0))
            return rejectRealBatch(PreviewFailureKind.INVALID_INPUT, InputRejection.INVALID_BATCH)
        if (phase == PointerPhase.DOWN) {
            val operation = nextIdentity("op") ?: return rejectRealBatch(PreviewFailureKind.IDENTITY_EXHAUSTED)
            val objectId = nextIdentity("ink", operation.second) ?: return rejectRealBatch(PreviewFailureKind.IDENTITY_EXHAUSTED)
            if (inputReservation(count, operation.first, objectId.first, currentPage) > inputByteLimit)
                return rejectRealBatch(PreviewFailureKind.CAPACITY, InputRejection.CAPACITY)
        } else if (phase != PointerPhase.CANCEL && count > inputPointLimit - input!!.activeRealSamples) {
            return rejectRealBatch(PreviewFailureKind.CAPACITY, InputRejection.CAPACITY)
        }
        return null
    }
    /** Raw buffers are read synchronously and never retained; callers must not mutate during this call. */
    @OptIn(ExperimentalObjCRefinement::class)
    @HiddenFromObjC
    fun offerRealBatch(phase: PointerPhase, eventTimeMicros: Long, xs: DoubleArray, ys: DoubleArray,
                       pressures: FloatArray, times: LongArray): PreviewInputResult {
        checkRealBatchShape(phase, xs.size)?.let { return it }
        val count = xs.size
        if (count != ys.size || count != pressures.size || count != times.size || eventTimeMicros < 0)
            return rejectRealBatch(PreviewFailureKind.INVALID_INPUT, InputRejection.INVALID_BATCH)
        var time = -1L
        for (i in 0 until count) {
            if (!xs[i].isFinite() || !ys[i].isFinite() || kotlin.math.abs(xs[i]) > 1e9 || kotlin.math.abs(ys[i]) > 1e9 ||
                !pressures[i].isFinite() || pressures[i] !in 0f..1f || times[i] < 0 || times[i] < time || times[i] > eventTimeMicros)
                return rejectRealBatch(PreviewFailureKind.INVALID_INPUT, InputRejection.INVALID_BATCH)
            time = times[i]
        }
        val current = root()
        val session: InputReplaySession
        val sequence: Long
        var command = strokeCommand; var objectId = strokeObject; var page = strokePage
        if (phase == PointerPhase.DOWN) {
            val plan = when (val planned = planNewStroke(count, current)) {
                is NewStrokePlan.Refused -> return planned.result
                is NewStrokePlan.Ready -> planned
            }
            preparedStroke = null
            this.sequence = plan.lastIdentity
            command = plan.command
            objectId = plan.objectId
            page = selected; session = InputReplaySession(plan.pointCapacity); sequence = 0
            inputPointLimit = plan.pointCapacity
            inputReservation = plan.reservation
        } else {
            session = input!!; sequence = inputSequence
            if (sequence == Long.MAX_VALUE) return rejectRealBatch(PreviewFailureKind.IDENTITY_EXHAUSTED)
        }
        // Original session copies validated scalars directly into its arena; no InputSample/InputBatch lists.
        val result = session.consumeReal(sequence, eventTimeMicros, 1, PointerTool.STYLUS, phase, xs, ys, pressures, times,
            StrokeTarget(current.id, current.findPage(page!!)!!.layerId, BrushSpec(penKind, 1, width, color)))
        if (result is InputResult.Rejected) return rejectRealBatch(
            if (result.reason == InputRejection.CAPACITY) PreviewFailureKind.CAPACITY else PreviewFailureKind.INVALID_INPUT, result.reason)
        strokeCommand = command; strokeObject = objectId; strokePage = page
        inputSequence = sequence + 1
        if (result is InputResult.Cancelled) {
            input = null; clearError(); return inputResult(PreviewInputDisposition.CANCELLED, 0)
        }
        if (result is InputResult.Completed) {
            pending = DocumentCommand.Canvas(page, result.stroke.command(command!!, objectId!!, current.revision))
            input = null
            val committed = retryPendingStroke()
            return inputResult(if (committed) PreviewInputDisposition.COMMITTED else PreviewInputDisposition.PENDING_COMMIT, count)
        }
        input = session; clearError()
        return inputResult(PreviewInputDisposition.ACCEPTED, count)
    }
    private sealed interface NewStrokePlan {
        class Ready(val revision: Long, val page: PageId, val identitySequence: Long, val count: Int,
                    val command: CommandId, val objectId: ObjectId, val lastIdentity: Long,
                    val pointCapacity: Int, val reservation: Long) : NewStrokePlan
        class Refused(val result: PreviewInputResult) : NewStrokePlan
    }
    /** Plan against the current root and peek identities without consuming them. */
    private fun planNewStroke(count: Int, root: DocumentRoot): NewStrokePlan {
        // The authority publishes journal/identity/history changes with a new root revision.
        // Selection and peeked identities can change independently. Keep no root or samples here.
        val pageId = selected
        preparedStroke?.let {
            if (it.revision == root.revision && it.page == pageId && it.identitySequence == sequence && it.count == count)
                return it
            preparedStroke = null
        }
        fun noCapacity() = NewStrokePlan.Refused(rejectRealBatch(PreviewFailureKind.CAPACITY, InputRejection.CAPACITY))
        fun exhausted() = NewStrokePlan.Refused(rejectRealBatch(PreviewFailureKind.IDENTITY_EXHAUSTED))
        val remaining = documentPointLimit - totalPoints(root)
        val maximum = minOf(if (penKind == BrushKind.PRESSURE) CONTROLLED_PRESSURE_POINT_LIMIT
            else PagedPreviewCodec.MAX_STROKE_POINTS, remaining)
        if (root.scene.objectCount >= inputObjectLimit || count > maximum) return noCapacity()
        val (operation, opSequence) = nextIdentity("op") ?: return exhausted()
        val (objectValue, objectSequence) = nextIdentity("ink", opSequence) ?: return exhausted()
        val objectId = ObjectId(objectValue)
        val page = root.findPage(pageId)!!
        val capacity = memory.strokeInputCapacity(objectId, pageId)
        val pointCapacity = affordableInputPoints(minOf(maximum, capacity.points), operation, objectValue, page)
        if (count > pointCapacity) {
            if (count <= capacity.points || capacity.limitingReason == DocumentRejection.LIVE_BYTE_CAPACITY) return noCapacity()
            fail("当前预览编辑容量不足，本批未接收，请先保存或导出现有内容", PreviewFailureKind.DOCUMENT_REJECTED, capacity.limitingReason)
            return NewStrokePlan.Refused(inputResult(PreviewInputDisposition.REJECTED, 0, InputRejection.CAPACITY))
        }
        return NewStrokePlan.Ready(root.revision, pageId, sequence, count, CommandId(operation), objectId,
            objectSequence, pointCapacity, inputReservation(pointCapacity, operation, objectValue, page))
            .also { preparedStroke = it }
    }
    /** Reserve the entire admitted stroke, including completion overlap, before allocating identities.
     * Rejection never lowers an active session's capacity or drops its accepted prefix.
     */
    private fun inputReservation(points: Int, operation: String, objectId: String, page: PageDescriptor): Long =
        PREVIEW_INPUT_PRODUCER_BYTES + maxOf(InputReplaySession.reservationBytes(points),
            PreviewRecoveryCodec.pendingCharge(operation, page.id.value, objectId, page.layerId.value, points))
    private fun affordableInputPoints(maximum: Int, operation: String, objectId: String, page: PageDescriptor): Int {
        var low = 0; var high = maximum
        while (low < high) {
            val mid = low + (high - low + 1) / 2
            if (inputReservation(mid, operation, objectId, page) <= inputByteLimit) low = mid else high = mid - 1
        }
        return low
    }
    internal fun realBatchGate(phase: PointerPhase): PreviewInputResult? {
        ownerCheck()
        if (retired) return rejectRealBatch(PreviewFailureKind.CLOSED)
        if (readOnly) return rejectRealBatch(PreviewFailureKind.READ_ONLY)
        if (pending != null) return rejectRealBatch(PreviewFailureKind.PENDING_STROKE)
        if (phase == PointerPhase.DOWN && input != null) return rejectRealBatch(PreviewFailureKind.ACTIVE_STROKE)
        if (phase != PointerPhase.DOWN && input == null) return rejectRealBatch(PreviewFailureKind.NO_ACTIVE_STROKE)
        return null
    }
    internal fun rejectRealBatch(kind: PreviewFailureKind, reason: InputRejection? = null): PreviewInputResult {
        ownerCheck()
        fail(when (kind) {
            PreviewFailureKind.READ_ONLY -> "阅读模式不接收笔迹，本批未接收"
            PreviewFailureKind.CLOSED -> "此会话已关闭，请重新打开笔记"
            PreviewFailureKind.PENDING_STROKE -> "请先重试当前笔画，本批未接收"
            PreviewFailureKind.ACTIVE_STROKE -> "请先完成当前笔画，本批未接收"
            PreviewFailureKind.NO_ACTIVE_STROKE -> "没有进行中的笔画"
            PreviewFailureKind.INPUT_BATCH_CAPACITY -> "输入批次超限，本批未接收"
            PreviewFailureKind.CAPACITY -> "此预览已达到笔迹容量，本批未接收"
            PreviewFailureKind.IDENTITY_EXHAUSTED -> "此会话编号已耗尽，本批未接收"
            else -> "输入数据无效，本批未接收"
        }, kind)
        return inputResult(PreviewInputDisposition.REJECTED, 0, reason)
    }
    private fun inputResult(disposition: PreviewInputDisposition, accepted: Int, reason: InputRejection? = null) =
        PreviewInputResult(disposition, accepted, input?.activeRealSamples ?: 0, failure, reason)

    /** Legacy Boolean adapters preserve their explicit unfinished-stroke cancellation on invalid input. */
    private fun legacyInput(phase: PointerPhase, x: Double, y: Double, pressure: Float, timeMicros: Long): Boolean {
        val result = checkRealBatchShape(phase, 1) ?:
            offerRealBatch(phase, timeMicros, doubleArrayOf(x), doubleArrayOf(y), floatArrayOf(pressure), longArrayOf(timeMicros))
        if (result.disposition == PreviewInputDisposition.REJECTED && phase != PointerPhase.DOWN) cancelStroke()
        return result.disposition == PreviewInputDisposition.ACCEPTED || result.disposition == PreviewInputDisposition.COMMITTED
    }
    fun beginStroke(x: Double, y: Double, pressure: Float, timeMicros: Long): Boolean = legacyInput(PointerPhase.DOWN, x, y, pressure, timeMicros)
    fun appendStroke(x: Double, y: Double, pressure: Float, timeMicros: Long): Boolean = legacyInput(PointerPhase.MOVE, x, y, pressure, timeMicros)
    fun endStroke(x: Double, y: Double, pressure: Float, timeMicros: Long): Boolean = legacyInput(PointerPhase.UP, x, y, pressure, timeMicros)
    fun cancelStroke() { ownerCheck(); input?.close(); input = null; preparedStroke = null }
    fun retryPendingStroke(): Boolean {
        ownerCheck()
        if (retired) return fail("此会话已关闭，请重新打开笔记", PreviewFailureKind.CLOSED)
        val command = pending ?: run { clearError(); return true }
        if (!commit(command)) return false
        pending = null; return true
    }
    /** Read-only display of completed ink on the selected page. Shares immutable sample/brush values. */
    fun pendingInk(): PreviewPendingInk? {
        ownerCheck()
        val command = pending?.takeIf { it.pageId == selected }?.command as? CanvasCommand.AddStroke ?: return null
        return PreviewPendingInk(command.samples, command.target.brush)
    }
    /** Immutable completed command remains here after capacity failure; cancel/selection cannot discard it. */
    fun pendingStroke(): DocumentCommand.Canvas? { ownerCheck(); return pending }
    /** Host calls only after immutable snapshot admission. Pending completed ink prevents retirement. */
    fun retire(): Boolean {
        ownerCheck()
        if (pending != null) return fail("仍有笔迹未提交，请保留当前页面并重试", PreviewFailureKind.PENDING_STROKE)
        mixedStrokeHitQuery = null
        cancelStroke(); clearProjection(); memory.retireEditingState(); retired = true; return true
    }
    /** Host may transfer responsibility only after this exact checkpoint's atomic IO receipt.
     * Retain the immutable command here too; the retired session can never submit it again.
     */
    fun retireAfterRecovery(snapshot: PagedPreviewSnapshot): Boolean {
        ownerCheck()
        if (pending == null || snapshot.root !== root() || snapshot.pending !== pending) return false
        cancelStroke(); clearProjection(); memory.retireEditingState(); retired = true; return true
    }
    /** Committed content only. Capturing does not transfer responsibility for any pending completed stroke. */
    fun capture(): PagedPreviewSnapshot {
        require(!mixedMemory) { "Mixed memory preview has no legacy file representation" }
        return PagedPreviewSnapshot(root())
    }

    /** Complete accepted input, including an uncommitted completion. Active input is never a checkpoint. */
    fun captureRecovery(): PagedPreviewSnapshot {
        ownerCheck()
        require(!mixedMemory) { "Mixed memory preview has no legacy file representation" }
        return PagedPreviewSnapshot(root(), pending)
    }

    companion object {
        private const val MIXED_POINT_LIMIT = 1_020_000
        /** Explicit in-memory C1 session for the original host. No legacy file adoption or save receipt. */
        @Throws(IllegalArgumentException::class)
        fun openMixedMemoryPreview(initial: DocumentRoot, sessionNonce: String, ownerCheck: () -> Unit): PagedPreviewNotebook {
            ownerCheck()
            require(initial.pageCount == 1 && validSessionNonce(sessionNonce))
            var points = 0L
            var mixed = false
            initial.scene.forEachSceneObject { obj ->
                when (obj) {
                    is StrokeObject -> {
                        require(obj.samples.size <= PagedPreviewCodec.MAX_STROKE_POINTS)
                        points += obj.samples.size
                    }
                    is ImageSceneObject, is TextSceneObject -> mixed = true
                    else -> throw IllegalArgumentException("Unsupported canonical mixed object")
                }
            }
            require(mixed && points <= MIXED_POINT_LIMIT) { "Invalid mixed preview scene" }
            return PagedPreviewNotebook(initial, sessionNonce,
                DocumentBudget(maxPages = 1, maxObjects = 10_132, liveBytes = 32L * 1024 * 1024),
                ownerCheck, true)
        }
        /** Candidate pair-test ceiling for one eraser gesture; dense pages need the spatial index port later. */
        private const val ERASER_PAIR_TEST_BUDGET = 1_000_000
        private const val LASSO_PAIR_TEST_BUDGET = 1_000_000
        /** Validate the entire immutable checkpoint before constructing the original authority. No auto-commit. */
        fun openRecovery(snapshot: PagedPreviewSnapshot, sessionNonce: String, budget: DocumentBudget = DocumentBudget(),
                         ownerCheck: () -> Unit = {}): PreviewNotebookOpen {
            ownerCheck()
            if (exceedsRecoveryInputBudget(snapshot, budget))
                return PreviewNotebookOpen(null, PreviewOpenFailure.INPUT_CAPACITY)
            val opened = open(snapshot.root, sessionNonce, budget, ownerCheck)
            val note = opened.notebook ?: return opened
            snapshot.pending?.let { command ->
                note.pending = command
                note.selected = command.pageId
            }
            return opened
        }
        @JvmSynthetic
        internal fun exceedsRecoveryInputBudget(snapshot: PagedPreviewSnapshot, budget: DocumentBudget): Boolean =
            snapshot.pending?.let { PreviewRecoveryCodec.pendingCharge(it) > budget.inputBytes } == true

        @JvmSynthetic
        internal fun checkOpenContentAndBudget(initial: DocumentRoot, budget: DocumentBudget): PreviewNotebookOpen? {
            if (budget.maxPages > PagedPreviewCodec.MAX_PAGES || budget.maxObjects > PagedPreviewCodec.MAX_OBJECTS || budget.liveBytes > 8L * 1024 * 1024)
                return PreviewNotebookOpen(null, PreviewOpenFailure.UNSUPPORTED_BUDGET)
            val read = PreviewDocumentReader.accept(initial)
            if (read.failure != null) return PreviewNotebookOpen(null, when (read.failure) {
                PreviewReadFailure.UNSUPPORTED_PREVIEW_CONTENT -> PreviewOpenFailure.UNSUPPORTED_CONTENT
                else -> PreviewOpenFailure.INVALID_CONTENT
            })
            val capacity = MemoryDocumentAuthority.initialCapacityFailure(initial, budget)
            return capacity?.let { PreviewNotebookOpen(null, PreviewOpenFailure.DOCUMENT_CAPACITY, it) }
        }
        private fun validSessionNonce(value: String) = value.length in 1..48 &&
            value.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }

        /** Validated adoption of one immutable root. No owner/IO/allocator failures are caught.
         * Validation creates no authority; only a successful result constructs the original notebook.
         */
        fun open(initial: DocumentRoot, sessionNonce: String, budget: DocumentBudget = DocumentBudget(),
                 ownerCheck: () -> Unit = {}): PreviewNotebookOpen {
            ownerCheck()
            if (!validSessionNonce(sessionNonce)) return PreviewNotebookOpen(null, PreviewOpenFailure.INVALID_SESSION_NONCE)
            checkOpenContentAndBudget(initial, budget)?.let { return it }
            return PreviewNotebookOpen(PagedPreviewNotebook(initial, sessionNonce, budget, ownerCheck), null)
        }
        /** Raw creation parameters are validated before canonical value constructors or mutable authority.
         * Budget/paper are already-valid values. Owner/programmer/allocator failures are never caught.
         */
        fun createValidated(documentId: String, title: String, sessionNonce: String,
                            width: Double = 595.0, height: Double = 842.0, paper: PaperKind = PaperKind.BLANK,
                            budget: DocumentBudget = DocumentBudget(), ownerCheck: () -> Unit): PreviewNotebookOpen {
            ownerCheck()
            if (documentId.isBlank() || documentId.length > 128 || !documentId.hasValidUnicode())
                return PreviewNotebookOpen(null, PreviewOpenFailure.INVALID_DOCUMENT_ID)
            if (title.length > 120 || !title.hasValidUnicode()) return PreviewNotebookOpen(null, PreviewOpenFailure.INVALID_TITLE)
            if (!validSessionNonce(sessionNonce)) return PreviewNotebookOpen(null, PreviewOpenFailure.INVALID_SESSION_NONCE)
            if (!width.isFinite() || !height.isFinite() || width !in 1.0..14_400.0 || height !in 1.0..14_400.0)
                return PreviewNotebookOpen(null, PreviewOpenFailure.INVALID_PAGE)
            val initial = DocumentRoot.empty(SceneId(documentId), title,
                PageDescriptor(PageId("$sessionNonce-page-0"), LayerId("$sessionNonce-layer-0"), width, height, paper))
            return open(initial, sessionNonce, budget, ownerCheck)
        }
        @Throws(IllegalArgumentException::class)
        fun create(documentId: String, title: String, sessionNonce: String): PagedPreviewNotebook = PagedPreviewNotebook(
            DocumentRoot.empty(SceneId(documentId), title, PageDescriptor(PageId("$sessionNonce-page-0"), LayerId("$sessionNonce-layer-0"), 595.0, 842.0)), sessionNonce)
    }
}

/** Drawing data only. Checkpoint capture and retirement still use the original pending command. */
class PreviewPendingInk internal constructor(val samples: StrokeSamples, val brush: BrushSpec)

/** Immutable original save input. Recovery does not advance the committed document revision. */
class PagedPreviewSnapshot internal constructor(val root: DocumentRoot, val pending: DocumentCommand.Canvas? = null) : PreviewSaveSnapshot {
    override val retainedByteCharge: Long
    override val encodingWorkByteCharge: Long
    init {
        if (pending != null) PreviewRecoveryCodec.validate(root, pending)
        val baseRetained = PagedPreviewCodec.retainedByteCharge(root)
        retainedByteCharge = baseRetained + (pending?.let { PreviewRecoveryCodec.pendingCharge(it) } ?: 0L)
        encodingWorkByteCharge = baseRetained + PagedPreviewCodec.encodingTextWorkByteCharge(root) +
            (pending?.let { PreviewRecoveryCodec.pendingWorkCharge(it) } ?: 0L)
    }
    override val documentId: String get() = root.id.value
    override val title: String get() = root.title
    override val version: Long get() = root.revision
    override fun encode(): String = if (pending == null) PagedPreviewCodec.encode(root) else PreviewRecoveryCodec.encode(this)
    override fun sameContent(other: PreviewSaveSnapshot): Boolean = other is PagedPreviewSnapshot && pending == other.pending &&
        (root === other.root || documentId == other.documentId && version == other.version && title == other.title &&
            root.pages() == other.root.pages() && root.scene.sameContent(other.root.scene))
    override fun strictlyExtends(other: PreviewSaveSnapshot): Boolean = other is PagedPreviewSnapshot &&
        root === other.root && other.pending == null && pending != null
    companion object {
        @Throws(IllegalArgumentException::class)
        fun fromRoot(root: DocumentRoot): PagedPreviewSnapshot = PagedPreviewSnapshot(root)
    }
}
