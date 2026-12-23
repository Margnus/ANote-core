package dev.notecore.document

import dev.notecore.canvas.prototype.*

/** C0 single-owner reference. Page directory and canonical scene publish together, with one root revision.
 * Receipts are MEMORY_ONLY. Full-map copies / identity tombstones / bounded journal are not production storage.
 */
class MemoryDocumentAuthority @Throws(IllegalArgumentException::class) constructor(initial: DocumentRoot, private val budget: DocumentBudget = DocumentBudget(),
                              private val ownerCheck: () -> Unit = {}) {
    internal companion object {
        const val COMMAND_HEADER_BYTES = 4096L
        const val POINT_BYTES = 28L
        private fun objectCharge(value: SceneObject): Long {
            val payload = when (value) {
                is StrokeObject -> value.samples.size.toLong() * POINT_BYTES
                is ImageSceneObject -> value.payloadCharge
                is TextSceneObject -> value.payload.logicalByteCharge
                else -> throw IllegalArgumentException("Unsupported canonical object")
            }
            return 256L + value.id.value.length * 2L + value.layerId.value.length * 2L + payload
        }
        /** Prepaid capacity for the owner's sole selected-page reference list; no duplicate sample charge.
         * Exact-size page lists fit this all-object upper bound. Logical containers, not measured heap.
         */
        fun projectionCapacityCharge(objects: Int): Long = if (objects <= 0) 0L else 128L + objects * 8L
        private fun liveCharge(root: DocumentRoot): Long {
            var charge = 512L + (root.id.value.length + root.title.length) * 2 + root.pages().sumOf { 192L + it.id.value.length * 2 + it.layerId.value.length * 2 }
            root.scene.forEachSceneObject { charge += objectCharge(it) }
            return charge + projectionCapacityCharge(root.scene.objectCount)
        }
        private fun initialIdentityCharge(root: DocumentRoot): Long {
            var charge = root.pages().sumOf { 48L + it.id.value.length * 2 + 48L + it.layerId.value.length * 2 }
            root.scene.forEachSceneObject { charge += 80L + it.id.value.length * 2L }
            return charge
        }
        /** Same initial-state formulas as the authority, without constructing a mutable owner. */
        fun initialCapacityFailure(root: DocumentRoot, budget: DocumentBudget): DocumentRejection? = when {
            root.pageCount > budget.maxPages -> DocumentRejection.PAGE_CAPACITY
            root.scene.objectCount > budget.maxObjects -> DocumentRejection.OBJECT_CAPACITY
            liveCharge(root) > budget.liveBytes -> DocumentRejection.LIVE_BYTE_CAPACITY
            initialIdentityCharge(root) > budget.identityBytes -> DocumentRejection.IDENTITY_CAPACITY
            else -> null
        }
    }
    private fun objectIdentityCharge(id: ObjectId): Long = 80L + id.value.length * 2L
    private data class JournalEntry(val command: DocumentCommand, val receipt: DocumentReceipt, val charge: Long)
    private data class State(val root: DocumentRoot, val journal: Map<CommandId, JournalEntry>,
                             val pages: Set<PageId>, val layers: Set<LayerId>, val objects: Set<ObjectId>,
                             val epochs: Map<ObjectId, Long>, val undo: List<DocumentDelta> = emptyList(),
                             val redo: List<DocumentDelta> = emptyList(), val evictedHistoryCount: Long = 0)
    private var state: State
    private var editingRetired = false
    init {
        ownerCheck()
        require(initial.title.hasValidUnicode()) { "Invalid Unicode title" }
        require(initial.id.value.hasValidUnicode()) { "Invalid Unicode document identity" }
        require(initial.pages().all { it.id.value.hasValidUnicode() && it.layerId.value.hasValidUnicode() }) { "Invalid Unicode page identity" }
        initial.scene.forEachSceneObject { require(validObjectIdentity(it)) { "Invalid Unicode object identity" } }
        require(initialCapacityFailure(initial, budget) == null)
        // Do not build dense editing identity collections until owner and capacity admission pass.
        // Keep only the original tombstones/epochs, populated without temporary all-scene lists.
        val pages = initial.pages()
        val objects = mutableSetOf<ObjectId>(); val epochs = mutableMapOf<ObjectId, Long>()
        initial.scene.forEachSceneObject { objects.add(it.id); epochs[it.id] = it.objectRevision }
        state = State(initial, emptyMap(), pages.map { it.id }.toSet(), pages.map { it.layerId }.toSet(), objects, epochs)
    }
    /** Allocation probe over the original budgeted tombstones/journal; no secondary identity index.
     * Caller supplies an already validated generated identity. Deleted/undone identities stay reserved.
     */
    internal fun identityWasUsed(value: String): Boolean {
        ownerCheck(); check(!editingRetired) { "Authority editing is retired" }; val current = state
        return PageId(value) in current.pages || LayerId(value) in current.layers ||
            ObjectId(value) in current.objects || CommandId(value) in current.journal
    }
    fun snapshot(): DocumentRoot { ownerCheck(); return state.root }
    /** Original notebook calls only after its retirement/handoff guards. Keep the exact immutable
     * root for readers, but release session-only editing references before another owner is admitted.
     * This is neither a storage/GPU receipt nor a claim that GC has reclaimed physical bytes.
     */
    internal fun retireEditingState() {
        ownerCheck()
        if (editingRetired) return
        val current = state
        state = State(current.root, emptyMap(), emptySet(), emptySet(), emptySet(), emptyMap(),
            evictedHistoryCount = current.evictedHistoryCount)
        editingRetired = true
    }
    fun status(): DocumentAuthorityStatus {
        ownerCheck(); val current = state
        val live = liveCharge(current.root) - if (editingRetired) projectionCapacityCharge(current.root.scene.objectCount) else 0L
        return DocumentAuthorityStatus(live, current.journal.values.sumOf { it.charge }, identityCharge(current),
            current.journal.size, current.root.pageCount, current.root.scene.objectCount,
            current.undo.size, current.redo.size, (current.undo + current.redo).sumOf { it.charge },
            current.undo.lastOrNull()?.operationId, current.redo.lastOrNull()?.operationId, current.evictedHistoryCount)
    }
    /** Existing authority's live-payload gate, not a reservation of history, journal or system heap. */
    internal fun additionalStrokeSampleCapacity(objectId: ObjectId, layerId: LayerId): Int {
        ownerCheck()
        if (editingRetired) return 0
        if (state.root.scene.objectCount >= budget.maxObjects) return 0
        val header = 256L + (objectId.value.length + layerId.value.length) * 2L +
            projectionCapacityCharge(state.root.scene.objectCount + 1) - projectionCapacityCharge(state.root.scene.objectCount)
        val remaining = (budget.liveBytes - liveCharge(state.root) - header).coerceAtLeast(0L)
        return (remaining / POINT_BYTES).coerceAtMost(1_000_000L).toInt()
    }
    internal data class StrokeInputCapacity(val points: Int, val limitingReason: DocumentRejection)
    /** Single-owner planning for one new stroke on the current root; no reservation or mutable fork. */
    internal fun strokeInputCapacity(objectId: ObjectId, pageId: PageId): StrokeInputCapacity {
        ownerCheck(); val current = state; val root = current.root
        fun refused(reason: DocumentRejection) = StrokeInputCapacity(0, reason)
        if (editingRetired) return refused(DocumentRejection.CLOSED)
        if (root.revision == Long.MAX_VALUE) return refused(DocumentRejection.REVISION_EXHAUSTED)
        if (current.journal.size >= budget.journalEntries) return refused(DocumentRejection.JOURNAL_CAPACITY)
        val journal = ((budget.journalBytes - current.journal.values.sumOf { it.charge } - COMMAND_HEADER_BYTES).coerceAtLeast(0L) / POINT_BYTES).coerceAtMost(1_000_000L).toInt()
        if (journal == 0) return refused(DocumentRejection.JOURNAL_CAPACITY)
        val page = root.findPage(pageId) ?: return refused(DocumentRejection.MISSING_PAGE)
        val live = additionalStrokeSampleCapacity(objectId, page.layerId)
        if (live == 0) return refused(DocumentRejection.LIVE_BYTE_CAPACITY)
        if (objectId in current.objects) return refused(DocumentRejection.REUSED_IDENTITY)
        if (objectIdentityCharge(objectId) > budget.identityBytes - identityCharge(current))
            return refused(DocumentRejection.IDENTITY_CAPACITY)
        val fixedHistory = DocumentDelta.projectedStrokeCharge(root, page, objectId, 0)
        val history = ((budget.historyBytes - fixedHistory).coerceAtLeast(0L) / POINT_BYTES).coerceAtMost(1_000_000L).toInt()
        val points = minOf(journal, live, history)
        val reason = when (points) {
            journal -> DocumentRejection.JOURNAL_CAPACITY
            live -> DocumentRejection.LIVE_BYTE_CAPACITY
            else -> DocumentRejection.HISTORY_CAPACITY
        }
        return StrokeInputCapacity(points, reason)
    }
    private fun identityCharge(value: State): Long = value.pages.sumOf { 48L + it.value.length * 2 } +
        value.layers.sumOf { 48L + it.value.length * 2 } + value.objects.sumOf(::objectIdentityCharge)
    private fun commandCharge(command: DocumentCommand): Long = COMMAND_HEADER_BYTES + when (command) {
        is DocumentCommand.Canvas -> when (val action = command.command) {
            is CanvasCommand.AddStroke -> action.samples.size.toLong() * POINT_BYTES
            else -> 0L
        }
        is UpsertTextBox -> command.payload.logicalByteCharge
        is DeleteTextBox -> 0L
        is UpsertImageObject -> 128L + command.original.sha256.length * 2L
        is DeleteImageObject -> 0L
        is OrderObjects -> command.selectionCharge
        is DocumentCommand.CopyPage -> command.objectMappingCount * 768L
        is DocumentCommand.PreparedCanvas -> command.patch.changes().sumOf {
            1024L + (it.before?.samples?.size ?: 0).toLong() * 28 + (it.after?.samples?.size ?: 0).toLong() * 28
        }
        else -> 0L
    }
    private fun reject(reason: DocumentRejection, scene: Rejection? = null) = DocumentCommit.Rejected(reason, scene)

    private fun validObjectIdentity(obj: SceneObject): Boolean =
        obj.id.value.hasValidUnicode() && obj.layerId.value.hasValidUnicode()

    /** Match codec scalar validity without normalizing IDs or publishing an unencodable root.
     * Raw immutable values remain constructible for negative fixtures and other canonical consumers.
     */
    private fun validCommandIdentity(command: DocumentCommand): Boolean {
        if (!command.id.value.hasValidUnicode() || !command.documentId.value.hasValidUnicode()) return false
        return when (command) {
            is OrderObjects -> command.validIds()
            is UpsertTextBox -> command.pageId.value.hasValidUnicode() && command.objectId.value.hasValidUnicode()
            is DeleteTextBox -> command.pageId.value.hasValidUnicode() && command.objectId.value.hasValidUnicode()
            is UpsertImageObject -> command.pageId.value.hasValidUnicode() && command.objectId.value.hasValidUnicode() &&
                command.original.sha256.hasValidUnicode()
            is DeleteImageObject -> command.pageId.value.hasValidUnicode() && command.objectId.value.hasValidUnicode()
            is DocumentCommand.Rename -> true
            is DocumentCommand.Undo -> command.expectedOperationId.value.hasValidUnicode()
            is DocumentCommand.Redo -> command.expectedOperationId.value.hasValidUnicode()
            is DocumentCommand.InsertPage -> command.page.id.value.hasValidUnicode() && command.page.layerId.value.hasValidUnicode() &&
                command.before?.value?.hasValidUnicode() != false
            is DocumentCommand.MovePage -> command.pageId.value.hasValidUnicode() && command.before?.value?.hasValidUnicode() != false
            is DocumentCommand.DeletePage -> command.pageId.value.hasValidUnicode()
            is DocumentCommand.SetPaper -> command.pageId.value.hasValidUnicode()
            is DocumentCommand.CopyPage -> command.source.value.hasValidUnicode() && command.newPageId.value.hasValidUnicode() &&
                command.newLayerId.value.hasValidUnicode() && command.before?.value?.hasValidUnicode() != false &&
                command.bindings().all { (before, after) -> before.value.hasValidUnicode() && after.value.hasValidUnicode() }
            is DocumentCommand.Canvas -> command.pageId.value.hasValidUnicode() && when (val action = command.command) {
                is CanvasCommand.AddStroke -> action.objectId.value.hasValidUnicode() && action.target.layerId.value.hasValidUnicode()
                is CanvasCommand.DeleteStroke -> action.objectId.value.hasValidUnicode()
                is CanvasCommand.TransformStroke -> action.objectId.value.hasValidUnicode()
            }
            is DocumentCommand.PreparedCanvas -> command.pageId.value.hasValidUnicode() && command.patch.changes().all {
                it.before?.let(::validObjectIdentity) != false && it.after?.let(::validObjectIdentity) != false
            }
        }
    }

    fun commit(command: DocumentCommand): DocumentCommit {
        ownerCheck()
        if (editingRetired) return reject(DocumentRejection.CLOSED)
        if (!validCommandIdentity(command)) return reject(DocumentRejection.INVALID_IDENTITY)
        val old = state; val root = old.root
        old.journal[command.id]?.let { return if (it.command == command) DocumentCommit.Accepted(it.receipt) else reject(DocumentRejection.REUSED_OPERATION_ID) }
        if (command is DocumentCommand.Rename && (command.title.length > 120 || !command.title.hasValidUnicode())) return reject(DocumentRejection.INVALID_TITLE)
        if (command.documentId != root.id) return reject(DocumentRejection.WRONG_DOCUMENT)
        if (command.baseRevision != root.revision) return reject(DocumentRejection.STALE_ROOT)
        if (root.revision == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
        val commandBytes = commandCharge(command)
        if (old.journal.size >= budget.journalEntries || commandBytes > budget.journalBytes - old.journal.values.sumOf { it.charge })
            return reject(DocumentRejection.JOURNAL_CAPACITY)
        val nextRevision = root.revision + 1
        val pages = root.pages().toMutableList()
        var title = root.title
        val changes = mutableListOf<ObjectChange>()
        val textChanges = mutableListOf<TextObjectChange>()
        val imageChanges = mutableListOf<ImageObjectChange>()
        var historyDelta: DocumentDelta? = null
        var objectOrder: PageObjectOrder? = null
        var plannedOrder: ObjectOrderPlan? = null
        val undoing = command is DocumentCommand.Undo
        var canvasPatch: ScenePatch? = null
        val affected = linkedSetOf<PageId>()
        val newPages = mutableSetOf<PageId>(); val newLayers = mutableSetOf<LayerId>(); val newObjects = mutableSetOf<ObjectId>()
        fun insertionIndex(before: PageId?): Int = if (before == null) pages.size else pages.indexOfFirst { it.id == before }
        fun addPage(page: PageDescriptor, before: PageId?): DocumentRejection? {
            if (page.id in old.pages || page.layerId in old.layers) return DocumentRejection.REUSED_IDENTITY
            if (pages.size >= budget.maxPages) return DocumentRejection.PAGE_CAPACITY
            val index = insertionIndex(before); if (index < 0) return DocumentRejection.MISSING_PAGE
            pages.add(index, page.copy(contentRevision = nextRevision)); newPages.add(page.id); newLayers.add(page.layerId); affected.add(page.id)
            return null
        }
        when (command) {
            is DocumentCommand.Undo, is DocumentCommand.Redo -> {
                val expected = when (command) {
                    is DocumentCommand.Undo -> command.expectedOperationId
                    is DocumentCommand.Redo -> command.expectedOperationId
                    else -> error("history command")
                }
                val delta = (if (undoing) old.undo else old.redo).lastOrNull() ?: return reject(DocumentRejection.HISTORY_EMPTY)
                if (delta.operationId != expected) return reject(DocumentRejection.HISTORY_TARGET)
                historyDelta = delta
                if (delta.objectOrder?.matches(root, undoing) == false) return reject(DocumentRejection.HISTORY_CONFLICT)
                val expectedOrder = if (undoing) delta.afterOrder else delta.beforeOrder
                val targetOrder = if (undoing) delta.beforeOrder else delta.afterOrder
                val expectedTitle = if (undoing) delta.afterTitle else delta.beforeTitle
                if (root.pages().map { it.id } != expectedOrder || root.title != expectedTitle) return reject(DocumentRejection.HISTORY_CONFLICT)
                title = if (undoing) delta.beforeTitle else delta.afterTitle
                val restoredPages = pages.associateBy { it.id }.toMutableMap()
                for (change in delta.pages) {
                    val expectedPage = if (undoing) change.after else change.before
                    val targetPage = if (undoing) change.before else change.after
                    if (!samePageContent(root.findPage(change.id), expectedPage)) return reject(DocumentRejection.HISTORY_CONFLICT)
                    if (targetPage == null) restoredPages.remove(change.id)
                    else restoredPages[change.id] = targetPage.copy(contentRevision = nextRevision)
                }
                pages.clear()
                for (id in targetOrder) pages.add(restoredPages[id] ?: return reject(DocumentRejection.HISTORY_CONFLICT))
                for (change in delta.objects) {
                    val expectedObject = if (undoing) change.after else change.before
                    val targetObject = if (undoing) change.before else change.after
                    val id = (change.before ?: change.after!!).id
                    val current = root.scene.findObject(id) as? StrokeObject
                    if (!sameObjectContent(current, expectedObject)) return reject(DocumentRejection.HISTORY_CONFLICT)
                    val epoch = old.epochs[id] ?: return reject(DocumentRejection.HISTORY_CONFLICT)
                    if (epoch == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
                    changes.add(ObjectChange(current, targetObject?.copy(objectRevision = epoch + 1)))
                }
                for (change in delta.textObjects) {
                    val expectedObject = if (undoing) change.after else change.before
                    val targetObject = if (undoing) change.before else change.after
                    val id = (change.before ?: change.after!!).id
                    val current = root.scene.findObject(id) as? TextSceneObject
                    if (!sameTextContent(current, expectedObject)) return reject(DocumentRejection.HISTORY_CONFLICT)
                    val epoch = old.epochs[id] ?: return reject(DocumentRejection.HISTORY_CONFLICT)
                    if (epoch == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
                    textChanges.add(TextObjectChange(current, targetObject?.copy(objectRevision = epoch + 1)))
                }
                for (change in delta.imageObjects) {
                    val expectedObject = if (undoing) change.after else change.before
                    val targetObject = if (undoing) change.before else change.after
                    val id = (change.before ?: change.after!!).id
                    val current = root.scene.findObject(id) as? ImageSceneObject
                    if (!sameImageContent(current, expectedObject)) return reject(DocumentRejection.HISTORY_CONFLICT)
                    val epoch = old.epochs[id] ?: return reject(DocumentRejection.HISTORY_CONFLICT)
                    if (epoch == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
                    imageChanges.add(ImageObjectChange(current, targetObject?.copy(objectRevision = epoch + 1)))
                }
                affected.addAll(delta.affected)
            }
            is UpsertImageObject -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                if (command.transform.inverseOrNull() == null) return reject(DocumentRejection.SCENE_REJECTED, Rejection.INVALID_GEOMETRY)
                val expectedRev = command.expectedObjectRevision
                if (expectedRev == null) {
                    if (command.objectId in old.objects) return reject(DocumentRejection.REUSED_IDENTITY)
                    val created = ImageSceneObject.fromVerifiedReference(command.objectId, page.layerId, 1L, command.original, command.transform)
                    imageChanges.add(ImageObjectChange(null, created))
                    newObjects.add(command.objectId)
                } else {
                    val existing = root.scene.findObject(command.objectId) as? ImageSceneObject
                        ?: return reject(DocumentRejection.SCENE_REJECTED, Rejection.MISSING_OBJECT)
                    if (existing.layerId != page.layerId) return reject(DocumentRejection.WRONG_LAYER)
                    if (existing.objectRevision != expectedRev) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
                    if (existing.objectRevision == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
                    val updated = existing.copy(
                        original = command.original,
                        transform = command.transform,
                        objectRevision = existing.objectRevision + 1L
                    )
                    if (sameImageContent(existing, updated)) return reject(DocumentRejection.NO_CHANGE)
                    imageChanges.add(ImageObjectChange(existing, updated))
                }
                pages[pages.indexOf(page)] = page.copy(contentRevision = nextRevision)
                affected.add(page.id)
            }
            is DeleteImageObject -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                val existing = root.scene.findObject(command.objectId) as? ImageSceneObject
                    ?: return reject(DocumentRejection.SCENE_REJECTED, Rejection.MISSING_OBJECT)
                if (existing.layerId != page.layerId) return reject(DocumentRejection.WRONG_LAYER)
                if (existing.objectRevision != command.expectedObjectRevision) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
                imageChanges.add(ImageObjectChange(existing, null))
                pages[pages.indexOf(page)] = page.copy(contentRevision = nextRevision)
                affected.add(page.id)
            }
            is UpsertTextBox -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                if (command.transform.inverseOrNull() == null) return reject(DocumentRejection.SCENE_REJECTED, Rejection.INVALID_GEOMETRY)
                val expectedRev = command.expectedObjectRevision
                if (expectedRev == null) {
                    if (command.objectId in old.objects) return reject(DocumentRejection.REUSED_IDENTITY)
                    val created = TextSceneObject(command.objectId, page.layerId, command.payload, command.transform, 1L)
                    textChanges.add(TextObjectChange(null, created))
                    newObjects.add(command.objectId)
                } else {
                    val existing = root.scene.findObject(command.objectId) as? TextSceneObject
                        ?: return reject(DocumentRejection.SCENE_REJECTED, Rejection.MISSING_OBJECT)
                    if (existing.layerId != page.layerId) return reject(DocumentRejection.WRONG_LAYER)
                    if (existing.objectRevision != expectedRev) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
                    if (existing.objectRevision == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
                    val updated = existing.copy(
                        payload = command.payload,
                        transform = command.transform,
                        objectRevision = existing.objectRevision + 1L
                    )
                    if (sameTextContent(existing, updated)) return reject(DocumentRejection.NO_CHANGE)
                    textChanges.add(TextObjectChange(existing, updated))
                }
                pages[pages.indexOf(page)] = page.copy(contentRevision = nextRevision)
                affected.add(page.id)
            }
            is DeleteTextBox -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                val existing = root.scene.findObject(command.objectId) as? TextSceneObject
                    ?: return reject(DocumentRejection.SCENE_REJECTED, Rejection.MISSING_OBJECT)
                if (existing.layerId != page.layerId) return reject(DocumentRejection.WRONG_LAYER)
                if (existing.objectRevision != command.expectedObjectRevision) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
                textChanges.add(TextObjectChange(existing, null))
                pages[pages.indexOf(page)] = page.copy(contentRevision = nextRevision)
                affected.add(page.id)
            }
            is OrderObjects -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                // Admit retained history and bounded temporary identity containers before planning.
                val afterPages = pages.map { if (it.id == page.id) it.copy(contentRevision = nextRevision) else it }
                val projected = DocumentDelta.projectedCharge(root, title, afterPages, emptyList(), setOf(page.id)) +
                    PageObjectOrder.projectedCharge(root, page)
                if (projected > budget.historyBytes) return reject(DocumentRejection.HISTORY_CAPACITY)
                val scratch = 512L + root.scene.objectCount * 256L + command.selectionCharge * 4L
                if (scratch > budget.inputBytes) return reject(DocumentRejection.LIVE_BYTE_CAPACITY)
                val result = ObjectOrderRules.plan(root, root.id, root.revision, page.id,
                    command.selectedIds(), command.direction, budget.maxObjects)
                val plan = result.plan ?: return reject(when (result.failure) {
                    ObjectOrderFailure.NO_CHANGE -> DocumentRejection.NO_CHANGE
                    ObjectOrderFailure.WRONG_PAGE -> DocumentRejection.WRONG_LAYER
                    ObjectOrderFailure.CAPACITY -> DocumentRejection.OBJECT_CAPACITY
                    else -> DocumentRejection.INVALID_IDENTITY
                })
                plannedOrder = plan
                val before = buildList {
                    root.scene.forEachSceneObject { if (it.layerId == page.layerId) add(it.id) }
                }
                val after = plan.objectIds().filter { root.scene.findObject(it)!!.layerId == page.layerId }
                objectOrder = PageObjectOrder(page.id, before, after)
                pages[pages.indexOf(page)] = page.copy(contentRevision = nextRevision)
                affected.add(page.id)
            }
            is DocumentCommand.Rename -> {
                title = command.title.trim().take(120).ifBlank { "未命名笔记" }
                if (title == root.title) return reject(DocumentRejection.NO_CHANGE)
            }
            is DocumentCommand.InsertPage -> {
                if (command.page.contentRevision != 0L) return reject(DocumentRejection.INVALID_PAGE)
                addPage(command.page, command.before)?.let { return reject(it) }
            }
            is DocumentCommand.MovePage -> {
                val index = pages.indexOfFirst { it.id == command.pageId }; if (index < 0) return reject(DocumentRejection.MISSING_PAGE)
                if (command.before == command.pageId) return reject(DocumentRejection.NO_CHANGE)
                if (command.before != null && pages.none { it.id == command.before }) return reject(DocumentRejection.MISSING_PAGE)
                val moved = pages.removeAt(index); pages.add(insertionIndex(command.before), moved)
                if (pages == root.pages()) return reject(DocumentRejection.NO_CHANGE)
                affected.add(command.pageId) // Membership order changed, page content revision did not.
            }
            is DocumentCommand.DeletePage -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                root.scene.forEachSceneObject { obj ->
                    if (obj.layerId == page.layerId) {
                        when (obj) {
                            is StrokeObject -> changes.add(ObjectChange(obj, null))
                            is TextSceneObject -> textChanges.add(TextObjectChange(obj, null))
                            is ImageSceneObject -> imageChanges.add(ImageObjectChange(obj, null))
                            else -> Unit
                        }
                    }
                }
                if (pages.size == 1) {
                    if (changes.isEmpty() && textChanges.isEmpty() && imageChanges.isEmpty() && page.paper == PaperKind.BLANK) {
                        return reject(DocumentRejection.NO_CHANGE)
                    }
                    pages[0] = page.copy(paper = PaperKind.BLANK, contentRevision = nextRevision)
                } else pages.removeAll { it.id == page.id }
                affected.add(page.id)
            }
            is DocumentCommand.SetPaper -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                val replacement = try { page.copy(width = command.width, height = command.height, paper = command.paper, contentRevision = nextRevision) }
                    catch (_: IllegalArgumentException) { return reject(DocumentRejection.INVALID_PAGE) }
                if (page.width == replacement.width && page.height == replacement.height && page.paper == replacement.paper) return reject(DocumentRejection.NO_CHANGE)
                pages[pages.indexOf(page)] = replacement; affected.add(page.id)
            }
            is DocumentCommand.CopyPage -> {
                val source = root.findPage(command.source) ?: return reject(DocumentRejection.MISSING_PAGE)
                if (source.contentRevision != command.expectedPageRevision) return reject(DocumentRejection.STALE_PAGE)
                if (root.hasNonStrokeObjects(source.layerId)) return reject(DocumentRejection.INVALID_PAGE)
                val objects = root.pageStrokes(source.layerId); val mapping = command.bindings()
                if (mapping.keys != objects.map { it.id }.toSet() || mapping.values.toSet().size != mapping.size) return reject(DocumentRejection.COPY_MAPPING)
                if (mapping.values.any { it in old.objects }) return reject(DocumentRejection.REUSED_IDENTITY)
                if (objects.size > budget.maxObjects - root.scene.objectCount) return reject(DocumentRejection.OBJECT_CAPACITY)
                // Reject projected payload before constructing copied object headers or scene maps.
                val extra = objects.sumOf { 256L + mapping.getValue(it.id).value.length * 2 + command.newLayerId.value.length * 2 + it.samples.size.toLong() * 28 } +
                    projectionCapacityCharge(root.scene.objectCount + objects.size) - projectionCapacityCharge(root.scene.objectCount)
                if (extra > budget.liveBytes - liveCharge(root)) return reject(DocumentRejection.LIVE_BYTE_CAPACITY)
                addPage(source.copy(id = command.newPageId, layerId = command.newLayerId, contentRevision = 0), command.before)?.let { return reject(it) }
                for (obj in objects) {
                    val copy = obj.copy(id = mapping.getValue(obj.id), layerId = command.newLayerId, objectRevision = 1)
                    changes.add(ObjectChange(null, copy)); newObjects.add(copy.id)
                }
            }
            is DocumentCommand.PreparedCanvas -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                val proposed = command.patch.changes()
                if (proposed.isEmpty()) return reject(DocumentRejection.NO_CHANGE)
                for (change in proposed) {
                    if (change.before?.let { it.layerId != page.layerId } == true || change.after?.let { it.layerId != page.layerId } == true)
                        return reject(DocumentRejection.WRONG_LAYER)
                    val after = change.after
                    if (change.before == null && after != null) {
                        if (after.id in old.objects) return reject(DocumentRejection.REUSED_IDENTITY)
                        if (after.objectRevision != 1L) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
                        newObjects.add(after.id)
                    }
                }
                changes.addAll(proposed); canvasPatch = command.patch
                pages[pages.indexOf(page)] = page.copy(contentRevision = nextRevision); affected.add(page.id)
            }
            is DocumentCommand.Canvas -> {
                val page = root.findPage(command.pageId) ?: return reject(DocumentRejection.MISSING_PAGE)
                when (val action = command.command) {
                    is CanvasCommand.AddStroke -> {
                        if (action.target.layerId != page.layerId) return reject(DocumentRejection.WRONG_LAYER)
                        if (action.objectId in old.objects) return reject(DocumentRejection.REUSED_IDENTITY)
                        if (root.scene.objectCount >= budget.maxObjects) return reject(DocumentRejection.OBJECT_CAPACITY)
                        val extra = 256L + action.objectId.value.length * 2 + action.target.layerId.value.length * 2 + action.samples.size.toLong() * 28 +
                            projectionCapacityCharge(root.scene.objectCount + 1) - projectionCapacityCharge(root.scene.objectCount)
                        if (extra > budget.liveBytes - liveCharge(root)) return reject(DocumentRejection.LIVE_BYTE_CAPACITY)
                        newObjects.add(action.objectId)
                    }
                    is CanvasCommand.DeleteStroke -> if (root.scene.findObject(action.objectId)?.let { it.layerId != page.layerId } == true) return reject(DocumentRejection.WRONG_LAYER)
                    is CanvasCommand.TransformStroke -> if (root.scene.findObject(action.objectId)?.let { it.layerId != page.layerId } == true) return reject(DocumentRejection.WRONG_LAYER)
                }
                val prepared = SceneReducer.prepare(root.scene, command.command)
                if (prepared is PrepareResult.Rejected) return reject(DocumentRejection.SCENE_REJECTED, prepared.reason)
                canvasPatch = (prepared as PrepareResult.Prepared).patch
                changes.addAll(canvasPatch.changes())
                pages[pages.indexOf(page)] = page.copy(contentRevision = nextRevision); affected.add(page.id)
            }
        }
        // Validate all budgets / identity tombstones before allocating the next canonical scene map.
        val prospectiveObjects = root.scene.objectCount +
            changes.count { it.before == null } - changes.count { it.after == null } +
            textChanges.count { it.before == null } - textChanges.count { it.after == null } +
            imageChanges.count { it.before == null } - imageChanges.count { it.after == null }
        if (prospectiveObjects > budget.maxObjects) return reject(DocumentRejection.OBJECT_CAPACITY)
        val prospectiveLive = liveCharge(root) + (title.length - root.title.length) * 2 +
            changes.sumOf { (it.after?.let(::objectCharge) ?: 0L) - (it.before?.let(::objectCharge) ?: 0L) } +
            textChanges.sumOf { (it.after?.let(::objectCharge) ?: 0L) - (it.before?.let(::objectCharge) ?: 0L) } +
            imageChanges.sumOf { (it.after?.let(::objectCharge) ?: 0L) - (it.before?.let(::objectCharge) ?: 0L) } +
            pages.sumOf { 192L + it.id.value.length * 2 + it.layerId.value.length * 2 } - root.pages().sumOf { 192L + it.id.value.length * 2 + it.layerId.value.length * 2 } +
            projectionCapacityCharge(prospectiveObjects) - projectionCapacityCharge(root.scene.objectCount)
        if (prospectiveLive > budget.liveBytes) return reject(DocumentRejection.LIVE_BYTE_CAPACITY)
        if (pages.size > budget.maxPages) return reject(DocumentRejection.PAGE_CAPACITY)
        val epochs = if (changes.isEmpty() && textChanges.isEmpty() && imageChanges.isEmpty()) null else old.epochs.toMutableMap()
        for (change in changes) {
            val id = (change.before ?: change.after!!).id
            val previous = old.epochs[id] ?: 0L
            if (previous == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
            val next = change.after?.objectRevision ?: (previous + 1)
            if (next <= previous) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
            epochs!![id] = next
        }
        for (change in textChanges) {
            val id = (change.before ?: change.after!!).id
            val previous = old.epochs[id] ?: 0L
            if (previous == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
            val next = change.after?.objectRevision ?: (previous + 1)
            if (next <= previous) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
            epochs!![id] = next
        }
        for (change in imageChanges) {
            val id = (change.before ?: change.after!!).id
            val previous = old.epochs[id] ?: 0L
            if (previous == Long.MAX_VALUE) return reject(DocumentRejection.REVISION_EXHAUSTED)
            val next = change.after?.objectRevision ?: (previous + 1)
            if (next <= previous) return reject(DocumentRejection.SCENE_REJECTED, Rejection.STALE_OBJECT)
            epochs!![id] = next
        }
        val nextIds = old.copy(pages = if (newPages.isEmpty()) old.pages else old.pages + newPages,
            layers = if (newLayers.isEmpty()) old.layers else old.layers + newLayers,
            objects = if (newObjects.isEmpty()) old.objects else old.objects + newObjects, epochs = epochs?.toMap() ?: old.epochs)
        if (identityCharge(nextIds) > budget.identityBytes) return reject(DocumentRejection.IDENTITY_CAPACITY)
        val patch = canvasPatch ?: when (val prepared = SceneReducer.prepareChanges(root.scene, command.id, changes)) {
            is PrepareResult.Rejected -> return reject(DocumentRejection.SCENE_REJECTED, prepared.reason)
            is PrepareResult.Prepared -> prepared.patch
        }
        // Original commands have passed canonical preparation above. Reject oversized history before
        // copying the complete scene map. External prepared patches keep their existing CAS-first check.
        if (historyDelta == null && command !is DocumentCommand.PreparedCanvas &&
            DocumentDelta.projectedCharge(root, title, pages, changes, affected, textChanges, imageChanges) + (objectOrder?.charge ?: 0L) > budget.historyBytes)
            return reject(DocumentRejection.HISTORY_CAPACITY)
        val application = SceneReducer.apply(root.scene, patch)
        if (application is SceneApplication.Rejected) return reject(DocumentRejection.SCENE_REJECTED, application.reason)
        var scene = (application as SceneApplication.Applied).snapshot
        if (textChanges.isNotEmpty() || imageChanges.isNotEmpty()) {
            val items = scene.sceneObjects().toMutableList()
            for (change in textChanges) {
                val before = change.before
                val after = change.after
                when {
                    before == null && after != null -> items.add(after)
                    before != null && after == null -> items.removeAll { it.id == before.id }
                    before != null && after != null -> {
                        val idx = items.indexOfFirst { it.id == before.id }
                        if (idx < 0) return reject(DocumentRejection.SCENE_REJECTED, Rejection.MISSING_OBJECT)
                        items[idx] = after
                    }
                }
            }
            for (change in imageChanges) {
                val before = change.before
                val after = change.after
                when {
                    before == null && after != null -> items.add(after)
                    before != null && after == null -> items.removeAll { it.id == before.id }
                    before != null && after != null -> {
                        val idx = items.indexOfFirst { it.id == before.id }
                        if (idx < 0) return reject(DocumentRejection.SCENE_REJECTED, Rejection.MISSING_OBJECT)
                        items[idx] = after
                    }
                }
            }
            scene = SceneSnapshot.restoredObjects(scene.id, scene.revision, items)
        }
        plannedOrder?.let { scene = SceneSnapshot.reordered(scene, it.objectIds()) }
        historyDelta?.let { delta ->
            delta.objectOrder?.let { scene = it.apply(scene, root.findPage(it.pageId)!!.layerId, undoing) }
            val positions = if (undoing) delta.beforePositions else delta.afterPositions
            // Only newly restored members need placement; transforms keep their existing draw order.
            val restored = (changes.filter { it.before == null }.map { it.after!!.id } +
                textChanges.filter { it.before == null }.map { it.after!!.id } +
                imageChanges.filter { it.before == null }.map { it.after!!.id }).toSet()
            if (restored.isNotEmpty()) {
                val order = scene.sceneObjects().map { it.id }.filter { it !in restored }.toMutableList()
                for ((id, position) in positions.filterKeys { it in restored }.entries.sortedBy { it.value }) {
                    order.add(position.coerceIn(0, order.size), id)
                }
                scene = SceneSnapshot.reordered(scene, order)
            }
        }
        val nextRoot = DocumentRoot.compose(title, scene, pages)
        val nextUndo: List<DocumentDelta>
        val nextRedo: List<DocumentDelta>
        var evicted = old.evictedHistoryCount
        val traversal = historyDelta
        if (traversal != null) {
            nextUndo = if (undoing) old.undo.dropLast(1) else old.undo + traversal
            nextRedo = if (undoing) old.redo + traversal else old.redo.dropLast(1)
        } else {
            val delta = DocumentDelta(command.id, root, nextRoot, changes, affected, objectOrder, textChanges, imageChanges)
            if (delta.charge > budget.historyBytes) return reject(DocumentRejection.HISTORY_CAPACITY)
            val retained = old.undo.toMutableList()
            var retainedBytes = retained.sumOf { it.charge }
            while (retained.size >= budget.historyEntries || delta.charge > budget.historyBytes - retainedBytes) {
                retainedBytes -= retained.removeAt(0).charge
                evicted++
            }
            nextUndo = retained + delta
            nextRedo = emptyList() // A failed edit never reaches this publication; its redo branch survives.
        }
        val receipt = DocumentReceipt(command.id, nextRevision, affected)
        val nextJournal = old.journal + (command.id to JournalEntry(command, receipt, commandBytes))
        state = nextIds.copy(root = nextRoot, journal = nextJournal, undo = nextUndo, redo = nextRedo,
            evictedHistoryCount = evicted) // Only publication point; never partially mutates metadata/scene/history.
        return DocumentCommit.Accepted(receipt)
    }
}
