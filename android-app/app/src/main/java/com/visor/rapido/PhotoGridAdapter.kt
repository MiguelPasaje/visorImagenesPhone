package com.visor.rapido

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.photo_core.PhotoEngine
import uniffi.photo_core.PhotoEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class PhotoGridAdapter(
    private val engine: PhotoEngine,
    private val scope: CoroutineScope,
    private var cellSizePx: Int,
    private val onPhotoClick: (TimelineRow.PhotoCell) -> Unit,
    private val onPhotoLongClick: (TimelineRow.PhotoCell) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        const val VIEW_TYPE_HEADER = 0
        const val VIEW_TYPE_PHOTO = 1
    }

    private val thumbDispatcher = Dispatchers.IO.limitedParallelism(4)
    private val dateBubbleFmt = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())

    private var rows: List<TimelineRow> = emptyList()
    private var favoriteIds: Set<Long> = emptySet()
    private var selectedIds: Set<Long> = emptySet()
    private var selectionMode = false
    var showCategoryBadges = true

    init {
        setHasStableIds(true)
    }

    fun updateCellSize(newSizePx: Int) {
        if (cellSizePx != newSizePx) {
            cellSizePx = newSizePx
            notifyDataSetChanged()
        }
    }

    fun setFavorites(ids: Set<Long>) {
        if (favoriteIds != ids) {
            favoriteIds = ids
            notifyDataSetChanged()
        }
    }

    fun setSelectionState(active: Boolean, selected: Set<Long>) {
        val changed = selectionMode != active || selectedIds != selected
        selectionMode = active
        selectedIds = selected
        if (changed) notifyDataSetChanged()
    }

    fun isHeader(position: Int): Boolean = rows.getOrNull(position) is TimelineRow.MonthHeader

    fun rowAt(position: Int): TimelineRow? = rows.getOrNull(position)

    fun getScrollDateLabel(position: Int): String? {
        return when (val r = rows.getOrNull(position)) {
            is TimelineRow.MonthHeader -> r.title
            is TimelineRow.PhotoCell -> dateBubbleFmt.format(Date(r.entry.dateTakenMs))
            null -> null
        }
    }

    fun hasSameRows(newRows: List<TimelineRow>): Boolean {
        if (rows.size != newRows.size) return false
        for (i in rows.indices) {
            val a = rows[i]
            val b = newRows[i]
            if (a is TimelineRow.MonthHeader && b is TimelineRow.MonthHeader) {
                if (a.monthKey != b.monthKey || a.count != b.count) return false
            } else if (a is TimelineRow.PhotoCell && b is TimelineRow.PhotoCell) {
                if (a.entry.id != b.entry.id || a.entry.dateModifiedSec != b.entry.dateModifiedSec) {
                    return false
                }
            } else {
                return false
            }
        }
        return true
    }

    suspend fun submitRowsAsync(newRows: List<TimelineRow>) {
        if (hasSameRows(newRows)) return
        if (rows.isEmpty()) {
            withContext(Dispatchers.Main) {
                rows = newRows
                notifyDataSetChanged()
            }
            return
        }

        val oldRows = rows
        val diff = withContext(Dispatchers.Default) {
            DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldRows.size
                override fun getNewListSize(): Int = newRows.size

                override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                    val o = oldRows[oldPos]
                    val n = newRows[newPos]
                    return when {
                        o is TimelineRow.MonthHeader && n is TimelineRow.MonthHeader -> o.monthKey == n.monthKey
                        o is TimelineRow.PhotoCell && n is TimelineRow.PhotoCell -> o.entry.id == n.entry.id
                        else -> false
                    }
                }

                override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                    val o = oldRows[oldPos]
                    val n = newRows[newPos]
                    return when {
                        o is TimelineRow.MonthHeader && n is TimelineRow.MonthHeader ->
                            o.title == n.title && o.count == n.count
                        o is TimelineRow.PhotoCell && n is TimelineRow.PhotoCell ->
                            o.flatIndex == n.flatIndex &&
                                o.entry.dateModifiedSec == n.entry.dateModifiedSec &&
                                o.entry.displayName == n.entry.displayName &&
                                o.entry.bucketName == n.entry.bucketName
                        else -> false
                    }
                }
            }, false)
        }

        withContext(Dispatchers.Main) {
            rows = newRows
            diff.dispatchUpdatesTo(this@PhotoGridAdapter)
        }
    }

    fun submitRowsImmediate(newRows: List<TimelineRow>) {
        if (hasSameRows(newRows)) return
        rows = newRows
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int {
        return when (rows[position]) {
            is TimelineRow.MonthHeader -> VIEW_TYPE_HEADER
            is TimelineRow.PhotoCell -> VIEW_TYPE_PHOTO
        }
    }

    override fun getItemId(position: Int): Long {
        return when (val row = rows[position]) {
            is TimelineRow.MonthHeader -> -100_000L - row.monthKey
            is TimelineRow.PhotoCell -> row.entry.id
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_HEADER) {
            val view = inflater.inflate(R.layout.item_month_header, parent, false)
            HeaderHolder(view)
        } else {
            val view = inflater.inflate(R.layout.item_photo, parent, false)
            PhotoViewHolder(view)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is TimelineRow.MonthHeader -> (holder as HeaderHolder).bind(row)
            is TimelineRow.PhotoCell -> (holder as PhotoViewHolder).bind(row)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is PhotoViewHolder) {
            holder.cancelLoad()
        }
        super.onViewRecycled(holder)
    }

    class HeaderHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val title = itemView.findViewById<TextView>(R.id.monthTitle)
        private val count = itemView.findViewById<TextView>(R.id.monthCount)

        fun bind(header: TimelineRow.MonthHeader) {
            title.text = header.title
            count.text = "${header.count}"
        }
    }

    inner class PhotoViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val imageView = itemView.findViewById<ImageView>(R.id.thumbImage)
        private val categoryBadge = itemView.findViewById<TextView>(R.id.categoryBadge)
        private val videoBadge = itemView.findViewById<TextView>(R.id.videoBadge)
        private val favoriteBadge = itemView.findViewById<TextView>(R.id.favoriteBadge)
        private val selectionScrim = itemView.findViewById<View>(R.id.selectionScrim)
        private val selectionCheck = itemView.findViewById<TextView>(R.id.selectionCheck)

        private var loadJob: Job? = null
        private var boundId: Long = -1L

        fun cancelLoad() {
            loadJob?.cancel()
            loadJob = null
        }

        fun bind(cell: TimelineRow.PhotoCell) {
            cancelLoad()
            val entry = cell.entry
            boundId = entry.id

            if (imageView.layoutParams.height != cellSizePx) {
                imageView.layoutParams = imageView.layoutParams.apply {
                    height = cellSizePx
                }
            }

            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                val current = rows.getOrNull(pos) as? TimelineRow.PhotoCell ?: return@setOnClickListener
                onPhotoClick(current)
            }
            itemView.setOnLongClickListener {
                val pos = bindingAdapterPosition
                val current = rows.getOrNull(pos) as? TimelineRow.PhotoCell ?: return@setOnLongClickListener true
                onPhotoLongClick(current)
                true
            }

            val label = if (showCategoryBadges) TimelineBuilder.shortCategoryLabel(entry.bucketName) else null
            if (label != null) {
                categoryBadge.text = label
                categoryBadge.visibility = View.VISIBLE
            } else {
                categoryBadge.visibility = View.GONE
            }

            if (entry.isVideo) {
                val totalSec = (entry.durationMs.toLong() / 1000L).coerceAtLeast(0L)
                val min = totalSec / 60L
                val sec = totalSec % 60L
                videoBadge.text = String.format(Locale.getDefault(), "▶ %d:%02d", min, sec)
                videoBadge.visibility = View.VISIBLE
            } else {
                videoBadge.visibility = View.GONE
            }

            favoriteBadge.visibility = if (entry.id in favoriteIds) View.VISIBLE else View.GONE

            val isSelected = entry.id in selectedIds
            if (selectionMode) {
                selectionCheck.visibility = View.VISIBLE
                selectionCheck.text = if (isSelected) "✓" else ""
                selectionScrim.visibility = if (isSelected) View.VISIBLE else View.GONE
            } else {
                selectionCheck.visibility = View.GONE
                selectionScrim.visibility = View.GONE
            }

            val cached = engine.getCachedThumbnail(entry.id, entry.dateModifiedSec)
            if (cached != null) {
                imageView.alpha = 1f
                imageView.setImageBitmap(BitmapUtils.toBitmap(cached))
                return
            }

            imageView.setImageDrawable(null)
            val context = itemView.context.applicationContext
            loadJob = scope.launch(thumbDispatcher) {
                ensureActive()
                val bitmap = BitmapUtils.loadThumbnailBitmap(context, engine, entry)
                ensureActive()
                withContext(Dispatchers.Main) {
                    if (boundId == entry.id && bitmap != null) {
                        imageView.alpha = 0f
                        imageView.setImageBitmap(bitmap)
                        imageView.animate().alpha(1f).setDuration(80L).start()
                    }
                }
            }
        }
    }
}
