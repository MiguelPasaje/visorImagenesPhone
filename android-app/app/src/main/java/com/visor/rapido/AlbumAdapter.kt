package com.visor.rapido

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.photo_core.AlbumSummary
import uniffi.photo_core.PhotoEngine

@OptIn(ExperimentalCoroutinesApi::class)
class AlbumAdapter(
    private val engine: PhotoEngine,
    private val scope: CoroutineScope,
    private val onAlbumClick: (AlbumSummary) -> Unit,
    private val onTogglePin: (AlbumSummary) -> Unit,
    private val onToggleHide: (AlbumSummary) -> Unit,
) : RecyclerView.Adapter<AlbumAdapter.AlbumHolder>() {

    private val thumbDispatcher = Dispatchers.IO.limitedParallelism(3)
    private var albums: List<AlbumSummary> = emptyList()

    fun submitAlbums(newAlbums: List<AlbumSummary>) {
        albums = newAlbums
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = albums.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AlbumHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_album, parent, false)
        return AlbumHolder(view)
    }

    override fun onBindViewHolder(holder: AlbumHolder, position: Int) {
        holder.bind(albums[position])
    }

    override fun onViewRecycled(holder: AlbumHolder) {
        holder.cancel()
        super.onViewRecycled(holder)
    }

    inner class AlbumHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cover = itemView.findViewById<ImageView>(R.id.albumCover)
        private val badge = itemView.findViewById<TextView>(R.id.albumBadge)
        private val name = itemView.findViewById<TextView>(R.id.albumName)
        private val count = itemView.findViewById<TextView>(R.id.albumCount)
        private val menuBtn = itemView.findViewById<ImageButton>(R.id.albumMenuBtn)
        private var job: Job? = null
        private var boundCoverId = -1L

        fun cancel() {
            job?.cancel()
            job = null
        }

        fun bind(album: AlbumSummary) {
            cancel()
            name.text = album.bucketName
            count.text = "${album.photoCount} elementos"

            val badgeText = when {
                album.isHidden -> "Oculto"
                album.isPinned -> "Fijado"
                else -> null
            }
            if (badgeText != null) {
                badge.text = badgeText
                badge.visibility = View.VISIBLE
            } else {
                badge.visibility = View.GONE
            }

            itemView.setOnClickListener { onAlbumClick(album) }
            menuBtn.setOnClickListener { anchor ->
                SheetHelper.showActions(
                    context = anchor.context,
                    title = album.bucketName,
                    items = listOf(
                        SheetActionItem(
                            iconRes = R.drawable.ic_star,
                            title = if (album.isPinned) "Desfijar álbum" else "Fijar arriba",
                            tintRes = R.color.accent
                        ) { onTogglePin(album) },
                        SheetActionItem(
                            iconRes = R.drawable.ic_lock,
                            title = if (album.isHidden) "Mostrar en Fotos" else "Ocultar de Fotos",
                            tintRes = R.color.text_secondary
                        ) { onToggleHide(album) }
                    )
                )
            }

            val entry = album.coverPhoto
            boundCoverId = entry.id
            val cached = engine.getCachedThumbnail(entry.id, entry.dateModifiedSec)
            if (cached != null) {
                cover.setImageBitmap(BitmapUtils.toBitmap(cached))
                return
            }

            cover.setImageDrawable(null)
            val ctx = itemView.context.applicationContext
            job = scope.launch(thumbDispatcher) {
                val bmp = BitmapUtils.loadThumbnailBitmap(ctx, engine, entry)
                withContext(Dispatchers.Main) {
                    if (boundCoverId == entry.id && bmp != null) {
                        cover.setImageBitmap(bmp)
                    }
                }
            }
        }
    }
}
