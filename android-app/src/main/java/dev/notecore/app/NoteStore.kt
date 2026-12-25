package dev.notecore.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.notecore.app.storage.UnifiedPreviewDatabase
import dev.notecore.canvas.preview.*
import dev.notecore.canvas.prototype.*
import dev.notecore.document.*
import dev.notecore.storage.DocumentMetadataMutationResult
import dev.notecore.storage.FolderFilter
import dev.notecore.storage.FolderMutationResult
import dev.notecore.storage.FolderRowSummary
import dev.notecore.storage.FolderTreeTrashResult
import dev.notecore.storage.LibraryDocumentSort
import dev.notecore.storage.LibraryOrgFailure
import dev.notecore.storage.ReadingPositionReadResult
import dev.notecore.storage.ReadingPositionWriteOutcome
import dev.notecore.storage.TrashPurgeFailure
import dev.notecore.storage.TrashPurgeResult
import dev.notecore.storage.TrashPurgeSnapshot
import dev.notecore.storage.TrashedFolderGroupSummary
import java.util.UUID
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ExportPickerDisposition { READY, BUSY, CAPACITY, IDENTITY_EXHAUSTED, OWNER_CLOSED, PENDING_RECOVERY }
internal data class ExportPickerAdmission(val disposition: ExportPickerDisposition, val requestCode: Int? = null)
internal enum class ImportPickerDisposition { READY, BUSY, IDENTITY_EXHAUSTED, OWNER_CLOSED }
internal data class ImportPickerAdmission(val disposition: ImportPickerDisposition, val requestCode: Int? = null)
internal enum class StoreOwnerPhase { ACTIVE, RETIRING, RETIRED }
internal enum class StoreRetirementRequest { STARTED, ALREADY_RETIRING, RETIRED, INPUT_PENDING, TRANSFER_PENDING, WORK_PENDING, SAVE_REJECTED }
internal data class StoreRetirementStatus(val phase: StoreOwnerPhase, val pendingWrites: Int,
    val retryRequired: Int, val renderBytes: Long, val workerStopped: Boolean)
internal enum class EditorDeparture { DETACHED, DOCUMENT_CLOSED, RETRY_REQUIRED, STALE }
/** Advisory, read-only, synchronous owner notification. Never a save/content receiver. */
internal fun interface EditorObserver { fun changed() }
internal enum class EditorSavePhase { UNSAVED, SAVING, RETRY_REQUIRED, OUTCOME_UNKNOWN, BACKEND_UNAVAILABLE, WORK_CAPACITY, SAVED, RECOVERY_SAVED, CLOSED }
/** Derived from the original preview file ACK/ledger; never a production DURABLE receipt. */
internal data class EditorPresentation(val documentId: String, val revision: Long, val savedRevision: Long?,
    val pageId: String, val strokeCount: Int, val activeInput: Boolean, val phase: EditorSavePhase)
internal data class EditorAdoption(val notebook: PagedPreviewNotebook?, val failure: PreviewOpenFailure? = null)

data class OpenedDocument(val root: DocumentRoot, val persisted: Boolean, val recovery: PagedPreviewSnapshot = PagedPreviewSnapshot.fromRoot(root))

private sealed interface CatalogReadOutcome {
    data class Complete(val rows: List<NoteSummary>) : CatalogReadOutcome
    data object Capacity : CatalogReadOutcome
}

data class NoteSummary(val id: String, val title: String, val modified: Long,
                       val deletedAt: Long? = null, val hasPrevious: Boolean = false,
                       val unsavedRecovery: Boolean = false, val revision: Long? = null,
                       val folderId: String? = null, val favorite: Boolean = false)
internal data class NoteLibraryFilter(
    val scope: NoteListScope = NoteListScope.ACTIVE,
    val query: String = "",
    val folderFilter: FolderFilter = FolderFilter.Any,
    val favoritesOnly: Boolean = false,
    val sort: LibraryDocumentSort = LibraryDocumentSort.UPDATED_DESC,
)

internal enum class ReadingPositionStatus { UNLOADED, LOADING, READY, CORRUPT }

internal fun sameReadingPositionCoordinates(first: String, second: String): Boolean {
    val a = first.split('|', limit = 10)
    val b = second.split('|', limit = 10)
    if (a.size != 9 || b.size != 9 || a[0] != "NCRP1" || b[0] != "NCRP1") return false
    return a.subList(2, 8) == b.subList(2, 8)
}

private data class DeferredReadingPositionTarget(
    val pageId: String,
    val layerId: String,
    val pageWidth: Double,
    val pageHeight: Double,
    val viewWidth: Double,
    val viewHeight: Double,
    val centerX: Double,
    val centerY: Double,
    val zoom: Double,
) {
    fun encodeWithPrevious(space: String, documentId: String, previous: String?): String? {
        if (viewWidth !in 1.0..1e7 || viewHeight !in 1.0..1e7) return null
        if (pageWidth !in 1.0..14400.0 || pageHeight !in 1.0..14400.0) return null
        if (!centerX.isFinite() || !centerY.isFinite() || !zoom.isFinite()) return null
        val page = PageDescriptor(PageId(pageId), LayerId(layerId), pageWidth, pageHeight)
        val tempRoot = DocumentRoot.compose("tmp", SceneSnapshot.empty(SceneId(documentId)), listOf(page))
        val tempNote = PagedPreviewNotebook(tempRoot, "position-deferred")
        val tempViewport = PreviewViewport().apply {
            configurePage(pageWidth, pageHeight)
            resize(viewWidth, viewHeight)
            reset()
            val x = viewWidth / 2.0
            val y = viewHeight / 2.0
            gesture(x, y, x, y, zoom)
            val saved = toView(centerX.coerceIn(0.0, pageWidth), centerY.coerceIn(0.0, pageHeight))
            gesture(saved.x, saved.y, x, y, 1.0)
        }
        return PreviewReadingPosition.capture(space, tempNote, tempViewport, previous)
    }

    companion object {
        fun captureFrom(note: PagedPreviewNotebook, viewport: PreviewViewport): DeferredReadingPositionTarget? {
            if (note.hasActiveStroke || note.hasPendingStroke) return null
            if (viewport.width !in 1.0..1e7 || viewport.height !in 1.0..1e7 || viewport.scale <= 0.0) return null
            val page = note.currentPage
            if (viewport.pageWidth != page.width || viewport.pageHeight != page.height) return null
            val center = viewport.toScene(viewport.width / 2.0, viewport.height / 2.0)
            if (!center.x.isFinite() || !center.y.isFinite() || !viewport.zoom.isFinite()) return null
            return DeferredReadingPositionTarget(
                pageId = page.id.value,
                layerId = page.layerId.value,
                pageWidth = page.width,
                pageHeight = page.height,
                viewWidth = viewport.width,
                viewHeight = viewport.height,
                centerX = center.x,
                centerY = center.y,
                zoom = viewport.zoom,
            )
        }
    }
}

private class ReadingPositionSlot(
    var status: ReadingPositionStatus = ReadingPositionStatus.UNLOADED,
    var confirmedRecord: String? = null,
    var inFlightWrite: String? = null,
    var lastAttemptedRecord: String? = null,
    var dirtyAfterInFlight: Boolean = false,
    var pendingRestoreRecord: String? = null,
    var restoreSettled: Boolean = false,
    var needsReload: Boolean = false,
    var pendingRetry: Boolean = false,
    var deferredTarget: DeferredReadingPositionTarget? = null,
)

private class ReadingPositionBinding(
    val identity: String,
    val documentId: String,
    val noteRef: java.lang.ref.WeakReference<PagedPreviewNotebook>,
    val viewportRef: java.lang.ref.WeakReference<PreviewViewport>,
    val onLoaded: (() -> Unit)?,
)

/** App lifetime storage owner is the main thread. Only immutable captures / exclusive read results cross IO. */
@OptIn(ExperimentalAndroidInkFrame::class)
class NoteStore private constructor(context: Context, private val directory: File = File(context.filesDir, "preview-notes"),
    private val beforeInkCompute: () -> Unit = {}, private val afterInkNativeClose: () -> Unit = {},
    private val afterInkBufferSubmitted: () -> Unit = {}, private val maySettleInkRelease: () -> Boolean = { true },
    private val exportPickerByteLimit: Long = 8L * 1024 * 1024, private val beforeOpenRead: () -> Unit = {},
    private val beforeCatalogRead: () -> Unit = {},
    private val catalogResultByteLimit: Long = PreviewCatalogBudget.resultByteLimit,
    observeWriteBoundary: ((PreviewWriteBoundary) -> Unit)? = null,
    private val documentBudget: DocumentBudget? = null,
    private val useSqlite: Boolean = false,
    private val useUnifiedSqlite: Boolean = false,
    observeReadingPositionWrite: ((ReadingPositionWriteBoundary) -> Unit)? = null) {
    init {
        // The fixed main wake route requires this owner before allocating a worker or ledger.
        check(Looper.myLooper() == Looper.getMainLooper()) { "Android Store requires the main owner thread" }
        require(exportPickerByteLimit >= 0) { "Export picker byte limit must be nonnegative" }
        require(catalogResultByteLimit >= 0) { "Catalog result byte limit must be nonnegative" }
    }
    private val sqliteEnabled: Boolean get() = useSqlite || useUnifiedSqlite
    private val io = PreviewFileIO(directory, context.applicationContext.contentResolver, beforeOpenRead, observeWriteBoundary,
        sqlite = if (useSqlite && !useUnifiedSqlite) AlphaNoteDatabase(File(directory, "alpha-library.sqlite")) else null,
        unifiedSqlite = if (useUnifiedSqlite) UnifiedPreviewDatabase(directory) else null,
        observeReadingPositionWrite = observeReadingPositionWrite)
    private val positionSlots = mutableMapOf<String, ReadingPositionSlot>()
    private var positionBinding: ReadingPositionBinding? = null
    internal val readingPositionEnabled: Boolean get() = useUnifiedSqlite
    internal val libraryOrganizationEnabled: Boolean get() = useUnifiedSqlite
    private val outcomeUnknownIds = mutableSetOf<String>()
    private val main = Handler(Looper.getMainLooper())
    private val wakePending = AtomicBoolean()
    private val executor = BoundedOwnerExecutor(16, STORAGE_WORK_BYTES, "NoteCore-preview-storage", ::requestPump)
    private val ledger = PreviewSaveLedger(ownerCheck = executor::checkOwnerThread)
    private val saveTaskTooLarge = context.getString(R.string.save_task_too_large)
    private data class SaveCallback(val snapshot: PagedPreviewSnapshot, val receive: (Long, String?) -> Unit)
    private val saveCallbacks = mutableMapOf<String, SaveCallback>()
    private val catalogSnapshots = java.util.EnumMap<NoteListScope, List<NoteSummary>>(NoteListScope::class.java)
    private var lastFilteredActiveKey: Pair<FolderFilter, Boolean>? = null
    private var lastFilteredActiveRows: List<NoteSummary> = emptyList()
    private fun sanitizeUnsaved(rows: List<NoteSummary>, scope: NoteListScope): List<NoteSummary> {
        val pendingIds = if (scope == NoteListScope.ACTIVE) {
            ledger.states().mapTo(mutableSetOf()) { it.snapshot.documentId }
        } else emptySet()
        // Ledger removal happens only after the latest snapshot is durably saved. Keep the old
        // row during a failed refresh, but remove its obsolete unsaved marker.
        return rows.map { row ->
            if (row.unsavedRecovery && row.id !in pendingIds) row.copy(unsavedRecovery = false) else row
        }
    }
    private fun retainedCatalog(scope: NoteListScope): List<NoteSummary> =
        sanitizeUnsaved(catalogSnapshots[scope].orEmpty(), scope)
    private fun fallbackCatalog(filter: NoteLibraryFilter): List<NoteSummary> {
        if (filter.scope == NoteListScope.ACTIVE &&
            (filter.folderFilter != FolderFilter.Any || filter.favoritesOnly)
        ) {
            val key = filter.folderFilter to filter.favoritesOnly
            if (lastFilteredActiveKey == key) {
                return sanitizeUnsaved(lastFilteredActiveRows, NoteListScope.ACTIVE)
            }
        }
        return retainedCatalog(filter.scope)
    }
    internal val catalogRetainedByteCharge: Long get() {
        executor.checkOwnerThread()
        val active = retainedCatalog(NoteListScope.ACTIVE)
        return PreviewCatalogBudget.resultByteCharge(active.size,
            active.sumOf { it.id.length.toLong() + it.title.length })
    }
    private var activeNotebook: PagedPreviewNotebook? = null
    @OptIn(ExperimentalAndroidInkFrame::class)
    private var mixedMemoryRaster: AndroidMixedInkRaster? = null
    // Main-owner presentation identities only. Never retain an Activity or another content authority.
    private val editors = mutableMapOf<String, java.lang.ref.WeakReference<EditorObserver>?>()
    private var notifyingEditors = false
    internal val editorCount: Int get() { executor.checkOwnerThread(); return editors.size }
    private var ownerRetiring = false
    private var ownerRetired = false
    private var ownerStopRequested = false
    private var requestsInFlight = 0
    private var retirementObserver: ((StoreRetirementStatus) -> Unit)? = null
    internal fun ownerRetirementStatus(): StoreRetirementStatus {
        executor.checkOwnerThread()
        val states = ledger.states()
        return StoreRetirementStatus(if (ownerRetired) StoreOwnerPhase.RETIRED else if (ownerRetiring) StoreOwnerPhase.RETIRING else StoreOwnerPhase.ACTIVE,
            states.size, states.count { it.retryRequired }, inkChargedBytes, executor.status().workerStopped)
    }
    internal fun beginOwnerRetirement(onRetired: ((StoreRetirementStatus) -> Unit)? = null): StoreRetirementRequest {
        executor.checkOwnerThread()
        if (ownerRetired) return StoreRetirementRequest.RETIRED
        if (ownerRetiring) return StoreRetirementRequest.ALREADY_RETIRING
        if (editors.isNotEmpty()) return StoreRetirementRequest.WORK_PENDING
        if (activeNotebook?.let { it.hasActiveStroke || it.hasPendingStroke } == true) return StoreRetirementRequest.INPUT_PENDING
        if (pendingExport != null || pendingImport != null) return StoreRetirementRequest.TRANSFER_PENDING
        if (requestsInFlight != 0 || executor.status().entries.any {
            it.stage == OwnedWorkStage.DELIVERING || it.stage == OwnedWorkStage.DELIVERY_BLOCKED
        }) return StoreRetirementRequest.WORK_PENDING
        val note = activeNotebook
        if (note?.isMixedMemoryPreview == true) return StoreRetirementRequest.SAVE_REJECTED
        if (note != null && !save(note.capture()) { _, _ -> }) return StoreRetirementRequest.SAVE_REJECTED
        ownerRetiring = true; retirementObserver = onRetired
        if (note != null) releaseActive(note) else retireInk()
        advanceOwnerRetirement()
        return StoreRetirementRequest.STARTED
    }
    internal fun retryRetainedWrites(): Boolean {
        executor.checkOwnerThread()
        val worker = executor.status()
        if (ownerRetired || ownerStopRequested || !worker.accepting || worker.entries.any {
            it.stage == OwnedWorkStage.DELIVERING || it.stage == OwnedWorkStage.DELIVERY_BLOCKED
        }) return false
        for (entry in ledger.states().filter { it.retryRequired }) {
            if (ledger.offer(entry.snapshot) != PreviewSaveAdmission.ACCEPTED) return false
        }
        pumpWrites(); publishEditorState(); advanceOwnerRetirement(); return true
    }
    private fun advanceOwnerRetirement() {
        executor.checkOutsideDrain()
        if (!ownerRetiring || ownerRetired) return
        val worker = executor.status()
        if (ledger.states().isNotEmpty() || inkRenderer != null || inkImage != null || worker.entries.isNotEmpty()) return
        if (!ownerStopRequested) { ownerStopRequested = true; executor.stopAccepting() }
        if (!executor.status().isDrained) return
        ownerRetired = true
        inkView.clear()
        io.close()
        catalogSnapshots.clear()
        lastFilteredActiveKey = null
        lastFilteredActiveRows = emptyList()
        positionSlots.clear()
        positionBinding = null
        val observer = retirementObserver; retirementObserver = null
        if (observer != null) notifyUi { observer(ownerRetirementStatus()) }
    }
    internal val activeDocumentId: String? get() { executor.checkOwnerThread(); return activeNotebook?.documentId }
    // An identity-only optimization must not retain an obsolete canonical root.
    private var activeSavedRoot = java.lang.ref.WeakReference<DocumentRoot>(null)
    private var activeSavedPending = java.lang.ref.WeakReference<DocumentCommand.Canvas>(null)
    private fun previewBudget(): DocumentBudget = documentBudget ?: checkNotNull(DocumentBudget.validated(
        journalEntries = 4096, journalBytes = 32L * 1024 * 1024, identityBytes = 4L * 1024 * 1024).budget)
    internal fun adopt(opened: OpenedDocument): PagedPreviewNotebook {
        executor.checkOwnerThread()
        check(!ownerRetiring) { "Store owner is retiring" }
        require(opened.root === opened.recovery.root) { "Checkpoint/root mismatch" }
        activeNotebook?.let { check(!it.isMixedMemoryPreview && it.documentId == opened.root.id.value); return it }
        val result = PagedPreviewNotebook.openRecovery(opened.recovery, UUID.randomUUID().toString(),
            previewBudget(),
            executor::checkOwnerThread)
        // This internal entry receives only the reader-validated root and fixed supported budget.
        val note = checkNotNull(result.notebook) { "Unsupported preview adoption: ${result.failure}/${result.documentReason}" }
        activeNotebook = note
        activeSavedRoot = java.lang.ref.WeakReference(opened.root.takeIf { opened.persisted && ledger.latest(note.documentId) == null })
        activeSavedPending = java.lang.ref.WeakReference(opened.recovery.pending.takeIf { opened.persisted && ledger.latest(note.documentId) == null })
        return note
    }
    internal fun create(): PagedPreviewNotebook {
        executor.checkOwnerThread()
        check(!ownerRetiring) { "Store owner is retiring" }
        check(activeNotebook == null) { "Release the previous owner only after snapshot admission" }
        val result = PagedPreviewNotebook.createValidated(UUID.randomUUID().toString(), "未命名笔记", UUID.randomUUID().toString(),
            budget = previewBudget(),
            ownerCheck = executor::checkOwnerThread)
        val note = checkNotNull(result.notebook) { "Unsupported preview creation: ${result.failure}/${result.documentReason}" }
        activeNotebook = note
        activeSavedRoot.clear(); activeSavedPending.clear()
        if (useUnifiedSqlite && note.documentId !in positionSlots) {
            positionSlots[note.documentId] = ReadingPositionSlot(
                status = ReadingPositionStatus.READY,
                confirmedRecord = null,
                restoreSettled = true,
            )
        }
        return note
    }
    /** Controlled preview owner entry. The caller retains the fixture and native resources until render drain. */
    @OptIn(ExperimentalAndroidInkFrame::class)
    internal fun adoptMixedMemory(root: DocumentRoot, raster: AndroidMixedInkRaster): PagedPreviewNotebook {
        executor.checkOwnerThread()
        check(!ownerRetiring && activeNotebook == null && editors.isEmpty())
        root.scene.forEachSceneObject { obj ->
            if (obj !is StrokeObject) require((raster.retainedObjectBytes(obj) ?: 0) > 0)
        }
        val note = ControlledMixedToolSession.open(root, UUID.randomUUID().toString(), executor::checkOwnerThread)
        activeNotebook = note
        mixedMemoryRaster = raster
        return note
    }

    /** Return the current canonical root to the controlled caller instead of writing a preview file. */
    internal fun finishMixedMemory(note: PagedPreviewNotebook): DocumentRoot? {
        executor.checkOwnerThread()
        if (activeNotebook !== note || !note.isMixedMemoryPreview || note.hasActiveStroke || note.hasPendingStroke) return null
        val root = note.snapshot()
        check(note.retire())
        retireInk()
        activeNotebook = null
        mixedMemoryRaster = null
        return root
    }

    @OptIn(ExperimentalAndroidInkFrame::class)
    internal fun drawMixedFallback(view: InkCanvasView, canvas: android.graphics.Canvas, obj: SceneObject) {
        executor.checkOwnerThread()
        if (view.notebook !== activeNotebook) return
        val raster = checkNotNull(mixedMemoryRaster)
        val checkpoint = canvas.save()
        try { check(raster.draw(obj, canvas, 0, Long.MAX_VALUE) != null) }
        finally { canvas.restoreToCount(checkpoint) }
    }

    internal fun attachActive(note: PagedPreviewNotebook) {
        executor.checkOwnerThread()
        require(!note.isMixedMemoryPreview)
        check(!ownerRetiring) { "Store owner is retiring" }
        check(activeNotebook == null || activeNotebook === note) { "Release the previous owner only after snapshot admission" }
        activeNotebook = note
    }
    internal fun attachEditor(note: PagedPreviewNotebook, identity: String, observer: EditorObserver? = null): Boolean {
        executor.checkOwnerThread()
        if (ownerRetiring || identity.isBlank() || identity.length > 64 ||
            (activeNotebook != null && activeNotebook !== note) ||
            (identity !in editors && editors.size >= 8)) return false
        attachActive(note)
        if (observer != null || identity !in editors) editors[identity] = observer?.let { java.lang.ref.WeakReference(it) }
        return true
    }
    internal fun forgetEditor(note: PagedPreviewNotebook, identity: String) {
        executor.checkOwnerThread()
        if (activeNotebook === note) editors.remove(identity)
        // Destruction/recreation is not a request to retire the shared document.
    }
    internal fun leaveEditor(note: PagedPreviewNotebook, identity: String): EditorDeparture {
        executor.checkOwnerThread()
        if (activeNotebook !== note || identity !in editors) return EditorDeparture.STALE
        note.retryPendingStroke()
        if (!saveOwned(note.captureRecovery())) return EditorDeparture.RETRY_REQUIRED
        if (editors.size > 1) { editors.remove(identity); return EditorDeparture.DETACHED }
        if (note.hasActiveStroke) return EditorDeparture.RETRY_REQUIRED
        val observer = editors.remove(identity)
        if (releaseActive(note)) return EditorDeparture.DOCUMENT_CLOSED
        editors[identity] = observer // Pending recovery needs the original confirmed write, not mere admission.
        publishEditorState()
        return EditorDeparture.RETRY_REQUIRED
    }
    internal fun editorPresentation(note: PagedPreviewNotebook): EditorPresentation {
        executor.checkOwnerThread()
        val root = note.snapshot()
        val pending = note.pendingStroke()
        val retained = ledger.states().firstOrNull { it.snapshot.documentId == note.documentId }
        val latest = retained?.snapshot as? PagedPreviewSnapshot
        val worker = executor.status()
        val phase = when {
            activeNotebook !== note || ownerRetired -> EditorSavePhase.CLOSED
            retained != null && (latest == null || latest.root !== root || latest.pending !== pending) -> EditorSavePhase.UNSAVED
            retained != null && note.documentId in outcomeUnknownIds -> EditorSavePhase.OUTCOME_UNKNOWN
            retained?.retryRequired == true -> EditorSavePhase.RETRY_REQUIRED
            retained != null && retained.snapshot.encodingWorkByteCharge > STORAGE_WORK_BYTES -> EditorSavePhase.WORK_CAPACITY
            retained != null && (!worker.accepting || worker.workerFailure != null) -> EditorSavePhase.BACKEND_UNAVAILABLE
            retained != null -> EditorSavePhase.SAVING
            activeSavedRoot.get() === root && activeSavedPending.get() === pending ->
                if (note.hasPendingStroke) EditorSavePhase.RECOVERY_SAVED else EditorSavePhase.SAVED
            else -> EditorSavePhase.UNSAVED
        }
        return EditorPresentation(note.documentId, root.revision, activeSavedRoot.get()?.takeIf { activeNotebook === note && it.id == root.id }?.revision,
            note.currentPageId.value, note.totalStrokeCount, note.hasActiveStroke, phase)
    }
    internal fun presentationChanged(note: PagedPreviewNotebook) {
        executor.checkOwnerThread()
        if (activeNotebook === note) publishEditorState()
    }
    private fun publishEditorState() {
        executor.checkOwnerThread()
        if (notifyingEditors) return // Read-only callbacks; never recurse, spin or enqueue another pump.
        notifyingEditors = true
        try {
            // At most eight weak handles; never copy document/ledger payloads into notifications.
            for ((identity, reference) in editors.toList()) {
                val receiver = reference?.get() ?: continue
                if (editors[identity] !== reference) continue
                notifyUi { receiver.changed() }
            }
        } finally { notifyingEditors = false }
    }
    private fun prepareEditorDocument(id: String?): Boolean {
        executor.checkOwnerThread()
        if (ownerRetiring) return false
        val note = activeNotebook ?: return true
        if (note.isMixedMemoryPreview) return false
        if (note.documentId == id) return true
        if (editors.isNotEmpty() || note.hasActiveStroke) return false
        return saveOwned(note.captureRecovery()) && releaseActive(note)
    }
    internal fun createForEditor(): PagedPreviewNotebook? = if (prepareEditorDocument(null)) create() else null
    internal fun adoptForEditor(opened: OpenedDocument): EditorAdoption {
        executor.checkOwnerThread()
        if (ownerRetiring || opened.root !== opened.recovery.root) return EditorAdoption(null)
        activeNotebook?.let {
            if (it.isMixedMemoryPreview) return EditorAdoption(null)
            if (it.documentId == opened.recovery.documentId) return EditorAdoption(it)
            if (editors.isNotEmpty() || it.hasActiveStroke) return EditorAdoption(null)
        }
        previewEditorAdmissionFailure(opened.recovery, previewBudget())?.let { return EditorAdoption(null, it) }
        return EditorAdoption(if (prepareEditorDocument(opened.recovery.documentId)) adopt(opened) else null)
    }
    internal fun releaseActive(note: PagedPreviewNotebook): Boolean {
        executor.checkOwnerThread(); check(activeNotebook === note)
        if (editors.isNotEmpty() || note.hasActiveStroke || note.isMixedMemoryPreview) return false
        if (note.hasPendingStroke) {
            if (activeSavedRoot.get() !== note.snapshot() || activeSavedPending.get() !== note.pendingStroke() || ledger.latest(note.documentId) != null) return false
            check(note.retireAfterRecovery(note.captureRecovery()))
        } else {
            val root = note.snapshot()
            val retained = ledger.latest(note.documentId) as? PagedPreviewSnapshot
            val durable = retained == null && activeSavedRoot.get() === root && activeSavedPending.get() == null
            val admitted = retained?.root === root && retained?.pending == null
            if (!durable && !admitted) return false
            check(note.retire())
        }
        retireInk(); activeNotebook = null; activeSavedRoot.clear(); activeSavedPending.clear()
        return true
    }
    // One app-owner capture while the external picker runs. No timeout/Activity destruction release.
    internal val exportPickerSession = UUID.randomUUID().toString()
    internal val importPickerSession: String get() = exportPickerSession
    // Shared non-reusing sequence: late import results cannot collide with later exports.
    private var nextExportRequestCode = 1000
    private var pendingExport: Pair<Int, PagedPreviewSnapshot>? = null
    private var pendingImport: Int? = null
    internal fun beginImportPicker(): ImportPickerAdmission {
        executor.checkOwnerThread()
        if (ownerRetiring) return ImportPickerAdmission(ImportPickerDisposition.OWNER_CLOSED)
        if (pendingImport != null || pendingExport != null) return ImportPickerAdmission(ImportPickerDisposition.BUSY)
        if (nextExportRequestCode > 65535) return ImportPickerAdmission(ImportPickerDisposition.IDENTITY_EXHAUSTED)
        val code = nextExportRequestCode++
        pendingImport = code
        return ImportPickerAdmission(ImportPickerDisposition.READY, code)
    }
    internal fun takeImportPicker(requestCode: Int): Boolean {
        executor.checkOwnerThread()
        if (pendingImport != requestCode) return false
        pendingImport = null
        return true
    }
    internal val exportReservedByteCharge: Long get() {
        executor.checkOwnerThread(); return pendingExport?.second?.retainedByteCharge ?: 0L
    }
    internal fun beginExportPicker(snapshot: PagedPreviewSnapshot): ExportPickerAdmission {
        executor.checkOwnerThread()
        if (ownerRetiring) return ExportPickerAdmission(ExportPickerDisposition.OWNER_CLOSED)
        if (snapshot.pending != null) return ExportPickerAdmission(ExportPickerDisposition.PENDING_RECOVERY)
        if (pendingExport != null || pendingImport != null) return ExportPickerAdmission(ExportPickerDisposition.BUSY)
        if (snapshot.retainedByteCharge > exportPickerByteLimit) return ExportPickerAdmission(ExportPickerDisposition.CAPACITY)
        if (nextExportRequestCode > 65535) return ExportPickerAdmission(ExportPickerDisposition.IDENTITY_EXHAUSTED)
        if (!executor.trySetRetainedOwnerBytes(snapshot.retainedByteCharge)) return ExportPickerAdmission(ExportPickerDisposition.CAPACITY)
        val code = nextExportRequestCode++
        pendingExport = code to snapshot
        return ExportPickerAdmission(ExportPickerDisposition.READY, code)
    }
    /** Mismatched/duplicate results cannot release or substitute another accepted capture. */
    internal fun takeExportPicker(requestCode: Int): PagedPreviewSnapshot? {
        executor.checkOwnerThread()
        val capture = pendingExport?.takeIf { it.first == requestCode } ?: return null
        pendingExport = null
        check(executor.trySetRetainedOwnerBytes(0))
        // Defer save dispatch so the matching picker result can hand its snapshot to export first.
        requestPump()
        return capture.second
    }
    private fun requestPump() {
        if (!wakePending.compareAndSet(false, true)) return
        if (!main.post {
            wakePending.set(false)
            executor.drainResults(16)
            pumpInk()
            pumpWrites()
            advanceOwnerRetirement()
            if (executor.status().entries.firstOrNull()?.stage == OwnedWorkStage.READY) requestPump()
        }) { wakePending.set(false); error("Storage owner event loop unavailable") }
    }
    private data class InkKey(val document: String, val page: String, val revision: Long,
        val surface: String, val width: Int, val height: Int, val x: Double, val y: Double, val scale: Double)
    private data class AppendedInk(val revision: Long, val ink: NativeBrushRenderer, val vertices: Int)
    private class CommittedAppends(var key: InkKey) {
        val strokes = ArrayDeque<AppendedInk>()
        var vertices = 0

        fun removeThrough(revision: Long) {
            while (strokes.firstOrNull()?.let { it.revision <= revision } == true) {
                vertices -= strokes.removeFirst().vertices
            }
        }
    }
    private var inkRenderer: AndroidInkFrameExperiment? = null
    private var inkImage: AndroidInkFrameExperiment.SurfaceImage? = null
    private var priorInkImage: AndroidInkFrameExperiment.SurfaceImage? = null
    private var committedAppends: CommittedAppends? = null
    private var inkPending: AndroidInkFrameExperiment.Request? = null
    private var inkKey: InkKey? = null
    private var inkView = java.lang.ref.WeakReference<InkCanvasView>(null)
    private var inkRetiring = false
    private var inkShown = false
    private var inkGeneration = 0L
    private var inkPollScheduled = false
    private var inkAdmissionRejected = false
    internal var inkFramePublications = 0; private set
    internal var inkFrameDraws = 0; private set
    internal var inkReleaseCallbacks = 0; private set
    internal var inkValidFenceObserved = false; private set
    internal var inkHandoffRecovered = false; private set
    internal var inkReleaseDeferred = false; private set
    internal val inkChargedBytes: Long get() = inkRenderer?.chargedBytes ?: 0
    internal val inkOwnerRetained: Boolean get() = inkRenderer != null
    private fun pollInkLater() {
        if (inkPollScheduled) return
        inkPollScheduled = true
        main.postDelayed({ inkPollScheduled = false; requestPump() },16)
    }
    private fun pumpInk() {
        executor.checkOutsideDrain()
        val renderer = inkRenderer ?: return
        if (inkAdmissionRejected) {
            renderer.close()
            check(renderer.isDrained)
            inkRenderer = null; inkKey = null; inkAdmissionRejected = false
            inkView.get()?.invalidate()
            return
        }
        // A lost presentation endpoint must retire on this same owner, including late worker results.
        // Keep the old pool/image charged until their original receipts drain; never create a replacement here.
        if (inkView.get()?.isAttachedToWindow != true) {
            if (!inkRetiring) retireInk()
            else {
                inkImage?.closeWithoutView() // Upgrade a prior known on-draw removal on this same image.
                priorInkImage?.closeWithoutView()
            }
        }
        renderer.settleAfterDrain { request, ack ->
            if (request === inkPending) {
                inkPending = null
                val view = inkView.get(); val key = inkKey
                val current = view?.let(::keyFor)
                // An admitted prefix still represents the current page if only recorded appends follow it.
                val appendPrefix = key != null && current != null && committedAppends?.key == current &&
                    key.revision <= current.revision && key == current.copy(revision = key.revision)
                if (!inkRetiring && ack == "PUBLISHED" && view != null && key != null &&
                    (key == current || appendPrefix)) {
                    val transform = android.graphics.Matrix().apply {
                        setValues(floatArrayOf(key.scale.toFloat(),0f,(key.x*-key.scale).toFloat(),
                            0f,key.scale.toFloat(),(key.y*-key.scale).toFloat(),0f,0f,1f))
                    }
                    val rect = android.graphics.RectF(key.x.toFloat(),key.y.toFloat(),
                        (key.x+key.width/key.scale).toFloat(),(key.y+key.height/key.scale).toFloat())
                    val page = view.notebook.currentPage
                    inkImage = renderer.prepare(request,view::paintStaticPaper,transform,rect,
                        android.graphics.RectF(0f,0f,page.width.toFloat(),page.height.toFloat()))
                }
                if (committedAppends != null && (inkImage == null || inkImage?.uploadRejected == true ||
                        inkImage?.releaseUnknown == true)) retireInk()
            }
        }
        inkImage?.let { image ->
            image.poll()
            observeInkRelease(image)
            if (image.needsPoll) pollInkLater()
        }
        priorInkImage?.let { image ->
            image.poll()
            observeInkRelease(image)
            if (image.needsPoll) pollInkLater()
        }
        if (inkRetiring && renderer.isDrained) {
            inkRenderer = null; inkRetiring = false; logInk("owner-drained")
        }
        inkView.get()?.invalidate()
    }
    // Close can settle a receipt synchronously. Record it before dropping the image.
    private fun observeInkRelease(image: AndroidInkFrameExperiment.SurfaceImage) {
        val callbacks = image.takeNewReleaseCallbacks()
        if (callbacks > 0) {
            inkReleaseCallbacks += callbacks
            logInk("release-receipt")
        }
        inkValidFenceObserved = inkValidFenceObserved || image.validFenceObserved
        inkHandoffRecovered = inkHandoffRecovered || image.handoffRecovered
        inkReleaseDeferred = inkReleaseDeferred || image.releaseDeferred
        if (image.released) {
            if (image === inkImage) { inkImage = null; inkShown = false }
            if (image === priorInkImage) priorInkImage = null
            logInk("source-released")
        }
    }
    private fun logInk(event: String) {
        if (ioDebug) Log.d("NoteCoreRender","$event charged=$inkChargedBytes")
    }
    private val ioDebug = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    @android.annotation.TargetApi(33) // Only called after draw's API gate or by its existing renderer pump.
    private fun keyFor(view: InkCanvasView): InkKey? {
        val v = view.viewport; val host = view.surfaceHost ?: return null
        if (activeNotebook !== view.notebook || host.child?.isValid != true || view.width !in 1..4096 || view.height !in 1..4096 ||
            view.width.toLong()*view.height > 4194304 || !v.scale.isFinite() || 1/v.scale !in 0.0001..1e6 ||
            !v.offsetX.isFinite() || !v.offsetY.isFinite()) return null
        return InkKey(view.notebook.documentId,view.notebook.currentPageId.value,view.notebook.changeVersion,
            host.identity,view.width,view.height,-v.offsetX/v.scale,-v.offsetY/v.scale,v.scale)
    }
    @android.annotation.TargetApi(33)
    internal fun retainCommittedAppend(view: InkCanvasView, previousRevision: Long) {
        if (android.os.Build.VERSION.SDK_INT < 33 || inkRetiring ||
            inkView.get() !== view || !ControlledMixedToolSession.requiresStagedPressure(view.notebook)) return
        val appends = committedAppends
        if (!inkShown && appends == null) return
        val key = keyFor(view) ?: return
        if (previousRevision != key.revision - 1 ||
            (appends?.key ?: inkKey) != key.copy(revision = previousRevision)) return
        // ACTION_UP committed a single input command. Reuse only its bounded canonical tail on the same view.
        val stroke = view.notebook.stroke(view.notebook.strokeCount - 1)
        val plans = ControlledMixedToolSession.committedPressurePlans(stroke) ?: return
        val vertices = plans.sumOf { it.vertexCount }
        // Use the same contour limit as the existing native pressure path, across the whole suffix.
        if (vertices > 400_000 - (appends?.vertices ?: 0)) return
        val retained = appends ?: CommittedAppends(key)
        retained.strokes.addLast(AppendedInk(key.revision, NativeBrushRenderer.prepare(plans), vertices))
        retained.key = key
        retained.vertices += vertices
        committedAppends = retained
    }

    internal fun drawCommittedAppend(canvas: android.graphics.Canvas) {
        committedAppends?.strokes?.forEach { it.ink.draw(canvas) }
    }

    @android.annotation.TargetApi(33)
    internal fun drawCommittedInk(view: InkCanvasView, canvas: android.graphics.Canvas): Boolean {
        executor.checkOwnerThread()
        if (ownerRetiring) return false
        if (android.os.Build.VERSION.SDK_INT < 33 || !canvas.isHardwareAccelerated) return false
        val key = keyFor(view) ?: run {
            if (committedAppends != null) retireInk()
            return false
        }
        if (inkView.get() !== view) { retireInk(); inkView = java.lang.ref.WeakReference(view) }
        if (view.needsUnifiedInkComposition) {
            // Removal and the complete Path draw share ViewRoot's on-draw handoff.
            // Render retirement must not cancel the notebook's accepted input.
            if (inkRenderer != null && !inkRetiring) retireInk()
            return false
        }
        if (inkRetiring) return false
        if (inkKey != null && inkKey != key && committedAppends?.key != key) { retireInk(); return false }
        // Finish and present an admitted prefix before requesting the latest revision. Keep at most
        // one replacement in flight and wait for its predecessor's real receipt before admitting more.
        if (inkKey != key && inkPending == null && (inkImage == null || inkShown) && priorInkImage == null) {
            if (inkGeneration == Long.MAX_VALUE) return false
            inkGeneration++
            val scene = view.notebook.snapshot().scene
            val frame = FrameToken(scene.id,scene.revision,inkGeneration,inkGeneration,inkGeneration,inkGeneration)
            val layer = view.notebook.currentPage.layerId
            val existing = inkRenderer
            val renderer = existing ?: AndroidInkFrameExperiment(frame,layer,executor,::requestPump,
                beforeInkCompute,afterInkNativeClose,afterInkBufferSubmitted,maySettleInkRelease)
            if (existing != null) {
                if (!renderer.expect(frame, layer)) { retireInk(); return false }
                priorInkImage = inkImage
                inkImage = null; inkShown = false
            }
            inkRenderer = renderer
            inkKey = key
            inkPending = renderer.submit(scene,frame,layer,key.x,key.y,
                key.width,key.height,1/key.scale, mixedMemoryRaster)
            inkAdmissionRejected = inkPending == null
            if (inkAdmissionRejected && existing != null) { retireInk(); return false }
        }
        val image = inkImage
        if (image == null || !image.ready) return committedAppends?.key == key && priorInkImage != null
        if (!inkShown) {
            val child = view.surfaceHost?.child ?: return false
            val root = view.rootSurfaceControl ?: return false
            if (!image.schedule(child,root)) { retireInk(); return false }
            committedAppends?.let { appends ->
                priorInkImage?.closeAfterReplacement()
                val revision = checkNotNull(inkKey).revision
                appends.removeThrough(revision)
                if (appends.strokes.isEmpty()) committedAppends = null
                else if (ioDebug) Log.d("NoteCoreRender", "append-prefix revision=$revision suffix=${appends.strokes.size}")
            }
            inkShown = true; inkFramePublications++
            if (ioDebug) Log.d("NoteCoreRender","frame-scheduled w=${key.width} h=${key.height} charged=$inkChargedBytes backend=surface-control")
        }
        inkFrameDraws++
        return true
    }
    internal fun detachInk(view: InkCanvasView) {
        executor.checkOwnerThread()
        if (inkView.get() === view) retireInk()
    }
    private fun retireInk() {
        executor.checkOwnerThread()
        inkShown = false; inkKey = null; inkPending = null; inkAdmissionRejected = false; committedAppends = null
        val view = inkView.get()?.takeIf { it.isAttachedToWindow }
        inkImage?.let { image ->
            // An attached ViewRoot may still have the original buffer queued for its next draw.
            // Remove on that same queue; immediate removal could run before the buffer arrives.
            if (view != null) image.close() else image.closeWithoutView()
            observeInkRelease(image)
        }
        priorInkImage?.let { image ->
            if (view != null) image.close() else image.closeWithoutView()
            observeInkRelease(image)
        }
        inkRenderer?.let { it.close(); inkRetiring = true }
        view?.invalidate()
        requestPump()
    }
    internal fun reconcileInkRelease(): Boolean {
        executor.checkOutsideDrain()
        val reconciled = listOfNotNull(inkImage, priorInkImage).filter { it.reconcileReleased() }
        if (reconciled.isEmpty()) return false
        reconciled.forEach(::observeInkRelease)
        pumpInk(); advanceOwnerRetirement(); return true
    }
    private fun notifyUi(action: () -> Unit) {
        // Original Notebook/ledger/file keeps responsibility; UI notification is advisory only.
        runCatching(action).onFailure { Log.e("NoteCoreStorage", "UI notification failed after storage handoff", it) }
    }
    fun save(snapshot: PagedPreviewSnapshot, callback: (Long, String?) -> Unit): Boolean = saveSnapshot(snapshot, callback)
    private fun saveOwned(snapshot: PagedPreviewSnapshot): Boolean = saveSnapshot(snapshot, null)
    private fun saveSnapshot(snapshot: PagedPreviewSnapshot, callback: ((Long, String?) -> Unit)?): Boolean {
        executor.checkOwnerThread()
        if (ownerRetiring) {
            if (callback != null) notifyUi { callback(snapshot.version, "当前会话已结束，原内容仍保留") }; return false
        }
        val active = activeNotebook
        // The alpha library can restore a different generation after editor release.
        // Only a previously admitted capture may be retried without its live owner.
        if (sqliteEnabled && active?.documentId != snapshot.documentId &&
            ledger.latest(snapshot.documentId)?.sameContent(snapshot) != true) {
            if (callback != null) notifyUi { callback(snapshot.version, "保存会话已过期，请重新打开笔记") }
            return false
        }
        // A drained ledger is not a version fence. The live authority still owns the current capture.
        // This does not change already admitted flights or saves retained for inactive documents.
        if (active?.documentId == snapshot.documentId &&
            (snapshot.root !== active.snapshot() || snapshot.pending !== active.pendingStroke())) {
            if (callback != null) notifyUi { callback(snapshot.version, if (active.hasPendingStroke)
                "仍有未提交笔迹，请保留完整恢复记录后重试" else "保存快照已过期，当前笔迹仍保留，请重新保存") }; return false
        }
        if (activeNotebook?.documentId == snapshot.documentId && activeSavedRoot.get() === snapshot.root &&
            activeSavedPending.get() === snapshot.pending && ledger.latest(snapshot.documentId) == null) {
            publishEditorState()
            if (callback != null) notifyUi { callback(snapshot.version, null) }; return true
        }
        val admission = ledger.offer(snapshot)
        if (admission != PreviewSaveAdmission.ACCEPTED) {
            publishEditorState()
            if (callback != null) notifyUi { callback(snapshot.version, if (admission == PreviewSaveAdmission.VERSION_CONFLICT)
                "保存内容发生冲突，请保留当前笔记并导出备份" else "保存队列已满或内容版本过期，请保留当前笔记并重试") }
            return false
        }
        if (callback != null) saveCallbacks[snapshot.documentId] = SaveCallback(ledger.latest(snapshot.documentId) as PagedPreviewSnapshot, callback)
        else if (saveCallbacks[snapshot.documentId]?.snapshot?.sameContent(snapshot) == false) saveCallbacks.remove(snapshot.documentId)
        // Departure has no UI receiver; keep an existing receiver for this exact accepted content.
        pumpWrites()
        publishEditorState()
        return true
    }
    private fun pumpWrites() {
        executor.checkOwnerThread()
        while (true) {
            val worker = executor.status()
            val dispatch = ledger.admitNextWrite(executor.availableBytes(), STORAGE_WORK_BYTES,
                worker.accepting && worker.workerFailure == null)
            val attempt = dispatch.attempt
            if (attempt == null) {
                if (dispatch.disposition != PreviewWriteDisposition.IDLE && dispatch.disposition != PreviewWriteDisposition.BACKPRESSURE) {
                    val ids = if (dispatch.disposition == PreviewWriteDisposition.WORK_CAPACITY)
                        dispatch.documentId?.let(::listOf).orEmpty() else ledger.states()
                            .filter { !it.inFlight && !it.retryRequired }.map { it.snapshot.documentId }
                    // Terminal notification relinquishes only the advisory UI receiver; ledger keeps content.
                    for (id in ids) saveCallbacks.remove(id)?.let { receiver ->
                        notifyUi { receiver.receive(receiver.snapshot.version, if (dispatch.disposition == PreviewWriteDisposition.WORK_CAPACITY)
                            saveTaskTooLarge else "保存后端暂不可用，更改仍保留，请重试") }
                    }
                    publishEditorState()
                }
                return
            }
            val admission = executor.submit(attempt to io, attempt.snapshot.encodingWorkByteCharge, {
                it.second.write(it.first.snapshot); Unit
            }) { input, result ->
                val original = input.first
                val success = result is WorkResult.Succeeded
                val id = original.snapshot.documentId
                if (result is WorkResult.OutcomeUnknown) {
                    outcomeUnknownIds.add(id)
                    Log.e("NoteCoreStorage", "Preview write outcome unknown: ${result.exceptionType}")
                } else {
                    outcomeUnknownIds.remove(id)
                }
                check(ledger.complete(original, success))
                if (success && activeNotebook?.documentId == id) {
                    val captured = original.snapshot as PagedPreviewSnapshot
                    activeSavedRoot = java.lang.ref.WeakReference(captured.root)
                    activeSavedPending = java.lang.ref.WeakReference(captured.pending)
                }
                saveCallbacks[id]?.takeIf { it.snapshot.sameContent(original.snapshot) }?.let { receiver ->
                    saveCallbacks.remove(id)
                    val failureMessage = when (result) {
                        is WorkResult.Succeeded -> null
                        is WorkResult.OutcomeUnknown -> "保存结果暂无法确认，更改仍在本机保留；请重试保存或刷新核对，切勿直接覆盖"
                        is WorkResult.NotExecuted -> "保存失败，更改仍在本机会话中，请重试保存"
                    }
                    notifyUi { receiver.receive(original.snapshot.version, failureMessage) }
                }
                publishEditorState()
                ResultDisposition.ACKNOWLEDGED // Failure content is retained in ledger before ACK.
            }
            if (admission is WorkAdmission.Rejected) {
                check(ledger.returnUnstarted(attempt))
                // Already admitted snapshot stays pending; a completing job wakes and pumps it later.
                if (admission.reason == WorkAdmissionFailure.WORKER_TERMINATED || admission.reason == WorkAdmissionFailure.STOPPED) {
                    val id = attempt.snapshot.documentId
                    saveCallbacks[id]?.takeIf { it.snapshot.sameContent(attempt.snapshot) }?.let { receiver ->
                        saveCallbacks.remove(id)
                        notifyUi { receiver.receive(receiver.snapshot.version, "保存后端暂不可用，更改仍保留，请重试") }
                    }
                }
                return
            }
        }
    }
    private fun <I : Any, R : Any> request(input: I, bytes: Long, compute: (I) -> R,
                                          rejected: () -> Unit, receive: (WorkResult<R>) -> Unit) {
        executor.checkOwnerThread()
        if (ownerRetiring) { notifyUi(rejected); return }
        requestsInFlight++
        val admission = executor.submit(input, bytes, compute) { _, result ->
            requestsInFlight--
            notifyUi { receive(result) }; ResultDisposition.ACKNOWLEDGED
        }
        if (admission is WorkAdmission.Rejected) { requestsInFlight--; notifyUi(rejected) }
    }
    fun export(uri: Uri, snapshot: PagedPreviewSnapshot, callback: (String?) -> Unit) {
        request(Triple(uri, snapshot, io), snapshot.encodingWorkByteCharge, { input ->
            input.third.export(input.first, input.second); Unit
        }, { callback("后台队列繁忙，请重新导出") }) { result ->
            callback(if (result is WorkResult.Succeeded) null else "导出失败，目标文件可能不完整，请重新导出")
        }
    }
    fun importCopy(uri: Uri, callback: (OpenedDocument?, String?) -> Unit) {
        request(uri to io, READ_WORK_BYTES, { input -> input.second.importCopy(input.first) },
            { callback(null, "后台队列繁忙，请重新导入") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> when (val imported = result.value) {
                    is LocalImportResult.Imported -> callback(OpenedDocument(imported.root, true), null)
                    is LocalImportResult.Refused -> callback(null, imported.reason.message)
                }
                else -> callback(null, "导入结果暂无法确认，请先查看列表；已有笔记未覆盖")
            }
        }
    }
    private fun matchesOrgFilter(row: NoteSummary, filter: NoteLibraryFilter): Boolean {
        if (filter.scope == NoteListScope.TRASH) return true
        if (filter.favoritesOnly && !row.favorite) return false
        return when (val folder = filter.folderFilter) {
            FolderFilter.Any -> true
            FolderFilter.RootOnly -> row.folderId == null
            is FolderFilter.InFolder -> row.folderId == folder.folderId
        }
    }

    private fun sortComparator(filter: NoteLibraryFilter): Comparator<NoteSummary> = when (filter.sort) {
        LibraryDocumentSort.UPDATED_DESC -> if (filter.scope == NoteListScope.TRASH) {
            compareByDescending<NoteSummary> { it.deletedAt ?: it.modified }.thenBy { it.id }
        } else {
            compareByDescending<NoteSummary> { it.modified }.thenBy { it.id }
        }
        LibraryDocumentSort.TITLE_ASC -> compareBy<NoteSummary>({ it.title }, { it.id })
    }

    private fun visibleCatalog(rows: List<NoteSummary>, filter: NoteLibraryFilter): List<NoteSummary> {
        val query = filter.query.trim()
        val filtered = rows.filter { row ->
            matchesOrgFilter(row, filter) && (query.isEmpty() || row.title.contains(query, ignoreCase = true))
        }
        return filtered.sortedWith(sortComparator(filter))
    }

    private fun deliverCatalog(disk: List<NoteSummary>, failure: String?, filter: NoteLibraryFilter,
                               callback: (List<NoteSummary>, String?) -> Unit) {
        executor.checkOwnerThread()
        val knownMeta = if (filter.scope == NoteListScope.ACTIVE) {
            (catalogSnapshots[NoteListScope.ACTIVE].orEmpty() + lastFilteredActiveRows + disk).associateBy { it.id }
        } else emptyMap()
        val retained = if (filter.scope == NoteListScope.ACTIVE) {
            retainedSummaries(knownMeta).filter { matchesOrgFilter(it, filter) }
        } else emptyList()
        val ids = retained.map { it.id }.toSet()
        // Failed reads pass the sanitized previous snapshot; current ledger rows replace any older
        // synthetic row for the same ID. Successful enumeration supplies only persisted rows.
        var rows = retained.size
        var text = retained.sumOf { it.id.length.toLong() + it.title.length }
        var valid = retained.all { it.id.length in 1..128 && it.title.length <= 125 }
        for (row in disk) if (row.id !in ids) {
            rows++; text += row.id.length.toLong() + row.title.length
            valid = valid && row.id.length in 1..128 && row.title.length <= 125
        }
        if (!valid || rows > PreviewCatalogBudget.maxOwnerRows ||
            PreviewCatalogBudget.resultByteCharge(rows, text) > catalogResultByteLimit) {
            val previous = fallbackCatalog(filter)
            callback(visibleCatalog(previous, filter), "列表超过预览元数据容量，原列表与文件仍保留"); return
        }
        val merged = (disk.filter { it.id !in ids } + retained).sortedWith(sortComparator(filter))
        val immutable = java.util.Collections.unmodifiableList(merged)
        if (filter.scope == NoteListScope.TRASH || (filter.folderFilter == FolderFilter.Any && !filter.favoritesOnly)) {
            catalogSnapshots[filter.scope] = immutable
        } else {
            lastFilteredActiveKey = filter.folderFilter to filter.favoritesOnly
            lastFilteredActiveRows = immutable
        }
        callback(visibleCatalog(merged, filter), failure)
    }

    fun list(callback: (List<NoteSummary>, String?) -> Unit) = list(NoteLibraryFilter(), callback)

    internal fun list(filter: NoteLibraryFilter, callback: (List<NoteSummary>, String?) -> Unit) {
        executor.checkOwnerThread()
        if (filter.query.length > 120) {
            notifyUi { callback(emptyList(), "搜索词无效或过长") }; return
        }
        if (ownerRetiring) {
            val previous = fallbackCatalog(filter)
            callback(visibleCatalog(previous, filter), "此会话已关闭，请重新打开列表"); return
        }
        val effectiveFolderFilter = if (filter.scope == NoteListScope.TRASH) FolderFilter.Any else filter.folderFilter
        val effectiveFavoritesOnly = if (filter.scope == NoteListScope.TRASH) false else filter.favoritesOnly
        request(io, PreviewCatalogBudget.workByteCharge(directory.path.length), {
            try {
                beforeCatalogRead()
                CatalogReadOutcome.Complete(
                    it.catalog(filter.scope, effectiveFolderFilter, effectiveFavoritesOnly, filter.sort)
                ) as CatalogReadOutcome
            } catch (_: CatalogCapacityRefusal) { CatalogReadOutcome.Capacity }
        },
            { deliverCatalog(fallbackCatalog(filter), "后台队列繁忙，请重新打开列表", filter, callback) }) { result ->
            // A save can ACK after this request was admitted. Re-read the current owner snapshot at
            // delivery so a failed enumeration cannot resurrect its request-time unsaved markers or
            // overwrite a newer cached list. Only complete enumeration supplies fresh persisted rows.
            when (val outcome = (result as? WorkResult.Succeeded)?.value) {
                is CatalogReadOutcome.Complete -> deliverCatalog(outcome.rows, null, filter, callback)
                CatalogReadOutcome.Capacity -> deliverCatalog(fallbackCatalog(filter),
                    "列表超过预览记录容量，原列表与文件仍保留", filter, callback)
                null -> deliverCatalog(fallbackCatalog(filter),
                    "列表读取失败，原列表与文件仍保留", filter, callback)
            }
        }
    }
    private fun retainedSummaries(knownMeta: Map<String, NoteSummary> = emptyMap()): List<NoteSummary> = ledger.states().map {
        val known = knownMeta[it.snapshot.documentId]
        NoteSummary(
            id = it.snapshot.documentId,
            title = it.snapshot.title,
            modified = System.currentTimeMillis(),
            unsavedRecovery = true,
            folderId = known?.folderId,
            favorite = known?.favorite ?: false,
        )
    }
    fun open(id: String, callback: (OpenedDocument?, String?) -> Unit) = open(id, { true }, callback)

    internal fun open(id: String, isRequested: () -> Boolean, callback: (OpenedDocument?, String?) -> Unit) {
        executor.checkOwnerThread()
        if (!isRequested()) return
        if (ownerRetiring || (editors.isNotEmpty() && activeNotebook?.documentId != id)) {
            notifyUi { callback(null, "其他窗口正在编辑，或原笔记尚待保存，请完成后重试") }; return
        }
        if (!isLocalPreviewDocumentId(id)) {
            notifyUi { callback(null, LocalReadFailure.INVALID_LOCAL_IDENTITY.message) }; return
        }
        activeNotebook?.takeIf { it.documentId == id }?.let { callback(OpenedDocument(it.snapshot(), activeSavedRoot.get() === it.snapshot() && activeSavedPending.get() === it.pendingStroke(), it.captureRecovery()), null); return }
        val retained = ledger.latest(id)
        request(Triple(id, retained, io), previewOpenWorkByteCharge(retained), { input ->
            if (input.second == null) input.third.readOutcomeWithPosition(input.first)
            else input.third.acceptRecovery(input.second as PagedPreviewSnapshot, input.first) to null
        }, { callback(null, "后台队列繁忙，请重新打开笔记") }) { result ->
            if (!isRequested()) return@request
            val latest = ledger.latest(id)
            // A later same-note write cannot ACK ahead of this read on the serial worker.
            if (ownerRetiring || (latest != null && latest !== retained)) {
                // No mutable/read payload is posted; retry a pure read after this result is ACKed.
                main.post { open(id, isRequested, callback) }
            } else when (result) {
                is WorkResult.Succeeded -> {
                    val (reading, positionRead) = result.value
                    when (reading) {
                        is LocalRecoveryRead.Opened -> {
                            // A preceding write may ACK this exact retained snapshot before delivery.
                            val persisted = latest == null
                            if (persisted) outcomeUnknownIds.remove(id)
                            if (useUnifiedSqlite && positionRead != null) {
                                applyReadingPositionRead(id, positionRead)
                            }
                            callback(OpenedDocument(reading.snapshot.root, persisted, reading.snapshot),
                                if (persisted) null else "有更改尚未保存，请点击保存重试")
                        }
                        is LocalRecoveryRead.Refused -> callback(null, reading.reason.message)
                    }
                }
                else -> callback(null, "读取结果暂无法确认，请稍后重试")
            }
        }
    }
    private fun orgFailureMessage(reason: LibraryOrgFailure): String = when (reason) {
        LibraryOrgFailure.INVALID_ID -> "编号无效，请重试"
        LibraryOrgFailure.INVALID_NAME -> "名称无效（不能为空、不能超过 120 字或含非法字符）"
        LibraryOrgFailure.ID_EXISTS -> "目录编号已存在，请重试"
        LibraryOrgFailure.NOT_FOUND -> "未找到目标记录，请刷新列表后重试"
        LibraryOrgFailure.WORKSPACE_MISMATCH -> "跨空间操作被拒绝"
        LibraryOrgFailure.PARENT_NOT_FOUND -> "目标上级目录不存在，请刷新后重试"
        LibraryOrgFailure.CYCLE -> "不能将目录移动到自身或其子目录中"
        LibraryOrgFailure.DEPTH_LIMIT -> "目录层级不能超过 5 级"
        LibraryOrgFailure.NOT_EMPTY -> "目录非空（仍含子目录或笔记，含回收站），无法删除"
        LibraryOrgFailure.TRASHED_TARGET -> "目标已在回收站中，请先恢复后再操作"
        LibraryOrgFailure.NOT_TRASHED -> "目标目录不在回收站中"
        LibraryOrgFailure.NOT_GROUP_ROOT -> "请从最外层已回收目录整体恢复"
        LibraryOrgFailure.GROUPED_NOTE -> "该笔记随所属目录一起在回收站中，请整体恢复目录"
        LibraryOrgFailure.CAPACITY -> "目录数量已达上限"
        LibraryOrgFailure.CORRUPT_GRAPH -> "目录结构异常，已拒绝修改，请保留资料库并检查"
    }

    internal fun listFolders(
        parentFilter: FolderFilter = FolderFilter.Any,
        callback: (List<FolderRowSummary>, String?) -> Unit,
    ) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback(emptyList(), "当前存储模式不支持目录管理") }; return
        }
        if (ownerRetiring) {
            notifyUi { callback(emptyList(), "此会话已关闭，请重新打开列表") }; return
        }
        request(parentFilter to io, PreviewCatalogBudget.workByteCharge(directory.path.length), { input ->
            input.second.listFolders(input.first)
        }, { callback(emptyList(), "后台队列繁忙，请稍后刷新目录") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> callback(result.value, null)
                else -> callback(emptyList(), "目录读取失败，请稍后重试")
            }
        }
    }

    internal fun createFolder(
        name: String,
        parentId: String? = null,
        folderId: String = UUID.randomUUID().toString(),
        callback: (FolderRowSummary?, String?) -> Unit,
    ) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback(null, "当前存储模式不支持目录管理") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty()) {
            notifyUi { callback(null, "请先关闭当前笔记，再新建目录") }; return
        }
        request(Triple(folderId, name, parentId) to io, READING_POSITION_WORK_BYTES, { input ->
            input.second.createFolder(input.first.first, input.first.second, input.first.third)
        }, { callback(null, "后台队列繁忙，目录未创建，请重试") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is FolderMutationResult.Committed -> callback(value.folder, null)
                    is FolderMutationResult.Rejected -> callback(null, orgFailureMessage(value.reason))
                    is FolderMutationResult.Deleted -> callback(null, "目录创建结果异常，请刷新核对")
                }
                is WorkResult.NotExecuted -> callback(null, "新建目录未执行，原资料库未改动，请重试")
                is WorkResult.OutcomeUnknown -> callback(null, "无法确认新建目录是否已提交，请刷新列表核对")
            }
        }
    }

    internal fun renameFolder(id: String, name: String, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback("当前存储模式不支持目录管理") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty()) {
            notifyUi { callback("请先关闭当前笔记，再重命名目录") }; return
        }
        request(Triple(id, name, io), READING_POSITION_WORK_BYTES, { input ->
            input.third.renameFolder(input.first, input.second)
        }, { callback("后台队列繁忙，目录未重命名，请重试") }) { result ->
            callback(when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is FolderMutationResult.Committed -> null
                    is FolderMutationResult.Rejected -> orgFailureMessage(value.reason)
                    is FolderMutationResult.Deleted -> "目录重命名结果异常，请刷新核对"
                }
                is WorkResult.NotExecuted -> "重命名目录未执行，原资料库未改动，请重试"
                is WorkResult.OutcomeUnknown -> "无法确认目录重命名是否已提交，请刷新列表核对"
            })
        }
    }

    internal fun moveFolder(id: String, newParentId: String?, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback("当前存储模式不支持目录管理") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty()) {
            notifyUi { callback("请先关闭当前笔记，再移动目录") }; return
        }
        request(Triple(id, newParentId, io), READING_POSITION_WORK_BYTES, { input ->
            input.third.moveFolder(input.first, input.second)
        }, { callback("后台队列繁忙，目录未移动，请重试") }) { result ->
            callback(when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is FolderMutationResult.Committed -> null
                    is FolderMutationResult.Rejected -> orgFailureMessage(value.reason)
                    is FolderMutationResult.Deleted -> "目录移动结果异常，请刷新核对"
                }
                is WorkResult.NotExecuted -> "移动目录未执行，原资料库未改动，请重试"
                is WorkResult.OutcomeUnknown -> "无法确认目录移动是否已提交，请刷新列表核对"
            })
        }
    }

    internal fun deleteEmptyFolder(id: String, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback("当前存储模式不支持目录管理") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty()) {
            notifyUi { callback("请先关闭当前笔记，再删除目录") }; return
        }
        request(id to io, READING_POSITION_WORK_BYTES, { input ->
            input.second.deleteEmptyFolder(input.first)
        }, { callback("后台队列繁忙，目录未删除，请重试") }) { result ->
            callback(when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is FolderMutationResult.Deleted -> null
                    is FolderMutationResult.Rejected -> orgFailureMessage(value.reason)
                    is FolderMutationResult.Committed -> "目录删除结果异常，请刷新核对"
                }
                is WorkResult.NotExecuted -> "删除目录未执行，原资料库未改动，请重试"
                is WorkResult.OutcomeUnknown -> "无法确认目录删除是否已提交，请刷新列表核对"
            })
        }
    }

    internal fun listTrashedFolderGroups(callback: (List<TrashedFolderGroupSummary>, String?) -> Unit) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback(emptyList(), null) }; return
        }
        if (ownerRetiring) {
            notifyUi { callback(emptyList(), "此会话已关闭，请重新打开列表") }; return
        }
        request(io, READING_POSITION_WORK_BYTES, { storage ->
            storage.listTrashedFolderGroups()
        }, { callback(emptyList(), "后台队列繁忙，无法读取回收站目录") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> callback(result.value, null)
                is WorkResult.NotExecuted -> callback(emptyList(), "回收站目录读取未执行，请重试")
                is WorkResult.OutcomeUnknown -> callback(emptyList(), "读取回收站目录失败，原文件仍保留")
            }
        }
    }

    internal fun trashFolderTree(
        id: String,
        callback: (TrashedFolderGroupSummary?, String?) -> Unit,
    ) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback(null, "当前存储模式不支持目录管理") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty() || ledger.states().isNotEmpty()) {
            notifyUi { callback(null, "请先关闭并保存全部笔记，再将目录移入回收站") }; return
        }
        request(id to io, READ_WORK_BYTES, { input ->
            input.second.trashFolderTree(input.first)
        }, { callback(null, "后台队列繁忙，目录未移入回收站，请重试") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is FolderTreeTrashResult.Trashed -> callback(value.group, null)
                    is FolderTreeTrashResult.Rejected -> callback(null, orgFailureMessage(value.reason))
                    is FolderTreeTrashResult.Restored -> callback(null, "目录回收结果异常，请刷新核对")
                }
                is WorkResult.NotExecuted -> callback(null, "移入回收站未执行，原资料库未改动，请重试")
                is WorkResult.OutcomeUnknown -> callback(null, "无法确认目录移入回收站是否已提交，请刷新列表核对")
            }
        }
    }

    internal fun restoreFolderTree(
        rootFolderId: String,
        callback: (FolderTreeTrashResult.Restored?, String?) -> Unit,
    ) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback(null, "当前存储模式不支持目录管理") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty()) {
            notifyUi { callback(null, "请先关闭当前笔记，再恢复目录") }; return
        }
        request(rootFolderId to io, READ_WORK_BYTES, { input ->
            input.second.restoreFolderTree(input.first)
        }, { callback(null, "后台队列繁忙，目录未恢复，请重试") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is FolderTreeTrashResult.Restored -> callback(value, null)
                    is FolderTreeTrashResult.Rejected -> callback(null, orgFailureMessage(value.reason))
                    is FolderTreeTrashResult.Trashed -> callback(null, "目录恢复结果异常，请刷新核对")
                }
                is WorkResult.NotExecuted -> callback(null, "恢复目录未执行，原资料库未改动，请重试")
                is WorkResult.OutcomeUnknown -> callback(null, "无法确认目录恢复是否已提交，请刷新列表核对")
            }
        }
    }

    internal fun inspectTrashPurge(
        callback: (TrashPurgeSnapshot?, String?) -> Unit,
    ) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback(null, "当前存储模式不支持清空回收站") }; return
        }
        if (ownerRetiring) {
            notifyUi { callback(null, "当前会话已结束，请重新打开应用") }; return
        }
        request(io, READ_WORK_BYTES, { storage ->
            storage.inspectTrashPurge()
        }, { callback(null, "后台队列繁忙，无法统计回收站影响范围，请重试") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> callback(result.value, null)
                is WorkResult.NotExecuted -> callback(null, "统计回收站影响范围未执行，请重试")
                is WorkResult.OutcomeUnknown -> callback(null, "统计回收站影响范围失败，原资料库未改动")
            }
        }
    }

    internal fun purgeTrash(
        expectedSnapshotToken: String,
        callback: (TrashPurgeResult.Purged?, String?) -> Unit,
    ) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback(null, "当前存储模式不支持清空回收站") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty() || ledger.states().isNotEmpty()) {
            notifyUi { callback(null, "请先关闭并保存全部笔记，再清空回收站") }; return
        }
        request(expectedSnapshotToken to io, READ_WORK_BYTES, { input ->
            input.second.purgeTrash(input.first)
        }, { callback(null, "后台队列繁忙，回收站未清空，请重试") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is TrashPurgeResult.Purged -> callback(value, null)
                    is TrashPurgeResult.Rejected -> callback(
                        null,
                        when (value.reason) {
                            TrashPurgeFailure.EMPTY_TRASH -> "回收站已为空，无需清空"
                            TrashPurgeFailure.STALE_SNAPSHOT -> "回收站内容已变化，请重新查看影响范围后再确认清空"
                            TrashPurgeFailure.BLOCKED_BY_ACTIVE_READER -> "有回收资源正在被读取或任务占用，暂不能清空，请稍后重试"
                            TrashPurgeFailure.INVALID_ID -> "清空请求校验无效，请刷新后重试"
                        }
                    )
                }
                is WorkResult.NotExecuted -> callback(null, "清空回收站未执行，原资料库未改动，请重试")
                is WorkResult.OutcomeUnknown -> callback(null, "无法确认回收站清空是否已提交，请刷新列表核对")
            }
        }
    }

    internal fun moveDocumentToFolder(id: String, folderId: String?, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback("当前存储模式不支持移动目录") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty() || ledger.latest(id) != null) {
            notifyUi { callback("请先关闭并保存该笔记，再移动到目录") }; return
        }
        if (!isLocalPreviewDocumentId(id)) {
            notifyUi { callback(LocalReadFailure.INVALID_LOCAL_IDENTITY.message) }; return
        }
        request(Triple(id, folderId, io), READ_WORK_BYTES, { input ->
            input.third.moveDocumentToFolder(input.first, input.second)
        }, { callback("后台队列繁忙，笔记未移动，请重试") }) { result ->
            callback(when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is DocumentMetadataMutationResult.Committed -> null
                    is DocumentMetadataMutationResult.Rejected -> orgFailureMessage(value.reason)
                }
                is WorkResult.NotExecuted -> "移动笔记未执行，原资料库未改动，请重试"
                is WorkResult.OutcomeUnknown -> "无法确认移动笔记是否已提交，请刷新列表核对"
            })
        }
    }

    internal fun setFavorite(id: String, favorite: Boolean, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) {
            notifyUi { callback("当前存储模式不支持收藏") }; return
        }
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty() || ledger.latest(id) != null) {
            notifyUi { callback("请先关闭并保存该笔记，再修改收藏状态") }; return
        }
        if (!isLocalPreviewDocumentId(id)) {
            notifyUi { callback(LocalReadFailure.INVALID_LOCAL_IDENTITY.message) }; return
        }
        request(Triple(id, favorite, io), READ_WORK_BYTES, { input ->
            input.third.setFavorite(input.first, input.second)
        }, { callback("后台队列繁忙，收藏状态未修改，请重试") }) { result ->
            callback(when (result) {
                is WorkResult.Succeeded -> when (val value = result.value) {
                    is DocumentMetadataMutationResult.Committed -> null
                    is DocumentMetadataMutationResult.Rejected -> orgFailureMessage(value.reason)
                }
                is WorkResult.NotExecuted -> "修改收藏未执行，原资料库未改动，请重试"
                is WorkResult.OutcomeUnknown -> "无法确认收藏状态是否已提交，请刷新列表核对"
            })
        }
    }

    fun setTrashed(id: String, trashed: Boolean, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty() || ledger.latest(id) != null) {
            notifyUi { callback("请先关闭并保存该笔记，再进行删除或恢复") }; return
        }
        if (!isLocalPreviewDocumentId(id)) {
            notifyUi { callback(LocalReadFailure.INVALID_LOCAL_IDENTITY.message) }; return
        }
        request(Triple(id, trashed, io), READ_WORK_BYTES, { input -> input.third.setTrashedWithOutcome(input.first, input.second) },
            { callback("后台队列繁忙，笔记未删除或恢复，请重试") }) { result ->
            callback(when (result) {
                is WorkResult.Succeeded -> result.value.refusal
                is WorkResult.NotExecuted -> "资料库更新未执行，原检查点仍保留，请重试"
                is WorkResult.OutcomeUnknown -> "无法确认删除或恢复是否已提交，请刷新列表或重新打开核对"
            })
        }
    }

    fun renameStored(id: String, title: String, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty() || ledger.latest(id) != null) {
            notifyUi { callback("请先在编辑器中保存并重命名当前笔记") }; return
        }
        if (!isLocalPreviewDocumentId(id)) {
            notifyUi { callback(LocalReadFailure.INVALID_LOCAL_IDENTITY.message) }; return
        }
        val budget = previewBudget()
        request(Triple(id, title, io), STORAGE_WORK_BYTES, { input ->
            input.third.renameStored(input.first, input.second, budget)
        }, { callback("后台队列繁忙，重命名未完成，请重试") }) { result ->
            callback(when (result) {
                is WorkResult.Succeeded -> result.value.refusal
                is WorkResult.NotExecuted -> "重命名未执行，原笔记未改动，请重试"
                is WorkResult.OutcomeUnknown -> "无法确认重命名是否已提交，请刷新列表或重新打开核对"
            })
        }
    }

    fun restorePrevious(id: String, callback: (String?) -> Unit) =
        restorePrevious(id, null, callback)

    fun restorePrevious(note: NoteSummary, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        val revision = note.revision
        if (revision == null) {
            notifyUi { callback("列表中的保存版本已变化，请刷新后再恢复") }
            return
        }
        restorePrevious(note.id, RestoreVersion(revision, note.modified), callback)
    }

    private fun restorePrevious(id: String, expected: RestoreVersion?, callback: (String?) -> Unit) {
        executor.checkOwnerThread()
        if (ownerRetiring || activeNotebook != null || editors.isNotEmpty() || ledger.latest(id) != null) {
            notifyUi { callback("请先关闭并保存该笔记，再恢复上一版本") }; return
        }
        request(Triple(id, expected, io), STORAGE_WORK_BYTES,
            { it.third.restorePrevious(it.first, it.second) },
            { callback("后台队列繁忙，版本恢复未执行，请重试") }) { result ->
            when (result) {
                is WorkResult.Succeeded -> callback(result.value.refusal)
                else -> callback("无法确认版本恢复是否已提交；请返回列表并重新打开核对，核对前不要再次恢复")
            }
        }
    }

    internal fun bindReadingPositionProvider(
        identity: String,
        note: PagedPreviewNotebook,
        viewport: PreviewViewport,
        onLoaded: (() -> Unit)? = null,
    ) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) return
        positionBinding = ReadingPositionBinding(
            identity = identity,
            documentId = note.documentId,
            noteRef = java.lang.ref.WeakReference(note),
            viewportRef = java.lang.ref.WeakReference(viewport),
            onLoaded = onLoaded,
        )
    }

    internal fun unbindReadingPositionProvider(
        identity: String,
        note: PagedPreviewNotebook,
        captureDeferred: Boolean = true,
    ) {
        executor.checkOwnerThread()
        val binding = positionBinding ?: return
        if (binding.identity != identity || binding.documentId != note.documentId) return
        if (captureDeferred) {
            val slot = positionSlots[note.documentId]
            val viewport = binding.viewportRef.get()
            if (slot != null && viewport != null && slot.status != ReadingPositionStatus.CORRUPT &&
                (slot.inFlightWrite != null && slot.dirtyAfterInFlight || slot.needsReload && slot.pendingRetry)
            ) {
                DeferredReadingPositionTarget.captureFrom(note, viewport)?.let { slot.deferredTarget = it }
            }
        }
        positionBinding = null
    }

    internal fun prepareReadingPositionRestoreForNewView(documentId: String) {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) return
        val slot = positionSlots[documentId] ?: return
        if (slot.status == ReadingPositionStatus.READY &&
            slot.pendingRestoreRecord == null &&
            slot.confirmedRecord != null &&
            slot.inFlightWrite == null &&
            !slot.dirtyAfterInFlight &&
            !slot.needsReload
        ) {
            slot.pendingRestoreRecord = slot.confirmedRecord
            slot.restoreSettled = false
        }
    }

    internal fun readingPositionStatus(documentId: String): ReadingPositionStatus {
        executor.checkOwnerThread()
        return positionSlots[documentId]?.status ?: ReadingPositionStatus.UNLOADED
    }

    internal fun confirmedReadingPosition(documentId: String): String? {
        executor.checkOwnerThread()
        return positionSlots[documentId]?.confirmedRecord
    }

    internal fun isReadingPositionRestoreSettled(documentId: String): Boolean {
        executor.checkOwnerThread()
        return positionSlots[documentId]?.restoreSettled == true
    }

    internal fun hasInFlightReadingPositionWork(documentId: String): Boolean {
        executor.checkOwnerThread()
        val slot = positionSlots[documentId] ?: return false
        return slot.status == ReadingPositionStatus.LOADING || slot.inFlightWrite != null
    }

    internal fun hasPendingReadingPositionRetry(documentId: String): Boolean {
        executor.checkOwnerThread()
        val slot = positionSlots[documentId] ?: return false
        return slot.pendingRetry || slot.needsReload || slot.dirtyAfterInFlight
    }

    internal fun tryRestoreReadingPosition(note: PagedPreviewNotebook, viewport: PreviewViewport): Boolean? {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite) return null
        val slot = positionSlots.getOrPut(note.documentId) { ReadingPositionSlot() }
        return when (slot.status) {
            ReadingPositionStatus.UNLOADED -> {
                requestReadingPositionLoad(note.documentId, retryAfterLoad = false)
                null
            }
            ReadingPositionStatus.LOADING -> null
            ReadingPositionStatus.CORRUPT -> {
                slot.pendingRestoreRecord = null
                slot.restoreSettled = true
                false
            }
            ReadingPositionStatus.READY -> {
                if (slot.restoreSettled && slot.pendingRestoreRecord == null) return null
                if (viewport.width !in 1.0..1e7 || viewport.height !in 1.0..1e7 || viewport.scale <= 0.0) return null
                val saved = slot.pendingRestoreRecord
                if (saved == null) {
                    slot.restoreSettled = true
                    return null
                }
                if (note.hasActiveStroke || note.hasPendingStroke) {
                    // Keep the valid record as the future capture baseline without interrupting input.
                    slot.confirmedRecord = saved
                    slot.pendingRestoreRecord = null
                    slot.restoreSettled = true
                    return false
                }
                val restored = PreviewReadingPosition.restore(
                    UnifiedPreviewDatabase.WORKSPACE_ID,
                    note,
                    viewport,
                    saved,
                )
                // Always retain the valid read record as previous for the next capture, even when
                // restore returns false (e.g. deleted page or restored backup).
                slot.confirmedRecord = saved
                slot.pendingRestoreRecord = null
                slot.restoreSettled = true
                restored
            }
        }
    }

    internal fun captureAndSaveReadingPosition(
        note: PagedPreviewNotebook,
        viewport: PreviewViewport,
        allowStaleRebase: Boolean = true,
    ): Boolean {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite || ownerRetiring) return false
        val slot = positionSlots.getOrPut(note.documentId) { ReadingPositionSlot() }
        return when (slot.status) {
            ReadingPositionStatus.CORRUPT -> false
            ReadingPositionStatus.UNLOADED -> {
                val shouldRetry = slot.needsReload || slot.pendingRetry
                if (shouldRetry) {
                    DeferredReadingPositionTarget.captureFrom(note, viewport)?.let { slot.deferredTarget = it }
                    slot.dirtyAfterInFlight = true
                }
                requestReadingPositionLoad(note.documentId, retryAfterLoad = shouldRetry)
                false
            }
            ReadingPositionStatus.LOADING -> {
                if (slot.needsReload || slot.pendingRetry) {
                    slot.dirtyAfterInFlight = true
                    DeferredReadingPositionTarget.captureFrom(note, viewport)?.let { slot.deferredTarget = it }
                }
                false
            }
            ReadingPositionStatus.READY -> {
                if (!slot.restoreSettled) return false
                if (slot.needsReload) {
                    slot.dirtyAfterInFlight = true
                    DeferredReadingPositionTarget.captureFrom(note, viewport)?.let { slot.deferredTarget = it }
                    return requestReadingPositionLoad(note.documentId, retryAfterLoad = true)
                }
                if (slot.inFlightWrite != null) {
                    slot.dirtyAfterInFlight = true
                    DeferredReadingPositionTarget.captureFrom(note, viewport)?.let { slot.deferredTarget = it }
                    return true
                }
                val proposed = PreviewReadingPosition.capture(
                    UnifiedPreviewDatabase.WORKSPACE_ID,
                    note,
                    viewport,
                    previous = slot.confirmedRecord,
                ) ?: return false
                if (!slot.pendingRetry && slot.confirmedRecord != null &&
                    sameReadingPositionCoordinates(slot.confirmedRecord!!, proposed)
                ) {
                    slot.dirtyAfterInFlight = false
                    slot.deferredTarget = null
                    return false
                }
                submitReadingPositionWrite(note.documentId, slot, proposed, allowStaleRebase)
            }
        }
    }

    internal fun retryReadingPosition(documentId: String): Boolean {
        executor.checkOwnerThread()
        if (!useUnifiedSqlite || ownerRetiring) return false
        val slot = positionSlots[documentId] ?: return false
        if (slot.status == ReadingPositionStatus.CORRUPT ||
            slot.status == ReadingPositionStatus.LOADING ||
            slot.inFlightWrite != null
        ) return false
        if (slot.needsReload) {
            return requestReadingPositionLoad(documentId, retryAfterLoad = true)
        }
        if (!slot.pendingRetry && !slot.dirtyAfterInFlight) return false
        return flushCoalescedReadingPosition(documentId, slot, allowStaleRebase = true)
    }

    private fun applyReadingPositionRead(documentId: String, read: ReadingPositionIoRead) {
        val slot = positionSlots.getOrPut(documentId) { ReadingPositionSlot() }
        if (slot.inFlightWrite != null || slot.status == ReadingPositionStatus.LOADING ||
            slot.status == ReadingPositionStatus.CORRUPT
        ) return
        when (read) {
            is ReadingPositionIoRead.Result -> when (val value = read.value) {
                ReadingPositionReadResult.Missing -> {
                    slot.status = ReadingPositionStatus.READY
                    slot.confirmedRecord = null
                    slot.pendingRestoreRecord = null
                    slot.restoreSettled = true
                    slot.needsReload = false
                }
                is ReadingPositionReadResult.Valid -> {
                    slot.status = ReadingPositionStatus.READY
                    slot.confirmedRecord = value.recordText
                    slot.pendingRestoreRecord = value.recordText
                    slot.restoreSettled = false
                    slot.needsReload = false
                }
                ReadingPositionReadResult.Corrupt -> {
                    slot.status = ReadingPositionStatus.CORRUPT
                    slot.pendingRestoreRecord = null
                    slot.restoreSettled = true
                    slot.needsReload = false
                    slot.dirtyAfterInFlight = false
                    slot.deferredTarget = null
                    slot.pendingRetry = false
                    slot.lastAttemptedRecord = null
                }
            }
            ReadingPositionIoRead.Failed -> {
                slot.status = ReadingPositionStatus.UNLOADED
                slot.needsReload = true
                slot.pendingRestoreRecord = null
                slot.restoreSettled = true
            }
        }
    }

    private fun requestReadingPositionLoad(documentId: String, retryAfterLoad: Boolean): Boolean {
        if (!useUnifiedSqlite || ownerRetiring) return false
        val slot = positionSlots.getOrPut(documentId) { ReadingPositionSlot() }
        if (slot.status == ReadingPositionStatus.CORRUPT ||
            slot.status == ReadingPositionStatus.LOADING ||
            slot.inFlightWrite != null
        ) return false
        slot.status = ReadingPositionStatus.LOADING
        request(
            documentId to io,
            READING_POSITION_WORK_BYTES,
            { input -> input.second.loadReadingPositionSafely(input.first) },
            rejected = {
                slot.status = ReadingPositionStatus.UNLOADED
                slot.needsReload = true
            },
        ) { result ->
            when (result) {
                is WorkResult.Succeeded -> when (val read = result.value) {
                    is ReadingPositionIoRead.Result -> when (val value = read.value) {
                        ReadingPositionReadResult.Missing -> {
                            slot.status = ReadingPositionStatus.READY
                            slot.confirmedRecord = null
                            slot.needsReload = false
                            slot.lastAttemptedRecord = null
                            if (retryAfterLoad) {
                                slot.restoreSettled = true
                                slot.pendingRestoreRecord = null
                                if (slot.dirtyAfterInFlight || slot.pendingRetry) {
                                    slot.dirtyAfterInFlight = false
                                    flushCoalescedReadingPosition(documentId, slot, allowStaleRebase = true)
                                }
                            } else {
                                slot.pendingRestoreRecord = null
                                slot.restoreSettled = true
                            }
                        }
                        is ReadingPositionReadResult.Valid -> {
                            slot.status = ReadingPositionStatus.READY
                            slot.confirmedRecord = value.recordText
                            slot.needsReload = false
                            if (retryAfterLoad) {
                                slot.restoreSettled = true
                                slot.pendingRestoreRecord = null
                                val matchedLastAttempt = slot.lastAttemptedRecord != null &&
                                    sameReadingPositionCoordinates(value.recordText, slot.lastAttemptedRecord!!)
                                if (matchedLastAttempt && !slot.dirtyAfterInFlight) {
                                    slot.lastAttemptedRecord = null
                                    slot.pendingRetry = false
                                    slot.deferredTarget = null
                                } else if (slot.dirtyAfterInFlight || slot.pendingRetry) {
                                    slot.lastAttemptedRecord = null
                                    slot.dirtyAfterInFlight = false
                                    flushCoalescedReadingPosition(documentId, slot, allowStaleRebase = true)
                                }
                            } else {
                                slot.pendingRestoreRecord = value.recordText
                                slot.restoreSettled = false
                                positionBinding?.takeIf { it.documentId == documentId }?.onLoaded?.invoke()
                            }
                        }
                        ReadingPositionReadResult.Corrupt -> {
                            slot.status = ReadingPositionStatus.CORRUPT
                            slot.needsReload = false
                            slot.dirtyAfterInFlight = false
                            slot.deferredTarget = null
                            slot.pendingRetry = false
                            slot.lastAttemptedRecord = null
                            slot.pendingRestoreRecord = null
                            slot.restoreSettled = true
                        }
                    }
                    ReadingPositionIoRead.Failed -> {
                        slot.status = ReadingPositionStatus.UNLOADED
                        slot.needsReload = true
                        slot.restoreSettled = true
                    }
                }
                else -> {
                    slot.status = ReadingPositionStatus.UNLOADED
                    slot.needsReload = true
                    slot.restoreSettled = true
                }
            }
        }
        return true
    }

    private fun submitReadingPositionWrite(
        documentId: String,
        slot: ReadingPositionSlot,
        proposed: String,
        allowStaleRebase: Boolean,
    ): Boolean {
        val previousDeferred = slot.deferredTarget
        slot.inFlightWrite = proposed
        slot.lastAttemptedRecord = proposed
        slot.dirtyAfterInFlight = false
        slot.pendingRetry = false
        slot.deferredTarget = null
        request(
            Triple(documentId, proposed, io),
            READING_POSITION_WORK_BYTES,
            { input -> input.third.saveReadingPosition(input.first, input.second) },
            rejected = {
                slot.inFlightWrite = null
                slot.pendingRetry = true
                slot.dirtyAfterInFlight = true
                if (slot.deferredTarget == null) slot.deferredTarget = previousDeferred
            },
        ) { result ->
            when (result) {
                is WorkResult.Succeeded -> {
                    val writeResult = result.value
                    when (writeResult.outcome) {
                        ReadingPositionWriteOutcome.SAVED, ReadingPositionWriteOutcome.REPLAYED -> {
                            slot.confirmedRecord = writeResult.storedRecord ?: proposed
                            slot.inFlightWrite = null
                            slot.lastAttemptedRecord = null
                            slot.needsReload = false
                            slot.pendingRetry = false
                            if (slot.dirtyAfterInFlight) {
                                slot.dirtyAfterInFlight = false
                                flushCoalescedReadingPosition(documentId, slot, allowStaleRebase = true)
                            } else {
                                slot.deferredTarget = null
                            }
                        }
                        ReadingPositionWriteOutcome.REJECTED_CORRUPT_EXISTING -> {
                            slot.status = ReadingPositionStatus.CORRUPT
                            slot.inFlightWrite = null
                            slot.lastAttemptedRecord = null
                            slot.dirtyAfterInFlight = false
                            slot.deferredTarget = null
                            slot.pendingRetry = false
                            slot.needsReload = false
                        }
                        ReadingPositionWriteOutcome.REJECTED_INVALID_OR_STALE -> {
                            val previousConfirmed = slot.confirmedRecord
                            val remoteStored = writeResult.storedRecord
                            slot.inFlightWrite = null
                            slot.lastAttemptedRecord = null
                            slot.pendingRetry = false
                            if (remoteStored != null && PreviewReadingPosition.accepts(
                                    UnifiedPreviewDatabase.WORKSPACE_ID, documentId, remoteStored, remoteStored
                                )
                            ) {
                                slot.confirmedRecord = remoteStored
                                if (allowStaleRebase && slot.dirtyAfterInFlight && remoteStored != previousConfirmed) {
                                    slot.dirtyAfterInFlight = false
                                    flushCoalescedReadingPosition(documentId, slot, allowStaleRebase = false)
                                } else {
                                    slot.dirtyAfterInFlight = false
                                    slot.deferredTarget = null
                                }
                            } else {
                                slot.dirtyAfterInFlight = false
                                slot.deferredTarget = null
                            }
                        }
                    }
                }
                is WorkResult.NotExecuted -> {
                    slot.inFlightWrite = null
                    slot.pendingRetry = true
                    slot.dirtyAfterInFlight = true
                    if (slot.deferredTarget == null) slot.deferredTarget = previousDeferred
                }
                is WorkResult.OutcomeUnknown -> {
                    slot.inFlightWrite = null
                    slot.needsReload = true
                    slot.pendingRetry = true
                    if (slot.deferredTarget == null) slot.deferredTarget = previousDeferred
                    Log.w("NoteCoreStorage", "Reading position write outcome unknown; reload required")
                }
            }
        }
        return true
    }

    private fun flushCoalescedReadingPosition(
        documentId: String,
        slot: ReadingPositionSlot,
        allowStaleRebase: Boolean,
    ): Boolean {
        if (!useUnifiedSqlite || ownerRetiring || slot.status != ReadingPositionStatus.READY ||
            slot.inFlightWrite != null || slot.needsReload
        ) return false
        val binding = positionBinding?.takeIf { it.documentId == documentId }
        val liveNote = binding?.noteRef?.get()
        val liveViewport = binding?.viewportRef?.get()
        val proposed = if (liveNote != null && liveViewport != null && activeNotebook === liveNote) {
            PreviewReadingPosition.capture(
                UnifiedPreviewDatabase.WORKSPACE_ID,
                liveNote,
                liveViewport,
                previous = slot.confirmedRecord,
            )
        } else {
            slot.deferredTarget?.encodeWithPrevious(
                UnifiedPreviewDatabase.WORKSPACE_ID,
                documentId,
                previous = slot.confirmedRecord,
            )
        }
        if (proposed == null) {
            slot.pendingRetry = false
            slot.deferredTarget = null
            return false
        }
        if (slot.confirmedRecord != null && sameReadingPositionCoordinates(slot.confirmedRecord!!, proposed)) {
            slot.pendingRetry = false
            slot.deferredTarget = null
            return false
        }
        return submitReadingPositionWrite(documentId, slot, proposed, allowStaleRebase)
    }

    internal fun saveStates(): List<PreviewSaveState> { executor.checkOwnerThread(); return ledger.states() }
    internal fun stopTestBackend() { executor.stopAccepting() }
    companion object {
        private const val STORAGE_WORK_BYTES = 256L * 1024 * 1024
        private const val READING_POSITION_WORK_BYTES = 16L * 1024L
        private val READ_WORK_BYTES = PagedPreviewCodec.maximumDecodingWorkByteCharge() // Declared parsing/UTF/buffer reservation, not measured heap.
        @Volatile private var instance: NoteStore? = null
        fun get(context: Context): NoteStore {
            check(Looper.myLooper() == Looper.getMainLooper()) { "Android Store requires the main owner thread" }
            return instance ?: synchronized(this) {
                instance ?: NoteStore(context.applicationContext, useUnifiedSqlite = true).also { instance = it }
            }
        }
        internal fun isolated(context: Context, directory: File, beforeInkCompute: () -> Unit = {},
            afterInkNativeClose: () -> Unit = {}, afterInkBufferSubmitted: () -> Unit = {},
            maySettleInkRelease: () -> Boolean = { true }, exportPickerByteLimit: Long = 8L * 1024 * 1024, beforeOpenRead: () -> Unit = {},
            beforeCatalogRead: () -> Unit = {}, catalogResultByteLimit: Long = PreviewCatalogBudget.resultByteLimit,
            observeWriteBoundary: ((PreviewWriteBoundary) -> Unit)? = null, documentBudget: DocumentBudget? = null,
            useSqlite: Boolean = false, useUnifiedSqlite: Boolean = false,
            observeReadingPositionWrite: ((ReadingPositionWriteBoundary) -> Unit)? = null): NoteStore =
            NoteStore(context,directory,beforeInkCompute,afterInkNativeClose,afterInkBufferSubmitted,maySettleInkRelease,exportPickerByteLimit,beforeOpenRead,beforeCatalogRead,catalogResultByteLimit,observeWriteBoundary,documentBudget,useSqlite,useUnifiedSqlite,observeReadingPositionWrite)
    }
}
