package com.visor.rapido

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.photo_core.DuplicateGroup
import uniffi.photo_core.PhotoEngine
import uniffi.photo_core.PhotoEntry
import java.util.Locale

class DuplicatesActivity : AppCompatActivity() {

    private lateinit var engine: PhotoEngine
    private lateinit var statusText: TextView
    private lateinit var btnTrash: Button
    private lateinit var dupList: RecyclerView

    private var groups: List<DuplicateGroup> = emptyList()
    private val selectedForTrash = LinkedHashSet<Long>()
    private var pendingIds: List<Long> = emptyList()

    private val trashLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && pendingIds.isNotEmpty()) {
            val removed = pendingIds.toList()
            EngineHolder.recentlyDeletedIds.addAll(removed)
            EngineHolder.appIoScope.launch {
                runCatching { engine.removePhotosFromIndex(removed) }
            }
            selectedForTrash.removeAll(removed.toSet())
            scanDuplicates()
        }
        pendingIds = emptyList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_duplicates)

        engine = EngineHolder.get(this)
        statusText = findViewById(R.id.dupStatusText)
        btnTrash = findViewById(R.id.btnDupTrash)
        dupList = findViewById(R.id.dupList)
        dupList.layoutManager = LinearLayoutManager(this)

        findViewById<TextView>(R.id.btnDupBack).setOnClickListener { finish() }
        btnTrash.setOnClickListener { trashSelected() }

        scanDuplicates()
    }

    private fun scanDuplicates() {
        statusText.text = "Analizando similitud visual (dHash en Rust)..."
        btnTrash.visibility = View.GONE

        lifecycleScope.launch(Dispatchers.IO) {
            val found = engine.findDuplicates(4u)
            val preSelected = LinkedHashSet<Long>()
            found.forEach { g ->
                g.entries.drop(1).forEach { preSelected.add(it.id) }
            }
            withContext(Dispatchers.Main) {
                groups = found
                selectedForTrash.clear()
                selectedForTrash.addAll(preSelected)

                if (found.isEmpty()) {
                    statusText.text = "No se encontraron fotos duplicadas o similares."
                } else {
                    val totalCopies = found.sumOf { it.entries.size - 1 }
                    statusText.text = "${found.size} grupos encontrados ($totalCopies copias sugeridas para limpiar)"
                }
                dupList.adapter = GroupAdapter()
                updateTrashButton()
            }
        }
    }

    private fun updateTrashButton() {
        if (selectedForTrash.isEmpty()) {
            btnTrash.visibility = View.GONE
        } else {
            btnTrash.visibility = View.VISIBLE
            btnTrash.text = "Papelera (${selectedForTrash.size})"
        }
    }

    private fun trashSelected() {
        if (selectedForTrash.isEmpty()) return
        val allEntries = groups.flatMap { it.entries }.filter { it.id in selectedForTrash }
        if (allEntries.isEmpty()) return
        val uris = allEntries.map { Uri.parse(it.uri) }
        try {
            pendingIds = allEntries.map { it.id }
            val pending = MediaStore.createTrashRequest(contentResolver, uris, true)
            trashLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
        } catch (e: Exception) {
            pendingIds = emptyList()
            Toast.makeText(this, "No se pudo mover a papelera: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    inner class GroupAdapter : RecyclerView.Adapter<GroupAdapter.GroupHolder>() {
        override fun getItemCount(): Int = groups.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupHolder {
            val container = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(6, 10, 6, 14)
            }
            val title = TextView(parent.context).apply {
                textSize = 13f
                setTextColor(getColor(R.color.text_primary))
                setPadding(8, 0, 8, 6)
            }
            val row = RecyclerView(parent.context).apply {
                layoutManager = LinearLayoutManager(parent.context, LinearLayoutManager.HORIZONTAL, false)
            }
            container.addView(title)
            container.addView(row)
            return GroupHolder(container, title, row)
        }

        override fun onBindViewHolder(holder: GroupHolder, position: Int) {
            val group = groups[position]
            holder.title.text = "Grupo #${group.groupId} · ${group.entries.size} fotos similares"
            holder.row.adapter = ItemAdapter(group.entries)
        }

        inner class GroupHolder(
            view: View,
            val title: TextView,
            val row: RecyclerView
        ) : RecyclerView.ViewHolder(view)
    }

    inner class ItemAdapter(private val entries: List<PhotoEntry>) :
        RecyclerView.Adapter<ItemAdapter.ItemHolder>() {

        override fun getItemCount(): Int = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ItemHolder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_duplicate_photo, parent, false)
            return ItemHolder(v)
        }

        override fun onBindViewHolder(holder: ItemHolder, position: Int) {
            val entry = entries[position]
            holder.bind(entry, isRecommendedBest = (position == 0))
        }

        inner class ItemHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val thumb: ImageView = view.findViewById(R.id.dupThumb)
            private val check: TextView = view.findViewById(R.id.dupCheck)
            private val keepBadge: TextView = view.findViewById(R.id.dupKeepBadge)
            private val meta: TextView = view.findViewById(R.id.dupMeta)

            fun bind(entry: PhotoEntry, isRecommendedBest: Boolean) {
                keepBadge.visibility = if (isRecommendedBest) View.VISIBLE else View.GONE
                val mb = String.format(Locale.getDefault(), "%.1f MB", entry.sizeBytes.toDouble() / (1024.0 * 1024.0))
                meta.text = "${entry.width}×${entry.height} · $mb"

                val isSelected = entry.id in selectedForTrash
                check.text = if (isSelected) "✕" else ""

                itemView.setOnClickListener {
                    if (!selectedForTrash.add(entry.id)) {
                        selectedForTrash.remove(entry.id)
                    }
                    notifyItemChanged(bindingAdapterPosition)
                    updateTrashButton()
                }

                lifecycleScope.launch(Dispatchers.IO) {
                    val bmp = BitmapUtils.loadThumbnailBitmap(applicationContext, engine, entry)
                    withContext(Dispatchers.Main) {
                        if (bmp != null) thumb.setImageBitmap(bmp)
                    }
                }
            }
        }
    }
}
