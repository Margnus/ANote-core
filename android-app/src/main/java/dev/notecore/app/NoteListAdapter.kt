package dev.notecore.app

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import java.text.DateFormat
import java.util.Date

/** Native visible-row recycling; metadata list is bounded, no view is created per stored document. */
internal class NoteListAdapter(private val rowHeight: Int, private val createRow: () -> Button,
                               private val open: (String) -> Unit,
                               private val onActions: (NoteSummary) -> Unit = {},
                               private val folderLabel: (String?) -> String? = { null }) : BaseAdapter() {
    private var notes: List<NoteSummary> = emptyList()
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    internal var createdRowCount = 0; private set
    fun replace(value: List<NoteSummary>) {
        check(Looper.myLooper() == Looper.getMainLooper())
        require(value.size <= dev.notecore.document.PreviewCatalogBudget.maxOwnerRows) // 2000 disk rows plus at most 8 not-yet-persisted owner documents.
        notes = value.toList(); notifyDataSetChanged()
    }
    override fun getCount(): Int = notes.size
    override fun getItem(position: Int): NoteSummary = notes[position]
    override fun getItemId(position: Int): Long = position.toLong() // No claim of stable positional IDs.
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        check(Looper.myLooper() == Looper.getMainLooper())
        val row = (convertView as? Button) ?: createRow().also {
            createdRowCount++; it.layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight)
        }
        val note = notes[position]
        val favPrefix = if (note.favorite) "★ " else ""
        val folderSuffix = if (note.deletedAt == null) {
            folderLabel(note.folderId)?.takeIf { it.isNotBlank() }?.let { " · 目录：$it" }.orEmpty()
        } else ""
        val displayTitle = favPrefix + note.title + (if (note.unsavedRecovery) "（未保存）" else "") + folderSuffix
        val title = if (note.deletedAt == null) displayTitle else "回收站 · $displayTitle"
        row.text = row.context.getString(R.string.note_list_row, title, dates.format(Date(note.deletedAt ?: note.modified)))
        row.setOnClickListener {
            if (note.deletedAt == null) open(note.id) else onActions(note)
        } // Rebind immutable ID; recycled positions cannot open the old row.
        row.setOnLongClickListener { onActions(note); true }
        return row
    }
}
