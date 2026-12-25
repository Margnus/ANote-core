package dev.notecore.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*
import dev.notecore.app.storage.ContentAddressedImageStore
import dev.notecore.canvas.prototype.BrushKind
import dev.notecore.document.*
import dev.notecore.storage.FolderFilter
import dev.notecore.storage.FolderRowSummary
import dev.notecore.storage.LibraryDocumentSort
import dev.notecore.storage.TrashPurgeSnapshot
import dev.notecore.storage.TrashedFolderGroupSummary
import java.io.File

internal object PageJumpRules {
    fun index(input: String?, pageCount: Int): Int? {
        if (pageCount <= 0) return null
        val pageNumber = input?.trim()?.toIntOrNull() ?: return null
        if (pageNumber !in 1..pageCount) return null
        return pageNumber - 1
    }
}

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var store: NoteStore
    private val editorIdentity = java.util.UUID.randomUUID().toString()
    private val editorObserver = EditorObserver { refreshPresentation() }
    private var lastPresentation: EditorPresentation? = null
    private var exportRequestCode: Int? = null
    private var exportPickerSession: String? = null
    private var importRequestCode: Int? = null
    private var importPickerSession: String? = null
    private var notebook: PagedPreviewNotebook? = null
    private var canvas: InkCanvasView? = null
    private var textBoxOverlay: TextBoxOverlayView? = null
    private val imageStore by lazy { ContentAddressedImageStore(File(filesDir, "preview-notes")) }
    private val imagePickerRequestCode = 900
    private var status: TextView? = null
    private var titleView: TextView? = null
    private var undoButton: Button? = null
    private var redoButton: Button? = null
    private var readOnlyButton: Button? = null
    private var pageLabel: Button? = null
    private var previousPage: Button? = null
    private var nextPage: Button? = null
    private var pageStrip: PageThumbnailStrip? = null
    private var pageStripScroll: HorizontalScrollView? = null
    private var viewGeneration = 0L
    private var libraryScope = NoteListScope.ACTIVE
    private var libraryQuery = ""
    private var libraryFolderFilter: FolderFilter = FolderFilter.Any
    private var libraryFavoritesOnly = false
    private var librarySort = LibraryDocumentSort.UPDATED_DESC
    private var libraryViewMode = LibraryViewMode.LIST
    private var libraryFolders: List<FolderRowSummary> = emptyList()

    private enum class LibraryViewMode(val storageKey: String) {
        LIST("list"),
        GRID("grid");

        companion object {
            fun fromStorage(raw: String?): LibraryViewMode =
                entries.firstOrNull { it.storageKey == raw } ?: LIST
        }
    }

    private fun loadLibraryViewMode(): LibraryViewMode =
        LibraryViewMode.fromStorage(
            getSharedPreferences("notecore-preview-library", MODE_PRIVATE).getString("view_mode_v1", null)
        )

    private fun saveLibraryViewMode(mode: LibraryViewMode) {
        getSharedPreferences("notecore-preview-library", MODE_PRIVATE)
            .edit().putString("view_mode_v1", mode.storageKey).apply()
    }
    private val readingPositionDebounceMs = 350L
    private val readingPositionHandler = Handler(Looper.getMainLooper())
    private var readingPositionDirty = false
    private val readingPositionCaptureRunnable = Runnable { commitReadingPosition(force = false) }
    private val navy = 0xff253247.toInt()
    private val penPreferences by lazy { PenSlotPreferences(this) }
    private var penState = PenSlotRules.defaults()
    private val penSlotButtons = mutableListOf<Button>()
    private var highlighterButton: Button? = null
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = NoteStore.get(this)
        libraryViewMode = loadLibraryViewMode()
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xfff6f8fb.toInt()) }
        setContentView(root)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            val lightBars = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(lightBars, lightBars)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                if (notebook != null) leaveEditor() else finish()
            }
        }
        exportRequestCode = savedInstanceState?.getInt("exportRequest", -1)?.takeIf { it in 1000..65535 }
        exportPickerSession = savedInstanceState?.getString("exportSession")
        importRequestCode = savedInstanceState?.getInt("importRequest", -1)?.takeIf { it in 1000..65535 }
        importPickerSession = savedInstanceState?.getString("importSession")
        val id = savedInstanceState?.getString("document") ?: store.activeDocumentId
        if (id == null) library() else open(id)
    }
    private fun text(value: String, size: Float = 16f) = TextView(this).apply {
        text = value; textSize = size; setTextColor(navy); gravity = Gravity.CENTER_VERTICAL
    }
    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; textSize = 14f; minHeight = dp(44); minimumWidth = dp(58); minWidth = dp(58)
        setPadding(dp(12), 0, dp(12), 0)
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(0xff9aa7b7.toInt(), navy)))
        elevation = 0f; stateListAnimator = null
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0xffe9eff6.toInt()) }
        backgroundTintList = ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
            intArrayOf(0xfff0f3f7.toInt(), 0xffdce7f7.toInt(), 0xffe9eff6.toInt()))
        layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply { marginEnd = dp(6) }
        setOnClickListener { action() }
    }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(4)) }
    private fun applyActivePen() {
        val slot = penState.slots[penState.activeIndex]
        canvas?.let { view ->
            view.cancelInk()
            view.penKind = slot.kind
            view.penColor = slot.argb
            view.penWidth = slot.width
        }
    }
    private fun refreshPenControls() {
        penSlotButtons.forEachIndexed { index, button ->
            val slot = penState.slots[index]
            val active = index == penState.activeIndex
            button.text = (if (slot.kind == BrushKind.HIGHLIGHTER) "荧" else "") + (index + 1) + if (active) "✓" else ""
            button.contentDescription = "笔槽${index + 1}" + if (active) "，当前" else ""
            button.setTextColor(slot.argb)
        }
        highlighterButton?.text = if (penState.slots[penState.activeIndex].kind == BrushKind.HIGHLIGHTER) "荧光笔✓" else "荧光笔"
    }
    private fun commitPenState(next: PenSlotState?) {
        if (next == null) return
        penState = next
        penPreferences.save(next)
        applyActivePen()
        refreshPenControls()
    }
    private fun library() {
        cancelScheduledReadingPositionCapture()
        notebook?.let {
            store.unbindReadingPositionProvider(editorIdentity, it, captureDeferred = false)
            store.forgetEditor(it, editorIdentity)
        }
        lastPresentation = null
        viewGeneration++; val generation = viewGeneration
        notebook = null; canvas = null; textBoxOverlay = null; status = null; root.removeAllViews()
        // API 26 otherwise focuses search on launch and the IME can hide the entire list.
        val heading = text("NoteCore", 30f).apply {
            setPadding(dp(24), dp(20), dp(24), dp(4))
            isFocusableInTouchMode = true
        }
        root.addView(heading)
        heading.requestFocus()
        root.addView(text("离线手写 · 内部 Alpha", 14f).apply { setPadding(dp(24), 0, dp(24), dp(16)) })
        root.addView(button("新建笔记") {
            libraryScope = NoteListScope.ACTIVE; libraryQuery = ""
            libraryFolderFilter = FolderFilter.Any; libraryFavoritesOnly = false
            val note = store.createForEditor()
            if (note == null) showError("其他窗口正在编辑，或原笔记尚待保存，请完成后重试")
            else { editor(note); save() }
        }, LinearLayout.LayoutParams(-1, dp(56)).apply { setMargins(dp(20), 0, dp(20), dp(12)) })
        root.addView(button("导入备份") { importBackup() }, LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(20), 0, dp(20), dp(8)) })
        root.addView(button("PDF 笔记（internal）") { startActivity(Intent(this, PdfLibraryActivity::class.java)) },
            LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(20), 0, dp(20), dp(8)) })
        val searchField = EditText(this).apply {
            hint = "搜索当前范围的标题"; setSingleLine(true); setText(libraryQuery)
            setPadding(dp(12), 0, dp(12), 0)
        }
        root.addView(searchField, LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(20), 0, dp(20), dp(8)) })
        val libraryTools = row()
        libraryTools.addView(button("搜索") {
            libraryQuery = searchField.text.toString(); library()
        })
        libraryTools.addView(button("清除搜索") {
            libraryQuery = ""; library()
        })
        libraryTools.addView(button(if (libraryScope == NoteListScope.ACTIVE) "回收站" else "返回笔记") {
            libraryScope = if (libraryScope == NoteListScope.ACTIVE) NoteListScope.TRASH else NoteListScope.ACTIVE
            libraryQuery = ""; library()
        })
        if (store.libraryOrganizationEnabled && libraryScope == NoteListScope.TRASH) {
            libraryTools.addView(button("清空回收站") {
                confirmEmptyTrash(generation)
            })
        }
        root.addView(libraryTools)
        val orgNavContainer = if (store.libraryOrganizationEnabled && libraryScope == NoteListScope.ACTIVE) {
            val orgTools = row()
            orgTools.addView(button(if (libraryFolderFilter == FolderFilter.Any && !libraryFavoritesOnly) "全部✓" else "全部") {
                libraryFolderFilter = FolderFilter.Any
                libraryFavoritesOnly = false
                library()
            })
            orgTools.addView(button(if (libraryFolderFilter == FolderFilter.RootOnly) "未归档✓" else "未归档") {
                libraryFolderFilter = FolderFilter.RootOnly
                library()
            })
            orgTools.addView(button(if (libraryFavoritesOnly) "收藏✓" else "收藏") {
                libraryFavoritesOnly = !libraryFavoritesOnly
                library()
            })
            orgTools.addView(button(if (librarySort == LibraryDocumentSort.UPDATED_DESC) "排序：最新" else "排序：标题↑") {
                librarySort = if (librarySort == LibraryDocumentSort.UPDATED_DESC) {
                    LibraryDocumentSort.TITLE_ASC
                } else {
                    LibraryDocumentSort.UPDATED_DESC
                }
                library()
            })
            orgTools.addView(button(if (libraryViewMode == LibraryViewMode.LIST) "视图：列表" else "视图：网格") {
                libraryViewMode = if (libraryViewMode == LibraryViewMode.LIST) {
                    LibraryViewMode.GRID
                } else {
                    LibraryViewMode.LIST
                }
                saveLibraryViewMode(libraryViewMode)
                library()
            })
            orgTools.addView(button("新建目录") {
                showCreateFolderDialog((libraryFolderFilter as? FolderFilter.InFolder)?.folderId, generation)
            })
            root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(orgTools) })
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { root.addView(it) }
        } else null
        status = text("", 13f).apply { setPadding(dp(20), 0, dp(20), dp(8)) }
        root.addView(status)
        val retry = button(getString(R.string.retry_note_list), ::library).apply { visibility = View.GONE }
        root.addView(retry, LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(20), 0, dp(20), dp(12)) })
        val trashedFoldersContainer = if (store.libraryOrganizationEnabled && libraryScope == NoteListScope.TRASH) {
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { root.addView(it) }
        } else null
        val searchFoldersContainer = if (store.libraryOrganizationEnabled && libraryScope == NoteListScope.ACTIVE) {
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { root.addView(it) }
        } else null
        var trashedFolderGroups: List<TrashedFolderGroupSummary> = emptyList()
        var matchedSearchFolders: List<FolderRowSummary> = emptyList()
        var lastListFailure: String? = null
        val frame = FrameLayout(this)
        val list: android.widget.AbsListView = if (libraryViewMode == LibraryViewMode.GRID) {
            android.widget.GridView(this).apply {
                numColumns = 2
                horizontalSpacing = dp(10)
                verticalSpacing = dp(10)
                setPadding(dp(20), 0, dp(20), dp(20)); clipToPadding = false
            }
        } else {
            ListView(this).apply {
                setPadding(dp(20), 0, dp(20), dp(20)); clipToPadding = false
                divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT); dividerHeight = dp(10)
            }
        }
        val empty = text("正在读取笔记…", 16f).apply {
            gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        frame.addView(list, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        list.emptyView = empty
        val adapter = NoteListAdapter(dp(88), { button("", {}) }, ::open, ::showNoteActions) { folderId ->
            if (store.libraryOrganizationEnabled && libraryScope == NoteListScope.ACTIVE && libraryFolderFilter == FolderFilter.Any) {
                folderId?.let { id -> libraryFolders.firstOrNull { it.id == id }?.name }
            } else null
        }
        list.adapter = adapter
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        fun updateEmptyText() {
            empty.text = when {
                lastListFailure != null -> "暂时无法读取笔记，请稍后重试。"
                libraryScope == NoteListScope.TRASH && trashedFolderGroups.isNotEmpty() ->
                    "回收站中仅有已回收目录，请点击上方目录整体恢复。"
                libraryScope == NoteListScope.TRASH -> "回收站是空的。"
                libraryQuery.trim().isNotEmpty() && matchedSearchFolders.isNotEmpty() ->
                    "没有匹配标题的笔记（已命中 ${matchedSearchFolders.size} 个目录）。"
                libraryQuery.trim().isNotEmpty() -> "没有匹配标题的笔记。"
                libraryFavoritesOnly -> "当前范围内没有收藏的笔记。"
                libraryFolderFilter is FolderFilter.InFolder -> "此目录暂无笔记。"
                libraryFolderFilter == FolderFilter.RootOnly -> "没有未归档的笔记。"
                else -> "还没有笔记，写下第一个想法。"
            }
        }
        fun refreshSearchFolderHits() {
            val container = searchFoldersContainer ?: return
            matchedSearchFolders = matchingSearchFolders(
                query = libraryQuery,
                scope = libraryScope,
                folderFilter = libraryFolderFilter,
                favoritesOnly = libraryFavoritesOnly,
                folders = libraryFolders,
            )
            renderSearchFolderHits(container, matchedSearchFolders, generation)
            updateEmptyText()
        }
        if (trashedFoldersContainer != null) {
            store.listTrashedFolderGroups { groups, groupFailure ->
                if (!isCurrentLibraryView(generation)) return@listTrashedFolderGroups
                if (groupFailure != null) {
                    showError(groupFailure)
                    return@listTrashedFolderGroups
                }
                trashedFolderGroups = groups
                renderTrashedFolderGroups(trashedFoldersContainer, groups, generation)
                updateEmptyText()
            }
        }
        if (orgNavContainer != null) {
            renderFolderNavigation(orgNavContainer, generation)
            refreshSearchFolderHits()
            store.listFolders(FolderFilter.Any) { folders, folderFailure ->
                if (!isCurrentLibraryView(generation)) return@listFolders
                if (folderFailure != null) {
                    showError(folderFailure)
                    return@listFolders
                }
                libraryFolders = folders
                val currentFolder = libraryFolderFilter as? FolderFilter.InFolder
                if (currentFolder != null && folders.none { it.id == currentFolder.folderId }) {
                    libraryFolderFilter = FolderFilter.Any
                    refreshLibraryAfterStorageAck(generation)
                    return@listFolders
                }
                renderFolderNavigation(orgNavContainer, generation)
                refreshSearchFolderHits()
                adapter.notifyDataSetChanged()
            }
        }
        val activeFilter = if (libraryScope == NoteListScope.TRASH) {
            NoteLibraryFilter(libraryScope, libraryQuery, FolderFilter.Any, false, librarySort)
        } else {
            NoteLibraryFilter(libraryScope, libraryQuery, libraryFolderFilter, libraryFavoritesOnly, librarySort)
        }
        store.list(activeFilter) { notes, failure ->
            if (generation != viewGeneration || isFinishing || isDestroyed) return@list
            lastListFailure = failure
            updateEmptyText()
            adapter.replace(notes)
            retry.visibility = if (failure == null) View.GONE else View.VISIBLE
            failure?.let(::showError)
        }
    }

    private fun renderFolderNavigation(container: LinearLayout, generation: Long) {
        container.removeAllViews()
        val byId = libraryFolders.associateBy { it.id }
        val activeFolder = (libraryFolderFilter as? FolderFilter.InFolder)?.let { byId[it.folderId] }
        if (activeFolder != null) {
            val header = row()
            header.addView(button("上级") {
                if (!isCurrentLibraryView(generation)) return@button
                libraryFolderFilter = activeFolder.parentId?.let(FolderFilter::InFolder) ?: FolderFilter.Any
                library()
            })
            header.addView(text("目录：${folderPath(activeFolder.id)}", 13f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(dp(4), 0, dp(8), 0)
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
            header.addView(button("管理目录") {
                if (!isCurrentLibraryView(generation)) return@button
                showFolderActions(activeFolder, generation)
            })
            container.addView(header)
        }
        val parentId = (libraryFolderFilter as? FolderFilter.InFolder)?.folderId
        val children = libraryFolders.filter { it.parentId == parentId }
        if (children.isNotEmpty()) {
            val chipRow = row()
            for (folder in children) {
                val chip = button(folder.name) {
                    if (!isCurrentLibraryView(generation)) return@button
                    libraryFolderFilter = FolderFilter.InFolder(folder.id)
                    library()
                }
                chip.setOnLongClickListener {
                    if (!isCurrentLibraryView(generation)) return@setOnLongClickListener true
                    showFolderActions(folder, generation)
                    true
                }
                chipRow.addView(chip)
            }
            container.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipRow)
            })
        }
    }

    private fun folderPath(folderId: String, folders: List<FolderRowSummary> = libraryFolders): String {
        val byId = folders.associateBy { it.id }
        val parts = ArrayList<String>()
        val visited = HashSet<String>()
        var current: FolderRowSummary? = byId[folderId]
        while (current != null && visited.add(current.id) && visited.size <= folders.size) {
            parts.add(current.name)
            current = current.parentId?.let { byId[it] }
        }
        return parts.asReversed().joinToString(" / ")
    }

    private fun folderAndDescendantIds(rootId: String, folders: List<FolderRowSummary>): Set<String> {
        val childrenByParent = folders.groupBy { it.parentId }
        val excluded = HashSet<String>()
        val queue = ArrayDeque<String>()
        excluded.add(rootId)
        queue.addLast(rootId)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (child in childrenByParent[current].orEmpty()) {
                if (excluded.add(child.id)) queue.addLast(child.id)
            }
        }
        return excluded
    }

    private fun isCurrentLibraryView(generation: Long): Boolean =
        generation == viewGeneration && !isFinishing && !isDestroyed

    internal fun receiveLibraryStorageResult(generation: Long, failure: String?, onSuccess: () -> Unit) {
        if (!isCurrentLibraryView(generation)) return
        if (failure != null) showError(failure) else onSuccess()
    }

    private fun refreshLibraryAfterStorageAck(generation: Long) {
        // A full-size request retains its executor reservation until this result callback returns.
        // Post the follow-up query after ACK removal instead of rejecting it for transient byte capacity.
        root.post {
            if (isCurrentLibraryView(generation)) library()
        }
    }

    private fun showNoteActions(note: NoteSummary) {
        val generation = viewGeneration
        if (note.deletedAt != null) {
            AlertDialog.Builder(this).setTitle(note.title).setItems(arrayOf("恢复到笔记列表")) { _, _ ->
                if (!isCurrentLibraryView(generation)) return@setItems
                store.setTrashed(note.id, false) { failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            }.show()
            return
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            "重命名" to { renameLibraryNote(note, generation) },
            "移到回收站" to {
                AlertDialog.Builder(this).setTitle("移到回收站？")
                    .setMessage("检查点会保留并可从回收站恢复；已导出的备份不受影响。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("移到回收站") { _, _ ->
                        if (!isCurrentLibraryView(generation)) return@setPositiveButton
                        store.setTrashed(note.id, true) { failure ->
                            receiveLibraryStorageResult(generation, failure) {
                                refreshLibraryAfterStorageAck(generation)
                            }
                        }
                    }.show()
            },
        )
        if (store.libraryOrganizationEnabled) {
            val nextFavorite = !note.favorite
            actions.add((if (note.favorite) "取消收藏" else "收藏") to {
                store.setFavorite(note.id, nextFavorite) { failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            })
            actions.add("移动到目录" to { showMoveDocumentDialog(note, generation) })
        }
        if (note.hasPrevious) {
            actions.add("恢复上一保存版本" to {
                AlertDialog.Builder(this).setTitle("恢复上一保存版本？")
                    .setMessage("将用更早的完整保存替换当前内容；当前内容会成为新的上一版本。请先关闭该笔记。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认恢复") { _, _ ->
                        if (!isCurrentLibraryView(generation)) return@setPositiveButton
                        store.restorePrevious(note) { failure ->
                            receiveLibraryStorageResult(generation, failure) {
                                Toast.makeText(this, "已恢复上一保存版本", Toast.LENGTH_LONG).show()
                                refreshLibraryAfterStorageAck(generation)
                            }
                        }
                    }.show()
            })
        }
        AlertDialog.Builder(this).setTitle(note.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, index ->
                if (!isCurrentLibraryView(generation)) return@setItems
                actions.getOrNull(index)?.second?.invoke()
            }.show()
    }

    private fun showMoveDocumentDialog(note: NoteSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        store.listFolders(FolderFilter.Any) { folders, failure ->
            if (!isCurrentLibraryView(generation)) return@listFolders
            if (failure != null) {
                showError(failure)
                return@listFolders
            }
            libraryFolders = folders
            val options = ArrayList<Pair<String, String?>>()
            options.add((if (note.folderId == null) "根目录（未归档 · 当前）" else "根目录（未归档）") to null)
            for (folder in folders) {
                val label = folderPath(folder.id, folders) + if (note.folderId == folder.id) "（当前）" else ""
                options.add(label to folder.id)
            }
            AlertDialog.Builder(this).setTitle("移动「${note.title}」到目录")
                .setItems(options.map { it.first }.toTypedArray()) { _, index ->
                    if (!isCurrentLibraryView(generation)) return@setItems
                    val targetFolderId = options.getOrNull(index)?.second ?: if (index == 0) null else return@setItems
                    store.moveDocumentToFolder(note.id, targetFolderId) { moveFailure ->
                        receiveLibraryStorageResult(generation, moveFailure) {
                            refreshLibraryAfterStorageAck(generation)
                        }
                    }
                }.setNegativeButton("取消", null).show()
        }
    }

    private fun showCreateFolderDialog(parentId: String?, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        val field = EditText(this).apply { hint = "输入目录名称"; maxLines = 1 }
        AlertDialog.Builder(this).setTitle(if (parentId == null) "新建目录" else "新建子目录")
            .setView(field).setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                if (!isCurrentLibraryView(generation)) return@setPositiveButton
                store.createFolder(field.text.toString().trim(), parentId) { _, failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            }.show()
    }

    private fun showFolderActions(folder: FolderRowSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        val actions = listOf(
            "新建子目录" to { showCreateFolderDialog(folder.id, generation) },
            "重命名目录" to { showRenameFolderDialog(folder, generation) },
            "移动目录" to { showMoveFolderDialog(folder, generation) },
            "移入回收站（含子目录与笔记）" to { showTrashFolderTreeDialog(folder, generation) },
            "删除空目录" to { showDeleteEmptyFolderDialog(folder, generation) },
        )
        AlertDialog.Builder(this).setTitle("目录：${folder.name}")
            .setItems(actions.map { it.first }.toTypedArray()) { _, index ->
                if (!isCurrentLibraryView(generation)) return@setItems
                actions.getOrNull(index)?.second?.invoke()
            }.show()
    }

    private fun foldAsciiLowercase(value: String): String = buildString(value.length) {
        for (ch in value) {
            append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
        }
    }

    private fun matchingSearchFolders(
        query: String,
        scope: NoteListScope,
        folderFilter: FolderFilter,
        favoritesOnly: Boolean,
        folders: List<FolderRowSummary>,
    ): List<FolderRowSummary> {
        if (scope == NoteListScope.TRASH || favoritesOnly || query.length > 120) return emptyList()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val needle = foldAsciiLowercase(trimmed)
        val candidates = when (folderFilter) {
            FolderFilter.Any -> folders
            FolderFilter.RootOnly -> return emptyList()
            is FolderFilter.InFolder -> {
                val childrenByParent = folders.groupBy { it.parentId }
                val descendants = ArrayList<FolderRowSummary>()
                val visited = HashSet<String>()
                val queue = ArrayDeque<String>()
                visited.add(folderFilter.folderId)
                queue.addLast(folderFilter.folderId)
                while (queue.isNotEmpty()) {
                    val id = queue.removeFirst()
                    for (child in childrenByParent[id].orEmpty()) {
                        if (visited.add(child.id)) {
                            descendants.add(child)
                            queue.addLast(child.id)
                        }
                    }
                }
                descendants
            }
        }
        return candidates
            .filter { it.deletedAt == null && foldAsciiLowercase(it.name).contains(needle) }
            .sortedWith(compareBy<FolderRowSummary>({ it.name }, { it.id }))
    }

    private fun renderSearchFolderHits(
        container: LinearLayout,
        hits: List<FolderRowSummary>,
        generation: Long,
    ) {
        container.removeAllViews()
        if (hits.isEmpty()) return
        container.addView(text("匹配目录（点击打开）", 13f).apply {
            setPadding(dp(20), dp(4), dp(20), dp(4))
        })
        for (folder in hits) {
            val label = if (folder.parentId == null) "目录命中：${folder.name}" else "目录命中：${folderPath(folder.id)}"
            container.addView(button(label) {
                if (!isCurrentLibraryView(generation)) return@button
                libraryFolderFilter = FolderFilter.InFolder(folder.id)
                libraryFavoritesOnly = false
                libraryQuery = ""
                library()
            }, LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(20), 0, dp(20), dp(6)) })
        }
    }

    private fun confirmEmptyTrash(generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        store.inspectTrashPurge { snapshot, failure ->
            if (!isCurrentLibraryView(generation)) return@inspectTrashPurge
            if (failure != null) {
                showError(failure)
                return@inspectTrashPurge
            }
            if (snapshot == null || snapshot.isEmpty) {
                showError("回收站是空的，无需清空")
                return@inspectTrashPurge
            }
            val message = buildTrashPurgeImpactMessage(snapshot)
            AlertDialog.Builder(this)
                .setTitle("清空回收站")
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认永久清空") { _, _ ->
                    if (!isCurrentLibraryView(generation)) return@setPositiveButton
                    store.purgeTrash(snapshot.snapshotToken) { purged, purgeFailure ->
                        if (!isCurrentLibraryView(generation)) return@purgeTrash
                        if (purgeFailure != null || purged == null) {
                            showError(purgeFailure ?: "清空回收站失败")
                            refreshLibraryAfterStorageAck(generation)
                            return@purgeTrash
                        }
                        refreshLibraryAfterStorageAck(generation)
                        status?.text = "已清空回收站：${purged.purgedFolderIds.size} 个目录、${purged.purgedDocumentIds.size} 份文档"
                    }
                }
                .show()
        }
    }

    private fun buildTrashPurgeImpactMessage(snapshot: TrashPurgeSnapshot): String = buildString {
        append("将永久删除以下回收站内容：\n")
        append("• 文件夹：").append(snapshot.folderCount).append(" 个（")
            .append(snapshot.folderGroupCount).append(" 个回收目录组")
        if (snapshot.emptyFolderGroupCount > 0) {
            append("，含 ").append(snapshot.emptyFolderGroupCount).append(" 个空目录组")
        }
        append("）\n")
        append("• 笔记与文档：").append(snapshot.documentCount).append(" 份（手写笔记 ")
            .append(snapshot.pagedNoteCount).append(" 份、PDF ").append(snapshot.pdfDocumentCount).append(" 份）\n")
        if (snapshot.folderGroups.isNotEmpty()) {
            val previewGroups = snapshot.folderGroups.take(5).joinToString("、") { it.rootFolder.name }
            append("• 涉及目录组：").append(previewGroups)
            if (snapshot.folderGroups.size > 5) append(" 等共 ").append(snapshot.folderGroups.size).append(" 组")
            append('\n')
        }
        if (snapshot.trashedDocuments.isNotEmpty()) {
            val previewDocs = snapshot.trashedDocuments.take(5).joinToString("、") { it.title }
            append("• 涉及文档：").append(previewDocs)
            if (snapshot.trashedDocuments.size > 5) append(" 等共 ").append(snapshot.trashedDocuments.size).append(" 份")
            append('\n')
        }
        append("\n永久清空后无法从回收站恢复；历史备份与底层资源仍受安全回收策略保护。")
    }

    private fun renderTrashedFolderGroups(
        container: LinearLayout,
        groups: List<TrashedFolderGroupSummary>,
        generation: Long,
    ) {
        container.removeAllViews()
        if (groups.isEmpty()) return
        container.addView(text("已回收目录（点击整体恢复）", 13f).apply {
            setPadding(dp(20), dp(4), dp(20), dp(4))
        })
        for (group in groups) {
            val label = "恢复目录：${group.rootFolder.name}（${group.folders.size} 目录 · ${group.documentIds.size} 笔记）"
            container.addView(button(label) {
                if (!isCurrentLibraryView(generation)) return@button
                showRestoreFolderTreeDialog(group, generation)
            }, LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(20), 0, dp(20), dp(6)) })
        }
    }

    private fun showTrashFolderTreeDialog(folder: FolderRowSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        AlertDialog.Builder(this).setTitle("移入回收站？")
            .setMessage("将「${folder.name}」及其全部子目录与活动笔记整树移入回收站，可在回收站整体恢复；正文与备份均保留。")
            .setNegativeButton("取消", null)
            .setPositiveButton("移入回收站") { _, _ ->
                if (!isCurrentLibraryView(generation)) return@setPositiveButton
                store.trashFolderTree(folder.id) { group, failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        val trashedIds = group?.folders?.map { it.id }?.toSet().orEmpty() + folder.id
                        val currentFolder = libraryFolderFilter as? FolderFilter.InFolder
                        if (currentFolder != null && currentFolder.folderId in trashedIds) {
                            libraryFolderFilter = folder.parentId?.let(FolderFilter::InFolder) ?: FolderFilter.Any
                        }
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            }.show()
    }

    private fun showRestoreFolderTreeDialog(group: TrashedFolderGroupSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        AlertDialog.Builder(this).setTitle("整体恢复目录？")
            .setMessage("将恢复「${group.rootFolder.name}」（共 ${group.folders.size} 个目录、${group.documentIds.size} 篇笔记）；若原上级目录已不在，将恢复到根目录。")
            .setNegativeButton("取消", null)
            .setPositiveButton("整体恢复") { _, _ ->
                if (!isCurrentLibraryView(generation)) return@setPositiveButton
                store.restoreFolderTree(group.rootFolder.id) { restored, failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        val suffix = if (restored?.fellBackToRoot == true) "（原上级已不在，已恢复到根目录）" else ""
                        Toast.makeText(this, "已整体恢复目录「${group.rootFolder.name}」$suffix", Toast.LENGTH_LONG).show()
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            }.show()
    }

    private fun showRenameFolderDialog(folder: FolderRowSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        val field = EditText(this).apply { setText(folder.name); selectAll(); maxLines = 1 }
        AlertDialog.Builder(this).setTitle("重命名目录").setView(field).setNegativeButton("取消", null)
            .setPositiveButton("完成") { _, _ ->
                if (!isCurrentLibraryView(generation)) return@setPositiveButton
                store.renameFolder(folder.id, field.text.toString().trim()) { failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            }.show()
    }

    private fun showMoveFolderDialog(folder: FolderRowSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        store.listFolders(FolderFilter.Any) { folders, failure ->
            if (!isCurrentLibraryView(generation)) return@listFolders
            if (failure != null) {
                showError(failure)
                return@listFolders
            }
            libraryFolders = folders
            val excluded = folderAndDescendantIds(folder.id, folders)
            val options = ArrayList<Pair<String, String?>>()
            options.add((if (folder.parentId == null) "根目录（当前上级）" else "根目录") to null)
            for (candidate in folders) {
                if (candidate.id in excluded) continue
                val suffix = if (folder.parentId == candidate.id) "（当前上级）" else ""
                options.add(folderPath(candidate.id, folders) + suffix to candidate.id)
            }
            AlertDialog.Builder(this).setTitle("移动目录「${folder.name}」到")
                .setItems(options.map { it.first }.toTypedArray()) { _, index ->
                    if (!isCurrentLibraryView(generation)) return@setItems
                    val targetParentId = options.getOrNull(index)?.second ?: if (index == 0) null else return@setItems
                    store.moveFolder(folder.id, targetParentId) { moveFailure ->
                        receiveLibraryStorageResult(generation, moveFailure) {
                            refreshLibraryAfterStorageAck(generation)
                        }
                    }
                }.setNegativeButton("取消", null).show()
        }
    }

    private fun showDeleteEmptyFolderDialog(folder: FolderRowSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        AlertDialog.Builder(this).setTitle("删除空目录？")
            .setMessage("仅当目录不含子目录与任何笔记（含回收站中的笔记）时可删除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                if (!isCurrentLibraryView(generation)) return@setPositiveButton
                store.deleteEmptyFolder(folder.id) { failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        if (libraryFolderFilter == FolderFilter.InFolder(folder.id)) {
                            libraryFolderFilter = folder.parentId?.let(FolderFilter::InFolder) ?: FolderFilter.Any
                        }
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            }.show()
    }

    private fun renameLibraryNote(note: NoteSummary, generation: Long) {
        if (!isCurrentLibraryView(generation)) return
        val field = EditText(this).apply { setText(note.title); selectAll(); maxLines = 1 }
        AlertDialog.Builder(this).setTitle("笔记名称").setView(field).setNegativeButton("取消", null)
            .setPositiveButton("完成") { _, _ ->
                if (!isCurrentLibraryView(generation)) return@setPositiveButton
                store.renameStored(note.id, field.text.toString()) { failure ->
                    receiveLibraryStorageResult(generation, failure) {
                        refreshLibraryAfterStorageAck(generation)
                    }
                }
            }.show()
    }

    private fun open(id: String) {
        viewGeneration++; val generation = viewGeneration
        root.removeAllViews(); root.addView(text("正在打开…").apply { setPadding(dp(24), dp(24), 0, 0) })
        store.open(id, isRequested = { generation == viewGeneration && !isFinishing && !isDestroyed }) { note, failure ->
            val adoption = note?.let(store::adoptForEditor)
            val adopted = adoption?.notebook
            if (adopted != null) { editor(adopted); failure?.let(::showError) }
            else { library(); showError(adoption?.failure?.adoptionMessage() ?: failure ?: "其他窗口正在编辑，或原笔记尚待保存，请重试") }
        }
    }
    private fun editor(note: PagedPreviewNotebook) {
        if (!store.attachEditor(note, editorIdentity, editorObserver)) { library(); showError("编辑窗口已满或会话已切换，请返回后重试"); return }
        lastPresentation = null
        viewGeneration++; notebook = note; root.removeAllViews()
        penState = penPreferences.load(); penSlotButtons.clear(); highlighterButton = null
        val header = row()
        header.addView(button("返回") { leaveEditor() })
        titleView = text(note.title, 18f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(8), 0, dp(8), 0); setOnClickListener { rename() } }
        header.addView(titleView, LinearLayout.LayoutParams(0, dp(48), 1f))
        header.addView(button("保存") { store.retryRetainedWrites(); store.retryReadingPosition(note.documentId); save() })
        header.addView(button("导出") { exportBackup() }); root.addView(header)
        val tools = row()
        undoButton = button("撤销") {
            onEditAccepted(note.edit(PreviewEdit.Undo)) { canvas?.refreshPage(); save(); updateControls() }
        }
        redoButton = button("重做") {
            onEditAccepted(note.edit(PreviewEdit.Redo)) { canvas?.refreshPage(); save(); updateControls() }
        }
        tools.addView(undoButton); tools.addView(redoButton)
        val toolNames = listOf("钢笔" to InkTool.PEN, "橡皮" to InkTool.ERASER, "套索" to InkTool.LASSO, "文本" to InkTool.TEXT, "图片" to InkTool.IMAGE)
        val toolButtonViews = mutableListOf<Button>()
        toolNames.forEach { (name, value) ->
            val b = button(if (value == InkTool.PEN) "$name✓" else name) {}
            b.setOnClickListener {
                if (value != InkTool.TEXT && textBoxOverlay?.isOpen == true) {
                    if (textBoxOverlay?.commitAndClose(forceFinish = true) != true) return@setOnClickListener
                }
                canvas?.cancelInk()
                canvas?.tool = value
                toolButtonViews.forEachIndexed { index, view ->
                    view.text = toolNames[index].first + if (toolNames[index].second == value) "✓" else ""
                }
            }
            toolButtonViews.add(b); tools.addView(b)
        }
        tools.addView(button("插图") { pickImage() })
        tools.addView(button("删除选区") {
            onEditAccepted(note.edit(PreviewEdit.DeleteSelection)) { canvas?.refreshPage(); save(); updateControls() }
        })
        tools.addView(Switch(this).apply { text = "手指书写"; isChecked = true; setOnCheckedChangeListener { _, enabled -> canvas?.cancelInk(); canvas?.fingerDrawing = enabled } })
        readOnlyButton = button("阅读模式") {
            val target = !note.isReadOnly
            if (target && textBoxOverlay?.isOpen == true &&
                textBoxOverlay?.commitAndClose(forceFinish = true) != true) return@button
            if (note.setReadOnly(target)) {
                canvas?.cancelInk()
                canvas?.invalidate()
                updateControls()
                readOnlyButton?.text = if (target) "退出阅读" else "阅读模式"
                status?.text = if (target) "阅读模式：单指拖动、双指缩放，不会修改笔迹" else "已返回编辑模式，当前工具保持不变"
            } else {
                showError(note.lastError)
            }
        }
        tools.addView(readOnlyButton)
        root.addView(HorizontalScrollView(this).apply { addView(tools) })
        val slots = row()
        repeat(PenSlotRules.SLOT_COUNT) { index ->
            val b = button("") { commitPenState(PenSlotRules.select(penState, index)) }
            penSlotButtons.add(b); slots.addView(b)
        }
        slots.addView(button("重置笔槽") { commitPenState(PenSlotRules.reset(penState)) })
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(slots) })
        val palette = row()
        val colors = listOf("墨黑" to navy, "深蓝" to 0xff3568be.toInt(), "朱红" to 0xffce4d52.toInt(), "松绿" to 0xff21816b.toInt())
        colors.forEach { (name, color) ->
            palette.addView(button(name) {
                val slot = penState.slots[penState.activeIndex]
                commitPenState(PenSlotRules.update(penState, penState.activeIndex, slot.kind, color, slot.width))
            }.apply { setTextColor(color) })
        }
        listOf("细" to 2.5, "中" to 5.0, "粗" to 9.0).forEach { (name, width) ->
            palette.addView(button(name) {
                val slot = penState.slots[penState.activeIndex]
                commitPenState(PenSlotRules.update(penState, penState.activeIndex, slot.kind, slot.argb, width))
            })
        }
        highlighterButton = button("荧光笔") {
            val slot = penState.slots[penState.activeIndex]
            commitPenState(PenSlotRules.update(penState, penState.activeIndex,
                if (slot.kind == BrushKind.HIGHLIGHTER) BrushKind.MONOLINE else BrushKind.HIGHLIGHTER, slot.argb, slot.width))
        }
        palette.addView(checkNotNull(highlighterButton))
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(palette) })
        refreshPenControls()
        val viewportTools = row()
        viewportTools.addView(button("缩小") { canvas?.zoomViewport(1.0 / 1.5); scheduleReadingPositionCapture() })
        viewportTools.addView(button("放大") { canvas?.zoomViewport(1.5); scheduleReadingPositionCapture() })
        viewportTools.addView(button("适合页面") { canvas?.resetViewport(); scheduleReadingPositionCapture() })
        viewportTools.addView(text("双指缩放", 12f))
        root.addView(viewportTools)
        addPageTools(note)
        status = text(if (note.hasPendingStroke) "已恢复未提交笔迹，请点击保存重试提交" else getString(R.string.opened, note.totalStrokeCount), 13f).apply {
            minLines = 2; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }
        root.addView(status)
        val view = InkCanvasView(this, note, { save(); updateControls() }, ::showError)
        canvas = view
        store.prepareReadingPositionRestoreForNewView(note.documentId)
        store.bindReadingPositionProvider(editorIdentity, note, view.viewport) {
            if (notebook === note && canvas === view && view.width > 0 && view.height > 0) {
                if (store.tryRestoreReadingPosition(note, view.viewport) == true) {
                    view.syncAfterReadingPositionRestore()
                    updateControls()
                }
            }
        }
        view.onViewportReady = { _, _, oldWidth, oldHeight ->
            if (notebook === note && canvas === view) {
                val restored = store.tryRestoreReadingPosition(note, view.viewport)
                if (restored == true) {
                    view.syncAfterReadingPositionRestore()
                    updateControls()
                } else if (restored == null && oldWidth > 0 && oldHeight > 0 &&
                    store.isReadingPositionRestoreSettled(note.documentId)
                ) {
                    scheduleReadingPositionCapture()
                }
            }
        }
        view.onViewportGestureSettled = {
            if (notebook === note && canvas === view) scheduleReadingPositionCapture()
        }
        val overlay = TextBoxOverlayView(
            context = this,
            onCommit = { id, text, style, confirmed ->
                val existing = TextBoxSessionFacade.findTextBox(note, id, canvas?.availableFonts ?: emptySet())
                if (existing == null) {
                    false
                } else {
                    val ok = TextBoxSessionFacade.updateTextBox(
                        note, id, text, style, existing.x, existing.y, existing.width, existing.height, confirmed
                    )
                    if (!ok) {
                        showError(note.lastError)
                    } else {
                        canvas?.invalidate()
                        save()
                        updateControls()
                    }
                    ok
                }
            },
            onDelete = { id ->
                if (!TextBoxSessionFacade.deleteTextBox(note, id)) {
                    showError(note.lastError)
                } else {
                    canvas?.selectedTextBoxId = null
                    canvas?.invalidate()
                    save()
                    updateControls()
                }
            },
            onClosed = {
                canvas?.editingTextBoxId = null
                canvas?.invalidate()
            },
        )
        textBoxOverlay = overlay
        canvas?.onTextBoxTap = { sceneX, sceneY, hit ->
            if (overlay.isOpen) {
                overlay.commitAndClose(forceFinish = true)
            } else if (hit != null) {
                canvas?.editingTextBoxId = hit.id
                canvas?.selectedTextBoxId = hit.id
                overlay.openFor(hit)
                canvas?.invalidate()
            } else {
                val createdId = TextBoxSessionFacade.createTextBox(note, sceneX, sceneY)
                if (createdId == null) {
                    showError(note.lastError)
                } else {
                    val created = TextBoxSessionFacade.findTextBox(note, createdId, canvas?.availableFonts ?: emptySet())
                    if (created != null) {
                        canvas?.editingTextBoxId = created.id
                        canvas?.selectedTextBoxId = created.id
                        overlay.openFor(created)
                        canvas?.invalidate()
                        save()
                        updateControls()
                    }
                }
            }
        }
        canvas?.onTextBoxMoved = { id, newX, newY ->
            if (!TextBoxSessionFacade.moveTextBox(note, id, newX, newY)) {
                showError(note.lastError)
            } else {
                canvas?.invalidate()
                save()
                updateControls()
            }
        }
        canvas?.onFontSubstituted = { notice -> status?.text = notice }
        canvas?.imageStore = imageStore
        canvas?.onImageMoved = { id, dx, dy ->
            if (!ImageOrderSessionFacade.moveImage(note, id, dx, dy)) showError(note.lastError)
            else { canvas?.invalidate(); save(); updateControls() }
        }
        val objectBar = row()
        objectBar.addView(button("置顶") {
            val id = canvas?.selectedImageId ?: canvas?.selectedTextBoxId ?: return@button showError("请先选中图片或文本框")
            if (!ImageOrderSessionFacade.bringToFront(note, id)) showError(note.lastError)
            else { canvas?.invalidate(); save(); updateControls() }
        })
        objectBar.addView(button("置底") {
            val id = canvas?.selectedImageId ?: canvas?.selectedTextBoxId ?: return@button showError("请先选中图片或文本框")
            if (!ImageOrderSessionFacade.sendToBack(note, id)) showError(note.lastError)
            else { canvas?.invalidate(); save(); updateControls() }
        })
        objectBar.addView(button("图+") {
            val id = canvas?.selectedImageId ?: return@button showError("请先选中图片")
            if (!ImageOrderSessionFacade.scaleImage(note, id, 1.25)) showError(note.lastError)
            else { canvas?.invalidate(); save(); updateControls() }
        })
        objectBar.addView(button("图-") {
            val id = canvas?.selectedImageId ?: return@button showError("请先选中图片")
            if (!ImageOrderSessionFacade.scaleImage(note, id, 0.8)) showError(note.lastError)
            else { canvas?.invalidate(); save(); updateControls() }
        })
        objectBar.addView(button("旋90°") {
            val id = canvas?.selectedImageId ?: return@button showError("请先选中图片")
            if (!ImageOrderSessionFacade.rotateImage(note, id, 90.0)) showError(note.lastError)
            else { canvas?.invalidate(); save(); updateControls() }
        })
        objectBar.addView(button("删图") {
            val id = canvas?.selectedImageId ?: return@button showError("请先选中图片")
            if (!ImageOrderSessionFacade.deleteImage(note, id)) showError(note.lastError)
            else { canvas?.selectedImageId = null; canvas?.invalidate(); save(); updateControls() }
        })
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(objectBar) })
        root.addView(overlay, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), 0, dp(12), dp(6))
        })
        applyActivePen()
        root.addView(if (android.os.Build.VERSION.SDK_INT >= 33) InkSurfaceHost(checkNotNull(canvas),store) else checkNotNull(canvas), LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(dp(12), 0, dp(12), dp(12)) })
        refreshPresentation()
    }
    private fun addPageTools(note: PagedPreviewNotebook) {
        val pages = row()
        fun action(content: Boolean = true, edit: () -> PreviewEditResult) {
            onEditAccepted(edit()) {
                canvas?.refreshPage(); updateControls(); scheduleReadingPositionCapture()
                if (content) save() else store.presentationChanged(note)
            }
        }
        previousPage = button("上一页") { action(false) { note.edit(PreviewEdit.SelectPage(note.page(note.currentPageIndex - 1).id.value)) } }
        nextPage = button("下一页") { action(false) { note.edit(PreviewEdit.SelectPage(note.page(note.currentPageIndex + 1).id.value)) } }
        pages.addView(previousPage)
        pageLabel = button("") { showPageJump() }.apply {
            setPadding(dp(8), 0, dp(8), 0)
            contentDescription = "当前页码，点击输入跳转"
        }
        pages.addView(pageLabel); pages.addView(nextPage)
        pages.addView(button("缩略图") {
            val show = pageStripScroll?.visibility != View.VISIBLE
            pageStripScroll?.visibility = if (show) View.VISIBLE else View.GONE
            if (show) pageStrip?.render(note)
        })
        pages.addView(button("加页") { action { note.edit(PreviewEdit.InsertPage) } })
        pages.addView(button("复制页") { action { note.edit(PreviewEdit.CopyPage) } })
        pages.addView(button("删页") {
            AlertDialog.Builder(this).setTitle(if (note.pageCount == 1) "清空最后一页？" else "删除当前页？")
                .setMessage("可以通过撤销恢复。关闭笔记后不保留撤销记录。")
                .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ -> action { note.edit(PreviewEdit.DeletePage) } }.show()
        })
        pages.addView(button("前移") { if (note.currentPageIndex > 0) action { note.edit(PreviewEdit.MovePage(note.page(note.currentPageIndex - 1).id.value)) } })
        pages.addView(button("后移") { if (note.currentPageIndex < note.pageCount - 1) action {
            note.edit(PreviewEdit.MovePage(if (note.currentPageIndex + 2 < note.pageCount) note.page(note.currentPageIndex + 2).id.value else null))
        } })
        pages.addView(button("尺寸") {
            AlertDialog.Builder(this).setTitle("页面尺寸").setItems(arrayOf("A4 纵向", "A4 横向", "当前屏幕比例")) { _, index ->
                val paper = note.currentPage.paper
                val size = when (index) {
                    0 -> PageSizePresets.a4(false)
                    1 -> PageSizePresets.a4(true)
                    else -> {
                        val width = canvas?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                        val height = canvas?.height?.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
                        PageSizePresets.screen(width.toDouble(), height.toDouble())
                    }
                }
                if (size == null) {
                    status?.text = "当前视口比例无效，未修改页面尺寸"
                } else {
                    action { note.edit(PreviewEdit.SetPaper(size.first, size.second, paper)) }
                }
            }.show()
        })
        pages.addView(button("纸张") {
            val kinds = listOf(PaperKind.BLANK, PaperKind.RULED, PaperKind.GRID, PaperKind.DOTS)
            AlertDialog.Builder(this).setTitle("纸张样式").setItems(arrayOf("空白", "横线", "方格", "点阵")) { _, index ->
                action { note.edit(PreviewEdit.SetPaper(note.currentPage.width, note.currentPage.height, kinds[index])) }
            }.show()
        })
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(pages) })
        val stripContainer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val strip = PageThumbnailStrip(this, stripContainer,
            onSelect = { pageId -> action(false) { note.edit(PreviewEdit.SelectPage(pageId)) } },
            onReorder = { sourceId, targetId ->
                if (note.isReadOnly) return@PageThumbnailStrip
                val pageIds = note.snapshot().pages().map { it.id.value }
                val move = PageDragReorder.plan(pageIds, sourceId, targetId)
                if (move != null) {
                    action { PageDragReorder.applyMove(note, move) }
                }
            })
        pageStrip = strip
        pageStripScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(stripContainer)
        }
        root.addView(pageStripScroll, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    private fun showPageJump() {
        val note = notebook ?: return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((note.currentPageIndex + 1).toString())
            setSelection(text.length)
            hint = "1–${note.pageCount}"
        }
        AlertDialog.Builder(this).setTitle("跳转到页码").setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("跳转") { _, _ ->
                val index = PageJumpRules.index(input.text?.toString(), note.pageCount)
                if (index == null) {
                    showError("请输入 1–${note.pageCount} 的有效页码")
                } else {
                    val pageId = note.page(index).id.value
                    onEditAccepted(note.edit(PreviewEdit.SelectPage(pageId))) {
                        canvas?.refreshPage()
                        updateControls()
                        scheduleReadingPositionCapture()
                        store.presentationChanged(note)
                    }
                }
            }.show()
    }

    private fun updateControls() {
        val note = notebook ?: return
        undoButton?.isEnabled = note.canUndo; redoButton?.isEnabled = note.canRedo
        titleView?.text = note.title
        pageLabel?.text = "${note.currentPageIndex + 1}/${note.pageCount}"
        previousPage?.isEnabled = note.currentPageIndex > 0
        nextPage?.isEnabled = note.currentPageIndex < note.pageCount - 1
        if (pageStripScroll?.visibility == View.VISIBLE) pageStrip?.render(note)
    }
    private fun refreshPresentation() {
        val note = notebook ?: return
        if (isFinishing || isDestroyed) return
        val presentation = store.editorPresentation(note)
        if (presentation == lastPresentation) return
        lastPresentation = presentation
        canvas?.syncPresentation(); updateControls()
        val message = when (presentation.phase) {
            EditorSavePhase.UNSAVED -> "有更改尚未保存，请保存重试"
            EditorSavePhase.SAVING -> getString(R.string.saving, presentation.strokeCount)
            EditorSavePhase.RETRY_REQUIRED -> "保存失败，更改仍在本机会话中，请重试保存"
            EditorSavePhase.OUTCOME_UNKNOWN -> "保存结果暂无法确认，更改仍在本机保留；请重试保存或刷新核对，切勿直接覆盖"
            EditorSavePhase.BACKEND_UNAVAILABLE -> "保存后端暂不可用，更改仍保留，请重试"
            EditorSavePhase.WORK_CAPACITY -> getString(R.string.save_task_too_large)
            EditorSavePhase.SAVED -> getString(R.string.saved, presentation.strokeCount)
            EditorSavePhase.RECOVERY_SAVED -> "未提交笔迹已保存为恢复记录，请重试提交"
            EditorSavePhase.CLOSED -> "此会话已结束，请重新打开笔记"
        }
        status?.text = message + if (presentation.activeInput) " · 当前笔未提交" else ""
    }
    private fun rename() {
        canvas?.cancelInk()
        val note = notebook ?: return
        val field = EditText(this).apply { setText(note.title); selectAll(); maxLines = 1 }
        AlertDialog.Builder(this).setTitle("笔记名称").setView(field).setNegativeButton("取消", null).setPositiveButton("完成") { _, _ ->
            onEditAccepted(note.edit(PreviewEdit.Rename(field.text.toString()))) { updateControls(); save() }
        }.show()
    }
    private fun save(): Boolean {
        val note = notebook ?: return true
        if (textBoxOverlay?.isOpen == true && textBoxOverlay?.isCompositionConfirmed() == true) {
            textBoxOverlay?.commitCurrent(forceFinish = false)
        }
        val beforeRetry = note.changeVersion
        note.retryPendingStroke()
        if (note.changeVersion != beforeRetry) { canvas?.refreshPage(); updateControls() }
        val snapshot = note.captureRecovery(); val generation = viewGeneration
        status?.text = getString(R.string.saving, note.totalStrokeCount)
        return store.save(snapshot) { _, failure ->
            if (generation != viewGeneration || notebook !== note || isFinishing || isDestroyed) return@save
            if (!snapshot.sameContent(note.captureRecovery())) return@save
            if (failure != null) showError(failure)
            else { lastPresentation = null; refreshPresentation() }
        }
    }
    private fun scheduleReadingPositionCapture() {
        if (!store.readingPositionEnabled || notebook == null || canvas == null) return
        readingPositionDirty = true
        readingPositionHandler.removeCallbacks(readingPositionCaptureRunnable)
        readingPositionHandler.postDelayed(readingPositionCaptureRunnable, readingPositionDebounceMs)
    }

    private fun cancelScheduledReadingPositionCapture() {
        readingPositionHandler.removeCallbacks(readingPositionCaptureRunnable)
        readingPositionDirty = false
    }

    private fun commitReadingPosition(force: Boolean) {
        readingPositionHandler.removeCallbacks(readingPositionCaptureRunnable)
        if (!store.readingPositionEnabled) return
        val note = notebook ?: return
        val view = canvas ?: return
        if (!force && !readingPositionDirty) return
        readingPositionDirty = false
        store.captureAndSaveReadingPosition(note, view.viewport)
    }

    private fun leaveEditor() {
        textBoxOverlay?.commitAndClose(forceFinish = true)
        canvas?.cancelInk()
        commitReadingPosition(force = true)
        val note = notebook ?: return
        val before = note.changeVersion
        val departure = store.leaveEditor(note, editorIdentity)
        if (note.changeVersion != before) { canvas?.refreshPage(); updateControls() }
        when (departure) {
            EditorDeparture.DETACHED, EditorDeparture.DOCUMENT_CLOSED -> {
                store.unbindReadingPositionProvider(editorIdentity, note, captureDeferred = false)
                library()
            }
            EditorDeparture.RETRY_REQUIRED -> showError("原笔记尚待保存，请点击保存重试后返回")
            EditorDeparture.STALE -> {
                store.unbindReadingPositionProvider(editorIdentity, note, captureDeferred = false)
                library(); showError("此编辑窗口已结束，请重新打开笔记")
            }
        }
    }
    private fun importBackup() {
        if (exportRequestCode != null) { showError(getString(R.string.export_picker_busy)); return }
        if (importRequestCode != null) { showError(getString(R.string.import_picker_busy)); return }
        val admission = store.beginImportPicker()
        val code = admission.requestCode
        if (code == null) {
            showError(getString(when (admission.disposition) {
                ImportPickerDisposition.OWNER_CLOSED -> R.string.import_picker_owner_closed
                ImportPickerDisposition.IDENTITY_EXHAUSTED -> R.string.import_picker_identity_exhausted
                else -> R.string.import_picker_busy
            }))
            return
        }
        importRequestCode = code; importPickerSession = store.importPickerSession
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }, code)
        } catch (_: android.content.ActivityNotFoundException) {
            store.takeImportPicker(code); importRequestCode = null; importPickerSession = null
            showError("系统文件选择器不可用")
        } catch (_: SecurityException) {
            store.takeImportPicker(code); importRequestCode = null; importPickerSession = null
            showError("系统文件选择器不可用")
        }
    }
    private fun exportBackup() {
        val note = notebook ?: return
        if (importRequestCode != null) { showError(getString(R.string.import_picker_busy)); return }
        if (exportRequestCode != null) { showError(getString(R.string.export_picker_busy)); return }
        canvas?.cancelInk()
        if (!note.retryPendingStroke()) { showError(note.lastFailure.previewMessage()); return }
        val admission = store.beginExportPicker(note.capture())
        val code = admission.requestCode
        if (code == null) {
            showError(getString(when (admission.disposition) {
                ExportPickerDisposition.BUSY -> R.string.export_picker_busy
                ExportPickerDisposition.IDENTITY_EXHAUSTED -> R.string.export_picker_identity_exhausted
                ExportPickerDisposition.OWNER_CLOSED -> R.string.export_picker_owner_closed
                else -> R.string.export_picker_capacity
            }))
            return
        }
        exportRequestCode = code; exportPickerSession = store.exportPickerSession
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, "NoteCore-${note.documentId}.ncp")
            }, code)
        } catch (_: android.content.ActivityNotFoundException) {
            store.takeExportPicker(code); exportRequestCode = null; exportPickerSession = null
            showError("系统文件选择器不可用")
        } catch (_: SecurityException) {
            store.takeExportPicker(code); exportRequestCode = null; exportPickerSession = null
            showError("系统文件选择器不可用")
        }
    }
    private fun pickImage() {
        canvas?.cancelInk()
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/png", "image/jpeg"))
            }, imagePickerRequestCode)
        } catch (_: android.content.ActivityNotFoundException) {
            showError("系统图片选择器不可用")
        } catch (_: SecurityException) {
            showError("系统图片选择器不可用")
        }
    }

    @Deprecated("Framework result callback keeps the preview dependency-free")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == imagePickerRequestCode) {
            if (resultCode != RESULT_OK) return
            val note = notebook ?: return
            val uri = data?.data ?: return showError("未获取图片")
            try {
                val meta = imageStore.importFromUri(contentResolver, uri)
                val inserted = ImageOrderSessionFacade.insertImage(
                    notebook = note,
                    sha256 = meta.sha256,
                    byteCount = meta.byteCount,
                    format = meta.format,
                    pixelWidth = meta.pixelWidth,
                    pixelHeight = meta.pixelHeight,
                    exifOrientation = meta.exifOrientation,
                    topLeftX = 40.0,
                    topLeftY = 40.0,
                )
                if (inserted == null) showError(note.lastError)
                else {
                    canvas?.selectedImageId = inserted
                    canvas?.selectedTextBoxId = null
                    canvas?.invalidate()
                    save()
                    updateControls()
                }
            } catch (error: Exception) {
                showError(error.message ?: "图片导入失败")
            }
            return
        }
        if (requestCode in 1000..65535 && requestCode == exportRequestCode) {
            val session = exportPickerSession
            exportRequestCode = null; exportPickerSession = null
            val snapshot = if (session == store.exportPickerSession) store.takeExportPicker(requestCode) else null
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return showError("未获取导出位置，请重试")
            if (snapshot == null) { showError("会话已重建，请重新导出"); return }
            val generation = viewGeneration
            store.export(uri, snapshot) { failure ->
                if (isFinishing || isDestroyed) return@export
                if (failure != null && generation == viewGeneration) showError(failure)
                else Toast.makeText(this, failure ?: "备份已导出", Toast.LENGTH_LONG).show()
            }
        } else if (requestCode in 1000..65535 && requestCode == importRequestCode) {
            val session = importPickerSession
            importRequestCode = null; importPickerSession = null
            val matched = session == store.importPickerSession && store.takeImportPicker(requestCode)
            if (resultCode != RESULT_OK) return
            if (!matched) { showError("会话已重建，请重新导入"); return }
            val uri = data?.data ?: return showError("未获取导入文件")
            val generation = viewGeneration
            store.importCopy(uri) { note, failure ->
                if (isFinishing || isDestroyed || generation != viewGeneration) return@importCopy
                if (note != null) {
                    libraryScope = NoteListScope.ACTIVE
                    libraryQuery = ""
                    val adoption = store.adoptForEditor(note)
                    val session = adoption.notebook
                    if (session != null) { editor(session); status?.text = getString(R.string.imported, session.totalStrokeCount) }
                    else { library(); showError(adoption.failure?.adoptionMessage() ?: "备份已导入为新笔记，可返回列表查看") }
                } else showError(failure ?: "导入失败")
            }
        }
    }
    private fun PreviewOpenFailure.adoptionMessage(): String = when (this) {
        PreviewOpenFailure.INPUT_CAPACITY -> "未提交笔迹超过当前恢复容量，原文件仍保留"
        PreviewOpenFailure.DOCUMENT_CAPACITY -> "笔记超过当前编辑容量，原文件仍保留"
        else -> "当前预览无法打开此笔记，原文件仍保留"
    }
    private inline fun onEditAccepted(result: PreviewEditResult, action: () -> Unit) {
        if (result.accepted) action() else showError(result.failure.previewMessage())
    }
    private fun showError(message: String) {
        if (message.isBlank()) return
        status?.text = message; Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
    @Deprecated("Preview uses a single activity")
    override fun onBackPressed() { if (notebook != null) leaveEditor() else super.onBackPressed() }
    override fun onPause() {
        canvas?.let { store.detachInk(it) }
        canvas?.cancelInk()
        save()
        commitReadingPosition(force = true)
        super.onPause()
    }
    override fun onDestroy() {
        cancelScheduledReadingPositionCapture()
        notebook?.let {
            store.unbindReadingPositionProvider(editorIdentity, it, captureDeferred = false)
            store.forgetEditor(it, editorIdentity)
        }
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        exportRequestCode?.let { outState.putInt("exportRequest", it); outState.putString("exportSession", exportPickerSession) }
        importRequestCode?.let { outState.putInt("importRequest", it); outState.putString("importSession", importPickerSession) }
        notebook?.let { outState.putString("document", it.documentId) }; super.onSaveInstanceState(outState) }
}
