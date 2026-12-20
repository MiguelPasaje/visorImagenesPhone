package com.visor.rapido

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.photo_core.PhotoEngine
import uniffi.photo_core.PhotoEntry
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class PhotoViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_POSITION = "extra_position"
        const val EXTRA_SLIDESHOW = "extra_slideshow"
        private const val VIEWER_MAX_DIM = 2560
        private const val TYPE_IMAGE = 0
        private const val TYPE_VIDEO = 1
    }

    private lateinit var engine: PhotoEngine
    private lateinit var pager: ViewPager2
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var btnFavorite: ImageButton
    private lateinit var btnViewerMore: ImageButton
    private lateinit var btnEdit: View
    private lateinit var btnShare: View
    private lateinit var btnInfo: View
    private lateinit var btnDelete: View

    private var photos: MutableList<PhotoEntry> = mutableListOf()
    private var externalUri: Uri? = null
    private var hudVisible = true
    private var pendingDeletePos = -1
    private lateinit var pagerAdapter: ViewerPagerAdapter

    private var exoPlayer: ExoPlayer? = null
    private var activeVideoView: PlayerView? = null
    private val boundVideoHolders = HashMap<Int, ViewerPagerAdapter.VideoPageHolder>()
    private var slideshowRunning = false
    private val slideshowHandler = Handler(Looper.getMainLooper())
    private val slideshowRunnable = object : Runnable {
        override fun run() {
            if (!slideshowRunning || photos.isEmpty()) return
            val next = (pager.currentItem + 1) % photos.size
            pager.setCurrentItem(next, true)
            slideshowHandler.postDelayed(this, 3200L)
        }
    }

    private val trashLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && pendingDeletePos in photos.indices) {
            val removed = photos.removeAt(pendingDeletePos)
            EngineHolder.recentlyDeletedIds.add(removed.id)
            EngineHolder.currentPhotos = photos.toList()
            EngineHolder.appIoScope.launch {
                runCatching { engine.removePhotoFromIndex(removed.id) }
            }
            if (photos.isEmpty()) {
                finish()
            } else {
                pagerAdapter.notifyItemRemoved(pendingDeletePos)
                val nextIdx = pendingDeletePos.coerceAtMost(photos.lastIndex)
                pager.setCurrentItem(nextIdx, false)
                updateHeaderAndControls(nextIdx)
                pager.post { activateVideoAt(nextIdx) }
            }
        }
        pendingDeletePos = -1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_viewer)

        engine = EngineHolder.get(this)
        pager = findViewById(R.id.viewerPager)
        topBar = findViewById(R.id.viewerTopBar)
        bottomBar = findViewById(R.id.viewerBottomBar)
        titleView = findViewById(R.id.viewerTitle)
        subtitleView = findViewById(R.id.viewerSubtitle)
        btnFavorite = findViewById(R.id.btnFavorite)
        btnViewerMore = findViewById(R.id.btnViewerMore)
        btnEdit = findViewById(R.id.btnEdit)
        btnShare = findViewById(R.id.btnShare)
        btnInfo = findViewById(R.id.btnInfo)
        btnDelete = findViewById(R.id.btnDelete)

        val baseBottomMargin = (14f * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val lp = v.layoutParams as ViewGroup.MarginLayoutParams
            if (lp.bottomMargin != baseBottomMargin + sysBars.bottom) {
                lp.bottomMargin = baseBottomMargin + sysBars.bottom
                v.layoutParams = lp
            }
            insets
        }

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        btnEdit.setOnClickListener { openEditor() }
        btnShare.setOnClickListener { openShareSheet() }
        btnInfo.setOnClickListener { showInfoSheet() }
        btnDelete.setOnClickListener { trashCurrent() }
        btnFavorite.setOnClickListener { toggleCurrentFavorite() }
        btnViewerMore.setOnClickListener { openViewerMoreSheet() }

        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            externalUri = intent.data
            val isExtVideo = intent.type?.startsWith("video/") == true
            btnDelete.visibility = View.GONE
            btnFavorite.visibility = View.GONE
            btnViewerMore.visibility = View.GONE
            btnEdit.visibility = if (isExtVideo) View.GONE else View.VISIBLE
            titleView.text = externalUri?.lastPathSegment ?: getString(R.string.app_name)
            subtitleView.text = "Archivo externo"
            pager.adapter = ExternalUriAdapter(externalUri!!, isExtVideo)
            pager.isUserInputEnabled = false
            return
        }

        photos = EngineHolder.currentPhotos.toMutableList()
        if (photos.isEmpty()) {
            finish()
            return
        }

        val initialPos = intent.getIntExtra(EXTRA_POSITION, 0).coerceIn(0, photos.lastIndex)
        pagerAdapter = ViewerPagerAdapter()
        pager.adapter = pagerAdapter
        pager.offscreenPageLimit = 1
        pager.setCurrentItem(initialPos, false)
        updateHeaderAndControls(initialPos)
        prefetchAdjacent(initialPos)
        pager.post { activateVideoAt(initialPos) }

        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateHeaderAndControls(position)
                prefetchAdjacent(position)
                activateVideoAt(position)
            }
        })

        if (intent.getBooleanExtra(EXTRA_SLIDESHOW, false)) {
            startSlideshow()
        }
    }

    override fun onPause() {
        super.onPause()
        exoPlayer?.pause()
        slideshowHandler.removeCallbacks(slideshowRunnable)
    }

    override fun onDestroy() {
        slideshowHandler.removeCallbacks(slideshowRunnable)
        activeVideoView?.player = null
        exoPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }

    private fun startSlideshow() {
        slideshowRunning = true
        if (hudVisible) toggleHudInternal()
        slideshowHandler.removeCallbacks(slideshowRunnable)
        slideshowHandler.postDelayed(slideshowRunnable, 3200L)
    }

    private fun ensurePlayer(): ExoPlayer {
        return exoPlayer ?: ExoPlayer.Builder(this).build().apply {
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    Toast.makeText(
                        this@PhotoViewerActivity,
                        "No se pudo reproducir: ${error.errorCodeName}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            })
        }.also { exoPlayer = it }
    }

    private fun activateVideoAt(position: Int) {
        val entry = photos.getOrNull(position)
        if (entry == null || !entry.isVideo) {
            exoPlayer?.pause()
            activeVideoView?.player = null
            activeVideoView = null
            return
        }

        val holder = boundVideoHolders[position] ?: return
        if (activeVideoView === holder.playerView && exoPlayer?.currentMediaItem?.mediaId == entry.id.toString()) {
            exoPlayer?.playWhenReady = true
            return
        }

        activeVideoView?.player = null
        val player = ensurePlayer()
        activeVideoView = holder.playerView
        holder.playerView.player = player
        val mediaItem = MediaItem.Builder()
            .setMediaId(entry.id.toString())
            .setUri(Uri.parse(entry.uri))
            .build()
        player.setMediaItem(mediaItem)
        player.prepare()
        player.playWhenReady = true
    }

    private fun updateHeaderAndControls(position: Int) {
        val item = photos.getOrNull(position) ?: return
        titleView.text = item.displayName
        val dateStr = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(item.dateTakenMs))
        subtitleView.text = "${item.bucketName} · $dateStr"
        btnFavorite.setImageResource(
            if (engine.isFavorite(item.id)) R.drawable.ic_star else R.drawable.ic_star_outline
        )

        val isImg = !item.isVideo
        btnEdit.visibility = if (isImg) View.VISIBLE else View.GONE
    }

    private fun openShareSheet() {
        val current = photos.getOrNull(pager.currentItem)
        if (current?.isVideo == true) {
            shareCurrent(stripMetadata = false)
            return
        }

        SheetHelper.showActions(
            context = this,
            title = "Compartir imagen",
            items = listOf(
                SheetActionItem(
                    iconRes = R.drawable.ic_share,
                    title = "Compartir original",
                    subtitle = "Envía el archivo tal cual con sus metadatos",
                    tintRes = R.color.text_primary
                ) { shareCurrent(stripMetadata = false) },
                SheetActionItem(
                    iconRes = R.drawable.ic_shield,
                    title = "Compartir sin ubicación / EXIF",
                    subtitle = "Rust elimina GPS y datos de cámara sin perder calidad",
                    tintRes = R.color.accent
                ) { shareCurrent(stripMetadata = true) }
            )
        )
    }

    private fun openViewerMoreSheet() {
        val current = photos.getOrNull(pager.currentItem) ?: return
        val actions = ArrayList<SheetActionItem>()
        if (!current.isVideo) {
            actions.add(
                SheetActionItem(
                    iconRes = R.drawable.ic_lock,
                    title = "Mover a Bóveda privada",
                    subtitle = "Cifra la foto con ChaCha20-Poly1305 y huella",
                    tintRes = R.color.favorite
                ) { moveCurrentToVault() }
            )
        }
        actions.add(
            SheetActionItem(
                iconRes = R.drawable.ic_slideshow,
                title = "Iniciar presentación",
                subtitle = "Avance automático cada 3 segundos",
                tintRes = R.color.accent
            ) { startSlideshow() }
        )
        SheetHelper.showActions(this, "Más opciones", actions)
    }

    private fun openEditor() {
        val item = photos.getOrNull(pager.currentItem)
        val uriStr = externalUri?.toString() ?: item?.uri ?: return
        val intent = Intent(this, PhotoEditorActivity::class.java)
            .putExtra(PhotoEditorActivity.EXTRA_URI, uriStr)
            .putExtra(PhotoEditorActivity.EXTRA_PATH, item?.path.orEmpty())
            .putExtra(PhotoEditorActivity.EXTRA_NAME, item?.displayName ?: "foto.jpg")
        startActivity(intent)
    }

    private fun moveCurrentToVault() {
        val pos = pager.currentItem
        val item = photos.getOrNull(pos) ?: return
        if (item.isVideo) return

        VaultKeyManager.authenticate(
            activity = this,
            title = "Mover a Bóveda privada",
            subtitle = "Confirma para cifrar la foto con ChaCha20-Poly1305",
            onSuccess = {
                val key = VaultKeyManager.getOrCreateVaultKey(this)
                lifecycleScope.launch(Dispatchers.IO) {
                    val encrypted = runCatching {
                        if (item.path.isNotEmpty() && File(item.path).canRead()) {
                            engine.vaultAddFromPath(key, item.path, item.displayName, item.mimeType)
                        } else {
                            val bytes = BitmapUtils.readUriBytes(applicationContext, Uri.parse(item.uri))
                                ?: throw IllegalStateException("No readable bytes")
                            engine.vaultAddFromBytes(key, bytes, item.displayName, item.mimeType)
                        }
                    }.isSuccess

                    withContext(Dispatchers.Main) {
                        if (!encrypted) {
                            Toast.makeText(this@PhotoViewerActivity, "Error al cifrar en bóveda", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@PhotoViewerActivity, "Cifrada en Bóveda. Retira la copia pública.", Toast.LENGTH_SHORT).show()
                            trashCurrent()
                        }
                    }
                }
            },
            onError = { msg ->
                Toast.makeText(this, "Cancelado: $msg", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun toggleCurrentFavorite() {
        val item = photos.getOrNull(pager.currentItem) ?: return
        EngineHolder.appIoScope.launch {
            val nowFav = engine.toggleFavorite(item.id)
            withContext(Dispatchers.Main) {
                btnFavorite.setImageResource(
                    if (nowFav) R.drawable.ic_star else R.drawable.ic_star_outline
                )
            }
        }
    }

    private fun prefetchAdjacent(position: Int) {
        val neighbors = listOf(position - 1, position + 1)
            .mapNotNull { photos.getOrNull(it) }
            .filter { !it.isVideo && it.path.isNotEmpty() }
        if (neighbors.isEmpty()) return

        lifecycleScope.launch(Dispatchers.IO) {
            neighbors.forEach { entry ->
                engine.prefetchViewerFromPath(entry.id, entry.path, VIEWER_MAX_DIM.toUInt())
            }
        }
    }

    private fun toggleHud() {
        if (slideshowRunning) {
            slideshowRunning = false
            slideshowHandler.removeCallbacks(slideshowRunnable)
        }
        toggleHudInternal()
    }

    private fun toggleHudInternal() {
        hudVisible = !hudVisible
        val vis = if (hudVisible) View.VISIBLE else View.GONE
        topBar.visibility = vis
        bottomBar.visibility = vis
    }

    private fun shareCurrent(stripMetadata: Boolean) {
        val current = photos.getOrNull(pager.currentItem)
        val uri = externalUri ?: current?.let { Uri.parse(it.uri) } ?: return

        if (!stripMetadata || current?.isVideo == true) {
            val mime = current?.mimeType?.ifEmpty { if (current.isVideo) "video/*" else "image/*" } ?: "*/*"
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, getString(R.string.share)))
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val cleanDir = File(cacheDir, "shared_clean").apply {
                mkdirs()
                listFiles()?.forEach { it.delete() }
            }
            val name = current?.displayName ?: "photo.jpg"
            val ext = name.substringAfterLast('.', "jpg")
            val outFile = File(cleanDir, "clean_${System.currentTimeMillis()}.$ext")

            val ok = runCatching {
                if (current != null && current.path.isNotEmpty() && File(current.path).canRead()) {
                    engine.exportCleanCopy(current.path, outFile.absolutePath)
                } else {
                    val bytes = BitmapUtils.readUriBytes(applicationContext, uri) ?: return@runCatching
                    engine.exportCleanCopyFromBytes(bytes, outFile.absolutePath)
                }
            }.isSuccess

            withContext(Dispatchers.Main) {
                if (!ok || !outFile.exists()) {
                    Toast.makeText(this@PhotoViewerActivity, "No se pudo limpiar metadatos", Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                val cleanUri = FileProvider.getUriForFile(
                    applicationContext,
                    "${packageName}.fileprovider",
                    outFile
                )
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/*"
                    putExtra(Intent.EXTRA_STREAM, cleanUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(shareIntent, "Compartir sin GPS/EXIF"))
            }
        }
    }

    private fun trashCurrent() {
        val pos = pager.currentItem
        val entry = photos.getOrNull(pos) ?: return
        val uri = Uri.parse(entry.uri)
        try {
            pendingDeletePos = pos
            val pendingIntent = MediaStore.createTrashRequest(contentResolver, listOf(uri), true)
            trashLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
        } catch (e: Exception) {
            pendingDeletePos = -1
            Toast.makeText(this, "No se pudo enviar a papelera: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showInfoSheet() {
        val item = photos.getOrNull(pager.currentItem)
        val dialog = BottomSheetDialog(this)
        val sheet = LayoutInflater.from(this).inflate(R.layout.sheet_info, null)
        val titleTv = sheet.findViewById<TextView>(R.id.infoSheetTitle)
        val subTv = sheet.findViewById<TextView>(R.id.infoSheetSubtitle)
        val histView = sheet.findViewById<HistogramView>(R.id.infoHistogram)
        val bodyTv = sheet.findViewById<TextView>(R.id.infoSheetBody)

        if (item == null) {
            titleTv.text = "Archivo externo"
            subTv.text = externalUri?.toString().orEmpty()
            bodyTv.text = "URI: $externalUri"
            dialog.setContentView(sheet)
            dialog.show()
            return
        }

        titleTv.text = item.displayName
        val dateStr = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(item.dateTakenMs))
        subTv.text = "${item.bucketName} · $dateStr"
        bodyTv.text = "Cargando detalles..."
        dialog.setContentView(sheet)
        dialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            val exif = if (!item.isVideo && item.path.isNotEmpty()) {
                engine.getExifDetailsFromPath(item.path)
            } else {
                null
            }
            val histogram = if (!item.isVideo) {
                runCatching {
                    if (item.path.isNotEmpty() && File(item.path).canRead()) {
                        engine.computeHistogramFromPath(item.path)
                    } else {
                        BitmapUtils.readUriBytes(applicationContext, Uri.parse(item.uri))
                            ?.let { engine.computeHistogramFromBytes(it) }
                    }
                }.getOrNull()
            } else {
                null
            }

            val mb = String.format(Locale.getDefault(), "%.2f MB", item.sizeBytes.toDouble() / (1024.0 * 1024.0))
            val sb = StringBuilder()
            sb.appendLine("Resolución: ${item.width} × ${item.height}   ·   Tamaño: $mb")
            if (item.isVideo) {
                val sec = item.durationMs.toLong() / 1000L
                sb.appendLine("Duración: ${sec / 60}:${String.format(Locale.getDefault(), "%02d", sec % 60)}")
            }
            sb.appendLine("Formato: ${item.mimeType}")
            if (exif != null) {
                val camera = listOf(exif.make, exif.model).filter { it.isNotBlank() }.joinToString(" ")
                if (camera.isNotBlank()) sb.appendLine("Cámara: $camera")
                val shot = listOf(exif.fNumber, exif.exposureTime, exif.iso.takeIf { it.isNotBlank() }?.let { "ISO $it" }, exif.focalLength)
                    .filterNotNull()
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                if (shot.isNotBlank()) sb.appendLine("Exposición: $shot")
                sb.appendLine("GPS: ${if (exif.hasGps) "Incluido (puedes quitarlo al compartir)" else "Sin ubicación"}")
            }
            sb.append("Ruta: ${item.path.ifEmpty { item.uri }}")

            withContext(Dispatchers.Main) {
                if (histogram != null) {
                    histView.setHistogram(histogram)
                    histView.visibility = View.VISIBLE
                }
                bodyTv.text = sb.toString()
            }
        }
    }

    inner class ViewerPagerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = photos.size

        override fun getItemViewType(position: Int): Int =
            if (photos[position].isVideo) TYPE_VIDEO else TYPE_IMAGE

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == TYPE_VIDEO) {
                val root = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_viewer_video, parent, false)
                val pv = root.findViewById<PlayerView>(R.id.playerView)
                VideoPageHolder(root, pv)
            } else {
                val zoomView = ZoomableImageView(parent.context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    onSingleTap = { toggleHud() }
                }
                ImagePageHolder(zoomView)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val entry = photos[position]
            if (holder is VideoPageHolder) {
                holder.bind(position)
            } else if (holder is ImagePageHolder) {
                holder.bind(entry)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is ImagePageHolder) {
                holder.zoomView.setImageDrawable(null)
            } else if (holder is VideoPageHolder) {
                boundVideoHolders.values.removeAll { it === holder }
                if (activeVideoView === holder.playerView) {
                    holder.playerView.player = null
                    activeVideoView = null
                }
            }
            super.onViewRecycled(holder)
        }

        inner class ImagePageHolder(val zoomView: ZoomableImageView) : RecyclerView.ViewHolder(zoomView) {
            private var currentId: Long = -1L

            fun bind(entry: PhotoEntry) {
                currentId = entry.id
                zoomView.resetZoom()
                val cached = engine.getCachedViewerImage(entry.id, VIEWER_MAX_DIM.toUInt())
                if (cached != null) {
                    zoomView.setImageBitmap(BitmapUtils.toBitmap(cached))
                    return
                }

                engine.getCachedThumbnail(entry.id, entry.dateModifiedSec)?.let { thumb ->
                    zoomView.setImageBitmap(BitmapUtils.toBitmap(thumb))
                } ?: zoomView.setImageDrawable(null)

                lifecycleScope.launch(Dispatchers.IO) {
                    val bmp = BitmapUtils.loadViewerBitmap(applicationContext, engine, entry, VIEWER_MAX_DIM)
                    withContext(Dispatchers.Main) {
                        if (currentId == entry.id && bmp != null) {
                            zoomView.setImageBitmap(bmp)
                        }
                    }
                }
            }
        }

        inner class VideoPageHolder(root: View, val playerView: PlayerView) : RecyclerView.ViewHolder(root) {
            fun bind(position: Int) {
                boundVideoHolders[position] = this
                if (pager.currentItem == position) {
                    activateVideoAt(position)
                }
            }
        }
    }

    inner class ExternalUriAdapter(private val uri: Uri, private val isVideo: Boolean) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = 1

        override fun getItemViewType(position: Int): Int = if (isVideo) TYPE_VIDEO else TYPE_IMAGE

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (isVideo) {
                val root = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_viewer_video, parent, false)
                object : RecyclerView.ViewHolder(root) {}
            } else {
                val zoomView = ZoomableImageView(parent.context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    onSingleTap = { toggleHud() }
                }
                object : RecyclerView.ViewHolder(zoomView) {}
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (isVideo) {
                val pv = holder.itemView.findViewById<PlayerView>(R.id.playerView)
                val player = ensurePlayer()
                activeVideoView = pv
                pv.player = player
                player.setMediaItem(MediaItem.fromUri(uri))
                player.prepare()
                player.playWhenReady = true
            } else {
                val zv = holder.itemView as ZoomableImageView
                lifecycleScope.launch(Dispatchers.IO) {
                    val bmp = BitmapUtils.loadExternalUriBitmap(applicationContext, engine, uri, VIEWER_MAX_DIM)
                    withContext(Dispatchers.Main) {
                        if (bmp != null) zv.setImageBitmap(bmp)
                    }
                }
            }
        }
    }
}
