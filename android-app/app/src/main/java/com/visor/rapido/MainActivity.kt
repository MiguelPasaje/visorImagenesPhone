package com.visor.rapido

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.photo_core.PhotoEngine
import uniffi.photo_core.PhotoEntry
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class MainActivity : AppCompatActivity() {

    private enum class Tab(val index: Int) { PHOTOS(0), ALBUMS(1), VIDEOS(2), FAVORITES(3) }

    private inner class PageSlot(val tab: Tab, val root: View) {
        val grid: RecyclerView = root.findViewById(R.id.pageGrid)
        val fastScroller: FastScrollerView = root.findViewById(R.id.pageFastScroller)
        val emptyState: LinearLayout = root.findViewById(R.id.pageEmptyState)
        val emptyText: TextView = root.findViewById(R.id.pageEmptyText)
        val btnGrant: Button = root.findViewById(R.id.pageBtnGrantPermission)

        val photoLayoutManager = GridLayoutManager(this@MainActivity, spanCount)
        val photoAdapter = PhotoGridAdapter(
            engine = engine,
            scope = lifecycleScope,
            cellSizePx = computeCellSizePx(spanCount),
            onPhotoClick = { cell ->
                if (selectedIds.isNotEmpty()) {
                    togglePhotoSelection(cell.entry.id)
                } else {
                    EngineHolder.currentPhotos = displayedPhotos
                    if (cell.flatIndex in displayedPhotos.indices) {
                        val intent = Intent(this@MainActivity, PhotoViewerActivity::class.java)
                            .putExtra(PhotoViewerActivity.EXTRA_POSITION, cell.flatIndex)
                        startActivity(intent)
                    }
                }
            },
            onPhotoLongClick = { cell ->
                togglePhotoSelection(cell.entry.id)
            }
        )

        var displayedPhotos: List<PhotoEntry> = emptyList()
        var lastPrefetchEnd = -1
        var lookaheadJob: Job? = null

        init {
            photoLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return if (photoAdapter.isHeader(position)) spanCount else 1
                }
            }
            grid.layoutManager = photoLayoutManager
            grid.adapter = photoAdapter
            grid.setHasFixedSize(true)
            grid.setItemViewCacheSize(48)
            grid.recycledViewPool.setMaxRecycledViews(PhotoGridAdapter.VIEW_TYPE_PHOTO, 64)

            fastScroller.attach(grid) { pos ->
                if (grid.adapter === photoAdapter) photoAdapter.getScrollDateLabel(pos) else null
            }

            btnGrant.setOnClickListener { requestMediaPermissions() }
            attachPinchAndScroll(this)
        }
    }

    private lateinit var engine: PhotoEngine
    private lateinit var mainPager: ViewPager2
    private lateinit var topBar: LinearLayout
    private lateinit var selectionBar: LinearLayout
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var categoryScroll: HorizontalScrollView
    private lateinit var categoryChipsContainer: LinearLayout
    private lateinit var btnAlbumBack: ImageButton
    private lateinit var titleText: TextView
    private lateinit var countText: TextView
    private lateinit var btnToggleHidden: TextView
    private lateinit var selCountText: TextView
    private lateinit var partialBanner: LinearLayout
    private lateinit var tabPhotos: LinearLayout
    private lateinit var tabAlbums: LinearLayout
    private lateinit var tabVideos: LinearLayout
    private lateinit var tabFavorites: LinearLayout
    private lateinit var tabPhotosIcon: ImageView
    private lateinit var tabAlbumsIcon: ImageView
    private lateinit var tabVideosIcon: ImageView
    private lateinit var tabFavoritesIcon: ImageView
    private lateinit var tabPhotosLabel: TextView
    private lateinit var tabAlbumsLabel: TextView
    private lateinit var tabVideosLabel: TextView
    private lateinit var tabFavoritesLabel: TextView

    private val pageSlots = arrayOfNulls<PageSlot>(4)
    private lateinit var albumLayoutManager: GridLayoutManager
    private lateinit var albumAdapter: AlbumAdapter

    private val lookaheadDispatcher = Dispatchers.IO.limitedParallelism(2)
    private val warmupDispatcher = Dispatchers.IO.limitedParallelism(2)
    private var syncJob: Job? = null
    private var warmupJob: Job? = null
    private var isScrolling = false

    private var currentTab = Tab.PHOTOS
    private var spanCount = 4
    private var photosTabBucketId: String? = null
    private var photosTabBucketName: String? = null
    private var filterVideosOnly = false
    private var albumsTabBucketId: String? = null
    private var albumsTabBucketName: String? = null
    private var includeHiddenAlbums = false
    private var searchQuery = ""
    private val selectedIds = LinkedHashSet<Long>()
    private var pendingTrashIds: List<Long> = emptyList()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionStateAndSync()
    }

    private val trashLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && pendingTrashIds.isNotEmpty()) {
            val removed = pendingTrashIds.toList()
            syncJob?.cancel()
            EngineHolder.recentlyDeletedIds.addAll(removed)
            EngineHolder.appIoScope.launch {
                runCatching { engine.removePhotosFromIndex(removed) }
            }
            exitSelectionMode()
            refreshAllPages(immediate = false)
        }
        pendingTrashIds = emptyList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        engine = EngineHolder.get(this)
        bindViews()
        setupAlbumAdapter()
        setupPager()
        setupListeners()
        setupBackNavigation()
        updatePermissionStateAndSync()
    }

    override fun onResume() {
        super.onResume()
        refreshAllPages(immediate = false)
        if (hasAnyMediaAccess()) {
            syncMediaStoreInBackground()
        }
    }

    override fun onPause() {
        warmupJob?.cancel()
        pageSlots.forEach { it?.lookaheadJob?.cancel() }
        super.onPause()
    }

    private fun bindViews() {
        mainPager = findViewById(R.id.mainPager)
        topBar = findViewById(R.id.topBar)
        selectionBar = findViewById(R.id.selectionBar)
        searchBar = findViewById(R.id.searchBar)
        searchInput = findViewById(R.id.searchInput)
        categoryScroll = findViewById(R.id.categoryScroll)
        categoryChipsContainer = findViewById(R.id.categoryChipsContainer)
        btnAlbumBack = findViewById(R.id.btnAlbumBack)
        titleText = findViewById(R.id.titleText)
        countText = findViewById(R.id.countText)
        btnToggleHidden = findViewById(R.id.btnToggleHidden)
        selCountText = findViewById(R.id.selCountText)
        partialBanner = findViewById(R.id.partialBanner)
        tabPhotos = findViewById(R.id.tabPhotos)
        tabAlbums = findViewById(R.id.tabAlbums)
        tabVideos = findViewById(R.id.tabVideos)
        tabFavorites = findViewById(R.id.tabFavorites)
        tabPhotosIcon = findViewById(R.id.tabPhotosIcon)
        tabAlbumsIcon = findViewById(R.id.tabAlbumsIcon)
        tabVideosIcon = findViewById(R.id.tabVideosIcon)
        tabFavoritesIcon = findViewById(R.id.tabFavoritesIcon)
        tabPhotosLabel = findViewById(R.id.tabPhotosLabel)
        tabAlbumsLabel = findViewById(R.id.tabAlbumsLabel)
        tabVideosLabel = findViewById(R.id.tabVideosLabel)
        tabFavoritesLabel = findViewById(R.id.tabFavoritesLabel)
    }

    private fun computeCellSizePx(cols: Int): Int {
        val screenWidth = resources.displayMetrics.widthPixels
        return (screenWidth / cols).coerceAtLeast(140)
    }

    private fun setupAlbumAdapter() {
        albumLayoutManager = GridLayoutManager(this, 2)
        albumAdapter = AlbumAdapter(
            engine = engine,
            scope = lifecycleScope,
            onAlbumClick = { album ->
                albumsTabBucketId = album.bucketId
                albumsTabBucketName = album.bucketName
                refreshAlbumsPage()
                updateChromeForCurrentTab()
            },
            onTogglePin = { album ->
                EngineHolder.appIoScope.launch {
                    engine.setBucketPinned(album.bucketId, !album.isPinned)
                    withContext(Dispatchers.Main) {
                        refreshAlbumsPage()
                        rebuildCategoryChips()
                    }
                }
            },
            onToggleHide = { album ->
                EngineHolder.appIoScope.launch {
                    engine.setBucketHidden(album.bucketId, !album.isHidden)
                    withContext(Dispatchers.Main) {
                        refreshAllPages(immediate = false)
                    }
                }
            }
        )
    }

    private fun setupPager() {
        mainPager.offscreenPageLimit = 3
        mainPager.adapter = object : RecyclerView.Adapter<PagerHolder>() {
            override fun getItemCount(): Int = 4
            override fun getItemViewType(position: Int): Int = position

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PagerHolder {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.page_media_grid, parent, false)
                val tab = Tab.entries[viewType]
                val slot = PageSlot(tab, view)
                pageSlots[viewType] = slot
                populateSlotInitial(slot)
                return PagerHolder(view)
            }

            override fun onBindViewHolder(holder: PagerHolder, position: Int) {}
        }

        mainPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val newTab = Tab.entries[position]
                if (currentTab != newTab) {
                    currentTab = newTab
                    exitSelectionMode()
                }
                updateChromeForCurrentTab()
                when (newTab) {
                    Tab.ALBUMS -> refreshAlbumsPage()
                    Tab.VIDEOS -> refreshVideosPage()
                    Tab.FAVORITES -> refreshFavoritesPage()
                    Tab.PHOTOS -> {}
                }
            }
        })
    }

    private fun populateSlotInitial(slot: PageSlot) {
        when (slot.tab) {
            Tab.PHOTOS -> {
                val cached = queryFiltered(photosTabBucketId, onlyFavs = false, includeHidden = photosTabBucketId != null)
                if (cached.isNotEmpty()) {
                    slot.displayedPhotos = cached
                    EngineHolder.currentPhotos = cached
                    slot.photoAdapter.setFavorites(engine.getFavoriteIds().toHashSet())
                    slot.photoAdapter.submitRowsImmediate(TimelineBuilder.buildMonthlyRows(cached))
                    slot.emptyState.visibility = View.GONE
                    rebuildCategoryChips()
                    updateChromeForCurrentTab()
                }
            }
            Tab.ALBUMS -> refreshAlbumsPage()
            Tab.VIDEOS -> refreshVideosPage()
            Tab.FAVORITES -> refreshFavoritesPage()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPinchAndScroll(slot: PageSlot) {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                private var accumScale = 1f
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    accumScale = 1f
                    return slot.grid.adapter === slot.photoAdapter
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    accumScale *= detector.scaleFactor
                    val target = when {
                        accumScale > 1.25f -> (spanCount - 1).coerceAtLeast(2)
                        accumScale < 0.78f -> (spanCount + 1).coerceAtMost(5)
                        else -> spanCount
                    }
                    if (target != spanCount) {
                        spanCount = target
                        accumScale = 1f
                        val newCellPx = computeCellSizePx(spanCount)
                        pageSlots.filterNotNull().forEach { p ->
                            p.photoLayoutManager.spanCount = spanCount
                            p.photoAdapter.updateCellSize(newCellPx)
                        }
                    }
                    return true
                }
            }
        )

        slot.grid.setOnTouchListener { v, event ->
            if (slot.grid.adapter === slot.photoAdapter && event.pointerCount >= 2) {
                v.parent?.requestDisallowInterceptTouchEvent(true)
                scaleDetector.onTouchEvent(event)
                return@setOnTouchListener true
            }
            false
        }

        slot.grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                isScrolling = newState != RecyclerView.SCROLL_STATE_IDLE
                if (isScrolling) {
                    warmupJob?.cancel()
                } else if (slot.grid.adapter === slot.photoAdapter) {
                    prefetchAhead(slot, slot.photoLayoutManager.findLastVisibleItemPosition(), 32)
                    startBackgroundWarmup()
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && slot.grid.adapter === slot.photoAdapter) {
                    val lastVisible = slot.photoLayoutManager.findLastVisibleItemPosition()
                    if (lastVisible >= 0) prefetchAhead(slot, lastVisible, 24)
                }
            }
        })
    }

    private fun setupListeners() {
        findViewById<Button>(R.id.btnManageAccess).setOnClickListener { requestMediaPermissions() }

        tabPhotos.setOnClickListener { mainPager.setCurrentItem(Tab.PHOTOS.index, true) }
        tabAlbums.setOnClickListener { mainPager.setCurrentItem(Tab.ALBUMS.index, true) }
        tabVideos.setOnClickListener { mainPager.setCurrentItem(Tab.VIDEOS.index, true) }
        tabFavorites.setOnClickListener { mainPager.setCurrentItem(Tab.FAVORITES.index, true) }

        btnAlbumBack.setOnClickListener {
            if (currentTab == Tab.ALBUMS && albumsTabBucketId != null) {
                albumsTabBucketId = null
                albumsTabBucketName = null
                refreshAlbumsPage()
            } else if (currentTab == Tab.PHOTOS && (photosTabBucketId != null || filterVideosOnly)) {
                filterVideosOnly = false
                photosTabBucketId = null
                photosTabBucketName = null
                refreshPhotosPage()
            }
            updateChromeForCurrentTab()
        }

        btnToggleHidden.setOnClickListener {
            includeHiddenAlbums = !includeHiddenAlbums
            btnToggleHidden.setTextColor(
                ContextCompat.getColor(this, if (includeHiddenAlbums) R.color.accent else R.color.text_secondary)
            )
            refreshAlbumsPage()
        }

        findViewById<ImageButton>(R.id.btnSearchToggle).setOnClickListener {
            val show = searchBar.visibility != View.VISIBLE
            searchBar.visibility = if (show) View.VISIBLE else View.GONE
            if (!show) {
                searchInput.setText("")
            } else {
                searchInput.requestFocus()
            }
        }

        findViewById<ImageButton>(R.id.btnSearchClear).setOnClickListener {
            searchInput.setText("")
            searchBar.visibility = View.GONE
        }

        findViewById<ImageButton>(R.id.btnToolsMenu).setOnClickListener {
            SheetHelper.showActions(
                context = this,
                title = "Herramientas inteligentes",
                items = listOf(
                    SheetActionItem(
                        iconRes = R.drawable.ic_duplicate,
                        title = "Buscar duplicados y similares",
                        subtitle = "Detecta copias con dHash en Rust para liberar espacio",
                        tintRes = R.color.accent
                    ) { startActivity(Intent(this, DuplicatesActivity::class.java)) },
                    SheetActionItem(
                        iconRes = R.drawable.ic_lock,
                        title = "Bóveda privada cifrada",
                        subtitle = "Protegida con huella y ChaCha20-Poly1305",
                        tintRes = R.color.favorite
                    ) { startActivity(Intent(this, VaultActivity::class.java)) },
                    SheetActionItem(
                        iconRes = R.drawable.ic_slideshow,
                        title = "Iniciar presentación",
                        subtitle = "Reproducción automática de la vista actual",
                        tintRes = R.color.text_primary
                    ) {
                        val list = currentVisiblePhotos()
                        if (list.isNotEmpty()) {
                            EngineHolder.currentPhotos = list
                            startActivity(
                                Intent(this, PhotoViewerActivity::class.java)
                                    .putExtra(PhotoViewerActivity.EXTRA_POSITION, 0)
                                    .putExtra(PhotoViewerActivity.EXTRA_SLIDESHOW, true)
                            )
                        }
                    }
                )
            )
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                if (currentTab == Tab.ALBUMS && albumsTabBucketId == null) {
                    mainPager.setCurrentItem(Tab.PHOTOS.index, true)
                }
                refreshAllPages(immediate = false)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<ImageButton>(R.id.btnSelClose).setOnClickListener { exitSelectionMode() }
        findViewById<TextView>(R.id.btnSelAll).setOnClickListener {
            val activeSlot = pageSlots[currentTab.index] ?: return@setOnClickListener
            selectedIds.clear()
            activeSlot.displayedPhotos.forEach { selectedIds.add(it.id) }
            updateSelectionBar()
        }
        findViewById<ImageButton>(R.id.btnSelFav).setOnClickListener { favoriteSelected() }
        findViewById<ImageButton>(R.id.btnSelMove).setOnClickListener { showMoveCopySheet() }
        findViewById<ImageButton>(R.id.btnSelShare).setOnClickListener {
            SheetHelper.showActions(
                context = this,
                title = "Compartir selección (${selectedIds.size})",
                items = listOf(
                    SheetActionItem(
                        iconRes = R.drawable.ic_share,
                        title = "Compartir originales",
                        tintRes = R.color.text_primary
                    ) { shareSelected(stripMetadata = false) },
                    SheetActionItem(
                        iconRes = R.drawable.ic_shield,
                        title = "Compartir sin GPS / EXIF",
                        subtitle = "Limpia ubicación y metadatos en Rust",
                        tintRes = R.color.accent
                    ) { shareSelected(stripMetadata = true) }
                )
            )
        }
        findViewById<ImageButton>(R.id.btnSelTrash).setOnClickListener { trashSelected() }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    selectedIds.isNotEmpty() -> exitSelectionMode()
                    searchBar.visibility == View.VISIBLE -> {
                        searchInput.setText("")
                        searchBar.visibility = View.GONE
                    }
                    currentTab == Tab.ALBUMS && albumsTabBucketId != null -> {
                        albumsTabBucketId = null
                        albumsTabBucketName = null
                        refreshAlbumsPage()
                        updateChromeForCurrentTab()
                    }
                    currentTab == Tab.PHOTOS && (photosTabBucketId != null || filterVideosOnly) -> {
                        filterVideosOnly = false
                        photosTabBucketId = null
                        photosTabBucketName = null
                        refreshPhotosPage()
                        updateChromeForCurrentTab()
                    }
                    currentTab != Tab.PHOTOS -> mainPager.setCurrentItem(Tab.PHOTOS.index, true)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun updateChromeForCurrentTab() {
        val activeColor = ContextCompat.getColor(this, R.color.accent)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)

        tabPhotosIcon.setColorFilter(if (currentTab == Tab.PHOTOS) activeColor else inactiveColor)
        tabPhotosLabel.setTextColor(if (currentTab == Tab.PHOTOS) activeColor else inactiveColor)

        tabAlbumsIcon.setColorFilter(if (currentTab == Tab.ALBUMS) activeColor else inactiveColor)
        tabAlbumsLabel.setTextColor(if (currentTab == Tab.ALBUMS) activeColor else inactiveColor)

        tabVideosIcon.setColorFilter(if (currentTab == Tab.VIDEOS) activeColor else inactiveColor)
        tabVideosLabel.setTextColor(if (currentTab == Tab.VIDEOS) activeColor else inactiveColor)

        tabFavoritesIcon.setColorFilter(if (currentTab == Tab.FAVORITES) activeColor else inactiveColor)
        tabFavoritesLabel.setTextColor(if (currentTab == Tab.FAVORITES) activeColor else inactiveColor)

        val inAlbumDetail = currentTab == Tab.ALBUMS && albumsTabBucketId != null
        val inChipFilter = currentTab == Tab.PHOTOS && (photosTabBucketId != null || filterVideosOnly)

        categoryScroll.visibility = if (currentTab == Tab.PHOTOS) View.VISIBLE else View.GONE
        btnToggleHidden.visibility = if (currentTab == Tab.ALBUMS && !inAlbumDetail) View.VISIBLE else View.GONE
        btnAlbumBack.visibility = if (inAlbumDetail || inChipFilter) View.VISIBLE else View.GONE

        titleText.text = when {
            inAlbumDetail -> albumsTabBucketName ?: getString(R.string.tab_albums)
            inChipFilter -> photosTabBucketName ?: getString(R.string.app_name)
            currentTab == Tab.ALBUMS -> getString(R.string.tab_albums)
            currentTab == Tab.VIDEOS -> getString(R.string.tab_videos)
            currentTab == Tab.FAVORITES -> getString(R.string.tab_favorites)
            else -> getString(R.string.app_name)
        }

        val slot = pageSlots[currentTab.index]
        val c = when {
            currentTab == Tab.ALBUMS && !inAlbumDetail -> albumAdapter.itemCount
            slot != null -> slot.displayedPhotos.size
            else -> 0
        }
        if (c > 0) {
            countText.text = "$c"
            countText.visibility = View.VISIBLE
        } else {
            countText.visibility = View.GONE
        }
    }

    private fun queryFiltered(bucketId: String?, onlyFavs: Boolean, includeHidden: Boolean): List<PhotoEntry> {
        val raw = engine.queryPhotos(searchQuery, bucketId, onlyFavs, includeHidden)
        val deleted = EngineHolder.recentlyDeletedIds
        return if (deleted.isEmpty()) raw else raw.filter { it.id !in deleted }
    }

    private fun refreshAllPages(immediate: Boolean) {
        refreshPhotosPage(immediate)
        refreshAlbumsPage()
        refreshVideosPage()
        refreshFavoritesPage()
        updateChromeForCurrentTab()
    }

    private fun refreshPhotosPage(immediate: Boolean = false) {
        val slot = pageSlots[Tab.PHOTOS.index] ?: return
        val baseList = queryFiltered(photosTabBucketId, onlyFavs = false, includeHidden = photosTabBucketId != null)
        val list = if (filterVideosOnly) baseList.filter { it.isVideo } else baseList
        bindPhotoSlot(slot, list, showBadges = (photosTabBucketId == null), immediate = immediate)
        rebuildCategoryChips()
    }

    private fun refreshVideosPage() {
        val slot = pageSlots[Tab.VIDEOS.index] ?: return
        val list = queryFiltered(null, onlyFavs = false, includeHidden = false).filter { it.isVideo }
        bindPhotoSlot(slot, list, showBadges = true, immediate = false)
    }

    private fun refreshFavoritesPage() {
        val slot = pageSlots[Tab.FAVORITES.index] ?: return
        val list = queryFiltered(null, onlyFavs = true, includeHidden = true)
        bindPhotoSlot(slot, list, showBadges = true, immediate = false)
    }

    private fun refreshAlbumsPage() {
        val slot = pageSlots[Tab.ALBUMS.index] ?: return
        val bucketId = albumsTabBucketId
        if (bucketId == null) {
            if (slot.grid.adapter !== albumAdapter) {
                slot.grid.layoutManager = albumLayoutManager
                slot.grid.adapter = albumAdapter
            }
            slot.fastScroller.visibility = View.GONE
            val deleted = EngineHolder.recentlyDeletedIds
            val albums = engine.getAlbums(includeHiddenAlbums).filter { it.coverPhoto.id !in deleted }
            albumAdapter.submitAlbums(albums)

            if (albums.isEmpty() && !hasAnyMediaAccess()) {
                slot.emptyText.setText(R.string.permission_needed)
                slot.btnGrant.visibility = View.VISIBLE
                slot.emptyState.visibility = View.VISIBLE
            } else if (albums.isEmpty()) {
                slot.emptyText.setText(R.string.empty_gallery)
                slot.btnGrant.visibility = View.GONE
                slot.emptyState.visibility = View.VISIBLE
            } else {
                slot.emptyState.visibility = View.GONE
            }
        } else {
            val list = queryFiltered(bucketId, onlyFavs = false, includeHidden = true)
            bindPhotoSlot(slot, list, showBadges = false, immediate = false)
        }
        if (currentTab == Tab.ALBUMS) updateChromeForCurrentTab()
    }

    private fun bindPhotoSlot(
        slot: PageSlot,
        list: List<PhotoEntry>,
        showBadges: Boolean,
        immediate: Boolean
    ) {
        slot.displayedPhotos = list
        slot.lastPrefetchEnd = -1
        if (slot.tab == currentTab) {
            EngineHolder.currentPhotos = list
        }
        if (slot.grid.adapter !== slot.photoAdapter) {
            slot.grid.layoutManager = slot.photoLayoutManager
            slot.grid.adapter = slot.photoAdapter
        }
        slot.fastScroller.visibility = View.VISIBLE
        slot.photoAdapter.showCategoryBadges = showBadges
        slot.photoAdapter.setFavorites(engine.getFavoriteIds().toHashSet())

        if (immediate) {
            val rows = TimelineBuilder.buildMonthlyRows(list)
            slot.photoAdapter.submitRowsImmediate(rows)
            updateEmptyState(slot, list)
            if (slot.tab == currentTab) updateChromeForCurrentTab()
            return
        }

        lifecycleScope.launch(Dispatchers.Default) {
            val rows = TimelineBuilder.buildMonthlyRows(list)
            slot.photoAdapter.submitRowsAsync(rows)
            withContext(Dispatchers.Main) {
                updateEmptyState(slot, list)
                if (slot.tab == currentTab) updateChromeForCurrentTab()
            }
        }
    }

    private fun updateEmptyState(slot: PageSlot, list: List<PhotoEntry>) {
        if (list.isEmpty()) {
            slot.emptyText.setText(if (hasAnyMediaAccess()) R.string.empty_gallery else R.string.permission_needed)
            slot.btnGrant.visibility = if (hasAnyMediaAccess()) View.GONE else View.VISIBLE
            slot.emptyState.visibility = View.VISIBLE
        } else {
            slot.emptyState.visibility = View.GONE
        }
    }

    private fun rebuildCategoryChips() {
        val albums = engine.getAlbums(false)
        categoryChipsContainer.removeAllViews()

        addCategoryChip("Todas", null, isVideoChip = false)
        addCategoryChip("Videos", null, isVideoChip = true)
        albums.take(10).forEach { album ->
            addCategoryChip("${album.bucketName} (${album.photoCount})", album.bucketId, isVideoChip = false)
        }
    }

    private fun addCategoryChip(label: String, bucketId: String?, isVideoChip: Boolean) {
        val selected = if (isVideoChip) {
            filterVideosOnly
        } else {
            !filterVideosOnly && photosTabBucketId == bucketId
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(
                if (selected) Color.BLACK else ContextCompat.getColor(context, R.color.text_primary)
            )
            setPadding(30, 14, 30, 14)
            background = GradientDrawable().apply {
                cornerRadius = 40f
                setColor(
                    ContextCompat.getColor(
                        context,
                        if (selected) R.color.accent else R.color.bg_chip
                    )
                )
            }
            setOnClickListener {
                if (isVideoChip) {
                    filterVideosOnly = true
                    photosTabBucketId = null
                    photosTabBucketName = "Videos"
                } else {
                    filterVideosOnly = false
                    photosTabBucketId = bucketId
                    photosTabBucketName = if (bucketId == null) null else label.substringBeforeLast(" (")
                }
                refreshPhotosPage()
                updateChromeForCurrentTab()
            }
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = 14 }
        categoryChipsContainer.addView(tv, lp)
    }

    private fun togglePhotoSelection(id: Long) {
        if (!selectedIds.add(id)) {
            selectedIds.remove(id)
        }
        updateSelectionBar()
    }

    private fun updateSelectionBar() {
        val active = selectedIds.isNotEmpty()
        selectionBar.visibility = if (active) View.VISIBLE else View.GONE
        topBar.visibility = if (active) View.GONE else View.VISIBLE
        selCountText.text = "${selectedIds.size}"
        val snap = selectedIds.toSet()
        pageSlots.filterNotNull().forEach { it.photoAdapter.setSelectionState(active, snap) }
    }

    private fun exitSelectionMode() {
        if (selectedIds.isEmpty()) return
        selectedIds.clear()
        updateSelectionBar()
    }

    private fun currentVisiblePhotos(): List<PhotoEntry> =
        pageSlots[currentTab.index]?.displayedPhotos ?: emptyList()

    private fun favoriteSelected() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        EngineHolder.appIoScope.launch {
            ids.forEach { engine.toggleFavorite(it) }
            val favs = engine.getFavoriteIds().toHashSet()
            withContext(Dispatchers.Main) {
                pageSlots.filterNotNull().forEach { it.photoAdapter.setFavorites(favs) }
                exitSelectionMode()
                refreshFavoritesPage()
                if (currentTab == Tab.FAVORITES) updateChromeForCurrentTab()
            }
        }
    }

    private fun showMoveCopySheet() {
        val chosen = currentVisiblePhotos().filter { it.id in selectedIds }
        if (chosen.isEmpty()) return
        SheetHelper.showActions(
            context = this,
            title = "Organizar ${chosen.size} elementos",
            items = listOf(
                SheetActionItem(
                    iconRes = R.drawable.ic_folder_move,
                    title = "Copiar a carpeta / álbum",
                    subtitle = "Crea una copia ordenada en Pictures/<Carpeta>",
                    tintRes = R.color.accent
                ) { promptTargetFolderAndExecute(chosen, moveOriginalToTrash = false) },
                SheetActionItem(
                    iconRes = R.drawable.ic_trash,
                    title = "Mover a carpeta / álbum",
                    subtitle = "Copia al destino y envía los originales a Papelera",
                    tintRes = R.color.favorite
                ) { promptTargetFolderAndExecute(chosen, moveOriginalToTrash = true) }
            )
        )
    }

    private fun promptTargetFolderAndExecute(chosen: List<PhotoEntry>, moveOriginalToTrash: Boolean) {
        val input = EditText(this).apply {
            setText("VisorFlashGrid")
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_secondary))
            hint = "Nombre de carpeta"
        }
        val box = LinearLayout(this).apply {
            setPadding(52, 20, 52, 8)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (moveOriginalToTrash) "Mover a carpeta" else "Copiar a carpeta")
            .setView(box)
            .setPositiveButton("Aceptar") { _, _ ->
                val folder = input.text.toString().trim().ifEmpty { "VisorFlashGrid" }
                executeCopyOrMove(chosen, folder, moveOriginalToTrash)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun executeCopyOrMove(chosen: List<PhotoEntry>, folder: String, moveToTrash: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            var copiedCount = 0
            val copiedSourceIds = ArrayList<PhotoEntry>()

            for (entry in chosen) {
                val bytes = if (entry.path.isNotEmpty() && File(entry.path).canRead()) {
                    runCatching { File(entry.path).readBytes() }.getOrNull()
                } else {
                    BitmapUtils.readUriBytes(applicationContext, Uri.parse(entry.uri))
                }
                if (bytes != null) {
                    val mime = entry.mimeType.ifEmpty { if (entry.isVideo) "video/mp4" else "image/jpeg" }
                    val saved = BitmapUtils.saveBytesToGallery(
                        applicationContext,
                        entry.displayName,
                        mime,
                        bytes,
                        subFolder = folder
                    )
                    if (saved != null) {
                        copiedCount++
                        copiedSourceIds.add(entry)
                    }
                }
            }

            withContext(Dispatchers.Main) {
                if (copiedCount == 0) {
                    Toast.makeText(this@MainActivity, "No se pudieron copiar archivos", Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                Toast.makeText(this@MainActivity, "$copiedCount guardados en $folder", Toast.LENGTH_SHORT).show()
                if (moveToTrash && copiedSourceIds.isNotEmpty()) {
                    val uris = copiedSourceIds.map { Uri.parse(it.uri) }
                    pendingTrashIds = copiedSourceIds.map { it.id }
                    val pending = MediaStore.createTrashRequest(contentResolver, uris, true)
                    trashLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                } else {
                    exitSelectionMode()
                    syncMediaStoreInBackground()
                }
            }
        }
    }

    private fun shareSelected(stripMetadata: Boolean) {
        val chosen = currentVisiblePhotos().filter { it.id in selectedIds }
        if (chosen.isEmpty()) return

        if (!stripMetadata) {
            val uris = ArrayList(chosen.map { Uri.parse(it.uri) })
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = chosen.first().mimeType.ifEmpty { "image/*" }
                    putExtra(Intent.EXTRA_STREAM, uris.first())
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "*/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                }
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(intent, getString(R.string.share)))
            exitSelectionMode()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val cleanDir = File(cacheDir, "shared_clean").apply {
                mkdirs()
                listFiles()?.forEach { it.delete() }
            }
            val cleanUris = ArrayList<Uri>()
            for (entry in chosen) {
                if (entry.isVideo) continue
                val ext = entry.displayName.substringAfterLast('.', "jpg")
                val outFile = File(cleanDir, "clean_${entry.id}.$ext")
                val ok = runCatching {
                    if (entry.path.isNotEmpty() && File(entry.path).canRead()) {
                        engine.exportCleanCopy(entry.path, outFile.absolutePath)
                    } else {
                        val bytes = BitmapUtils.readUriBytes(applicationContext, Uri.parse(entry.uri))
                            ?: return@runCatching
                        engine.exportCleanCopyFromBytes(bytes, outFile.absolutePath)
                    }
                }.isSuccess
                if (ok && outFile.exists()) {
                    cleanUris.add(
                        FileProvider.getUriForFile(
                            applicationContext,
                            "${packageName}.fileprovider",
                            outFile
                        )
                    )
                }
            }
            withContext(Dispatchers.Main) {
                if (cleanUris.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No se pudo limpiar metadatos", Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                val intent = if (cleanUris.size == 1) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_STREAM, cleanUris.first())
                    }
                } else {
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "image/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, cleanUris)
                    }
                }
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(intent, "Compartir sin GPS/EXIF"))
                exitSelectionMode()
            }
        }
    }

    private fun trashSelected() {
        val chosen = currentVisiblePhotos().filter { it.id in selectedIds }
        if (chosen.isEmpty()) return
        val uris = chosen.map { Uri.parse(it.uri) }
        try {
            pendingTrashIds = chosen.map { it.id }
            val pending = MediaStore.createTrashRequest(contentResolver, uris, true)
            trashLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
        } catch (e: Exception) {
            pendingTrashIds = emptyList()
            Toast.makeText(this, "No se pudo enviar a papelera: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun prefetchAhead(slot: PageSlot, lastVisible: Int, count: Int) {
        val list = slot.displayedPhotos
        if (list.isEmpty() || lastVisible < 0) return
        val cell = slot.photoAdapter.rowAt(lastVisible)
        val flatPos = (cell as? TimelineRow.PhotoCell)?.flatIndex ?: return
        val start = (flatPos + 1).coerceAtMost(list.size)
        val end = (start + count).coerceAtMost(list.size)
        if (start >= end || end <= slot.lastPrefetchEnd) return
        slot.lastPrefetchEnd = end

        val slice = list.subList(start, end)
        slot.lookaheadJob?.cancel()
        slot.lookaheadJob = lifecycleScope.launch(lookaheadDispatcher) {
            val ctx = applicationContext
            for (entry in slice) {
                ensureActive()
                BitmapUtils.prewarmThumbnail(ctx, engine, entry)
            }
        }
    }

    private fun startBackgroundWarmup() {
        val slot = pageSlots[Tab.PHOTOS.index] ?: return
        val snapshot = slot.displayedPhotos
        if (isScrolling || warmupJob?.isActive == true || snapshot.isEmpty()) return

        warmupJob = lifecycleScope.launch(warmupDispatcher) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val ctx = applicationContext
            for (entry in snapshot) {
                ensureActive()
                if (isScrolling) break
                if (!engine.hasCachedThumbnail(entry.id, entry.dateModifiedSec)) {
                    BitmapUtils.prewarmThumbnail(ctx, engine, entry)
                }
            }
        }
    }

    private fun updatePermissionStateAndSync() {
        val fullAccess = hasFullMediaAccess()
        val partialAccess = !fullAccess && hasPartialMediaAccess()
        partialBanner.visibility = if (partialAccess) View.VISIBLE else View.GONE

        if (fullAccess || partialAccess) {
            syncMediaStoreInBackground()
        } else {
            refreshAllPages(immediate = true)
        }
    }

    private fun syncMediaStoreInBackground() {
        if (syncJob?.isActive == true) return
        syncJob = lifecycleScope.launch(Dispatchers.IO) {
            val rawScanned = MediaStoreScanner.scanAll(applicationContext)
            val rawIds = rawScanned.mapTo(HashSet(rawScanned.size)) { it.id }
            EngineHolder.recentlyDeletedIds.retainAll(rawIds)
            val scanned = if (EngineHolder.recentlyDeletedIds.isEmpty()) {
                rawScanned
            } else {
                rawScanned.filter { it.id !in EngineHolder.recentlyDeletedIds }
            }

            val existing = engine.getCachedPhotos(0u, 100_000u)
            val changed = !entriesMatch(existing, scanned)
            if (changed) {
                engine.syncIndex(scanned)
            }

            withContext(Dispatchers.Main) {
                if (changed || (pageSlots[Tab.PHOTOS.index]?.displayedPhotos?.isEmpty() == true)) {
                    refreshAllPages(immediate = false)
                }
                startBackgroundWarmup()
            }
        }
    }

    private fun entriesMatch(a: List<PhotoEntry>, b: List<PhotoEntry>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i].id != b[i].id || a[i].dateModifiedSec != b[i].dateModifiedSec || a[i].bucketId != b[i].bucketId) {
                return false
            }
        }
        return true
    }

    private fun hasFullMediaAccess(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasPartialMediaAccess(): Boolean =
        (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
                PackageManager.PERMISSION_GRANTED)

    private fun hasAnyMediaAccess(): Boolean = hasFullMediaAccess() || hasPartialMediaAccess()

    private fun requestMediaPermissions() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
        } else {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
        }
        permissionLauncher.launch(perms)
    }

    private class PagerHolder(itemView: View) : RecyclerView.ViewHolder(itemView)
}
