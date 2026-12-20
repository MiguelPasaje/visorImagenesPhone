package com.visor.rapido

import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.photo_core.EditParams
import uniffi.photo_core.PhotoEngine
import java.io.File

class PhotoEditorActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_NAME = "extra_name"
    }

    private val filterNames = listOf(
        "Original",
        "Belleza",
        "Vívido",
        "Cálido",
        "Frío",
        "B&N Pro",
        "Cine"
    )

    private lateinit var engine: PhotoEngine
    private lateinit var preview: ImageView
    private lateinit var cropOverlay: CropOverlayView
    private lateinit var filterChips: LinearLayout
    private lateinit var panelFilters: View
    private lateinit var panelAdjust: View
    private lateinit var panelCrop: View
    private lateinit var tabFilters: TextView
    private lateinit var tabAdjust: TextView
    private lateinit var tabCrop: TextView

    private lateinit var seekSmooth: SeekBar
    private lateinit var seekBrightness: SeekBar
    private lateinit var seekContrast: SeekBar
    private lateinit var seekSaturation: SeekBar
    private lateinit var seekWarmth: SeekBar
    private lateinit var seekSharpness: SeekBar
    private lateinit var seekVignette: SeekBar

    private var sourceBytes: ByteArray? = null
    private var sourceName = "edited.jpg"
    private var rotateSteps = 0
    private var flipH = false
    private var flipV = false
    private var filterPreset = 0
    private var cropRect = RectF(0f, 0f, 1f, 1f)
    private var cropModeActive = false
    private var previewJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_editor)

        engine = EngineHolder.get(this)
        preview = findViewById(R.id.edPreview)
        cropOverlay = findViewById(R.id.cropOverlay)
        filterChips = findViewById(R.id.edFilterChips)
        panelFilters = findViewById(R.id.edPanelFilters)
        panelAdjust = findViewById(R.id.edPanelAdjust)
        panelCrop = findViewById(R.id.edPanelCrop)
        tabFilters = findViewById(R.id.edTabFilters)
        tabAdjust = findViewById(R.id.edTabAdjust)
        tabCrop = findViewById(R.id.edTabCrop)

        seekSmooth = findViewById(R.id.seekSmooth)
        seekBrightness = findViewById(R.id.seekBrightness)
        seekContrast = findViewById(R.id.seekContrast)
        seekSaturation = findViewById(R.id.seekSaturation)
        seekWarmth = findViewById(R.id.seekWarmth)
        seekSharpness = findViewById(R.id.seekSharpness)
        seekVignette = findViewById(R.id.seekVignette)

        val uriStr = intent.getStringExtra(EXTRA_URI)
        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        sourceName = intent.getStringExtra(EXTRA_NAME) ?: "foto.jpg"

        findViewById<ImageButton>(R.id.btnEdCancel).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnEdSave).setOnClickListener { saveEditedCopy() }
        findViewById<TextView>(R.id.btnEdReset).setOnClickListener { resetAll() }

        tabFilters.setOnClickListener { switchPanel(0) }
        tabAdjust.setOnClickListener { switchPanel(1) }
        tabCrop.setOnClickListener { switchPanel(2) }

        findViewById<Button>(R.id.btnEdRotate).setOnClickListener {
            rotateSteps = (rotateSteps + 1) % 4
            renderPreview()
        }
        findViewById<Button>(R.id.btnEdFlip).setOnClickListener {
            flipH = !flipH
            renderPreview()
        }
        findViewById<Button>(R.id.btnEdFlipV).setOnClickListener {
            flipV = !flipV
            renderPreview()
        }

        findViewById<Button>(R.id.btnCropFull).setOnClickListener { applyCropPreset(0f, 0f, 1f, 1f) }
        findViewById<Button>(R.id.btnCrop11).setOnClickListener { applyCropPreset(0.15f, 0.15f, 0.85f, 0.85f) }
        findViewById<Button>(R.id.btnCrop43).setOnClickListener { applyCropPreset(0.08f, 0.12f, 0.92f, 0.88f) }
        findViewById<Button>(R.id.btnCrop169).setOnClickListener { applyCropPreset(0.05f, 0.22f, 0.95f, 0.78f) }

        cropOverlay.onCropChanged = { r -> cropRect.set(r) }

        val seekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) renderPreview(debounced = true)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }
        listOf(seekSmooth, seekBrightness, seekContrast, seekSaturation, seekWarmth, seekSharpness, seekVignette)
            .forEach { it.setOnSeekBarChangeListener(seekListener) }

        rebuildFilterChips()

        lifecycleScope.launch(Dispatchers.IO) {
            sourceBytes = when {
                path.isNotEmpty() && File(path).canRead() -> runCatching { File(path).readBytes() }.getOrNull()
                uriStr != null -> BitmapUtils.readUriBytes(applicationContext, Uri.parse(uriStr))
                else -> null
            }
            withContext(Dispatchers.Main) {
                if (sourceBytes == null) {
                    Toast.makeText(this@PhotoEditorActivity, "No se pudo abrir la imagen", Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    renderPreview()
                }
            }
        }
    }

    private fun switchPanel(index: Int) {
        cropModeActive = (index == 2)
        panelFilters.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelAdjust.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelCrop.visibility = if (index == 2) View.VISIBLE else View.GONE
        cropOverlay.visibility = if (cropModeActive) View.VISIBLE else View.GONE

        val active = ContextCompat.getColor(this, R.color.accent)
        val inactive = ContextCompat.getColor(this, R.color.text_secondary)
        tabFilters.setTextColor(if (index == 0) active else inactive)
        tabAdjust.setTextColor(if (index == 1) active else inactive)
        tabCrop.setTextColor(if (index == 2) active else inactive)

        if (cropModeActive) {
            cropOverlay.setNormalizedCrop(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom)
        }
        renderPreview()
    }

    private fun applyCropPreset(l: Float, t: Float, r: Float, b: Float) {
        cropRect.set(l, t, r, b)
        cropOverlay.setNormalizedCrop(l, t, r, b)
    }

    private fun resetAll() {
        rotateSteps = 0
        flipH = false
        flipV = false
        filterPreset = 0
        cropRect.set(0f, 0f, 1f, 1f)
        cropOverlay.setNormalizedCrop(0f, 0f, 1f, 1f)
        seekSmooth.progress = 0
        seekBrightness.progress = 50
        seekContrast.progress = 50
        seekSaturation.progress = 50
        seekWarmth.progress = 50
        seekSharpness.progress = 0
        seekVignette.progress = 0
        rebuildFilterChips()
        renderPreview()
    }

    private fun rebuildFilterChips() {
        filterChips.removeAllViews()
        filterNames.forEachIndexed { idx, label ->
            val selected = filterPreset == idx
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(if (selected) Color.BLACK else ContextCompat.getColor(context, R.color.text_primary))
                setPadding(30, 16, 30, 16)
                background = GradientDrawable().apply {
                    cornerRadius = 36f
                    setColor(
                        ContextCompat.getColor(
                            context,
                            if (selected) R.color.accent else R.color.bg_elevated
                        )
                    )
                }
                setOnClickListener {
                    filterPreset = idx
                    rebuildFilterChips()
                    renderPreview()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 14 }
            filterChips.addView(tv, lp)
        }
    }

    private fun currentParams(ignoreCropForOverlay: Boolean = false): EditParams {
        val cl = if (ignoreCropForOverlay) 0f else cropRect.left
        val ct = if (ignoreCropForOverlay) 0f else cropRect.top
        val cr = if (ignoreCropForOverlay) 1f else cropRect.right
        val cb = if (ignoreCropForOverlay) 1f else cropRect.bottom

        return EditParams(
            rotate90Steps = rotateSteps.toUByte(),
            flipH = flipH,
            flipV = flipV,
            cropLeft = cl,
            cropTop = ct,
            cropRight = cr,
            cropBottom = cb,
            brightness = (seekBrightness.progress - 50) / 100f,
            contrast = 0.5f + (seekContrast.progress / 100f),
            saturation = seekSaturation.progress / 50f,
            warmth = (seekWarmth.progress - 50) / 50f,
            sharpness = seekSharpness.progress / 100f,
            smooth = seekSmooth.progress / 100f,
            vignette = seekVignette.progress / 100f,
            filterPreset = filterPreset.toUByte(),
        )
    }

    private fun renderPreview(debounced: Boolean = false) {
        val bytes = sourceBytes ?: return
        val params = currentParams(ignoreCropForOverlay = cropModeActive)
        previewJob?.cancel()
        previewJob = lifecycleScope.launch(Dispatchers.IO) {
            if (debounced) delay(45)
            val decoded = runCatching {
                engine.previewEditFromBytes(bytes, params, 1080u)
            }.getOrNull() ?: return@launch
            val bmp = BitmapUtils.toBitmap(decoded)
            withContext(Dispatchers.Main) {
                preview.setImageBitmap(bmp)
                if (cropModeActive) {
                    cropOverlay.post { cropOverlay.setImageDimensions(bmp.width, bmp.height) }
                }
            }
        }
    }

    private fun saveEditedCopy() {
        val bytes = sourceBytes ?: return
        val params = currentParams(ignoreCropForOverlay = false)
        Toast.makeText(this, "Guardando copia...", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch(Dispatchers.IO) {
            val tmp = File(cacheDir, "edit_out_${System.currentTimeMillis()}.jpg")
            val ok = runCatching {
                engine.saveEditedFromBytes(bytes, params, tmp.absolutePath)
            }.isSuccess

            val savedUri = if (ok && tmp.exists()) {
                val base = sourceName.substringBeforeLast('.')
                val outName = "${base}_edit_${System.currentTimeMillis()}.jpg"
                val outBytes = tmp.readBytes()
                tmp.delete()
                BitmapUtils.saveBytesToGallery(applicationContext, outName, "image/jpeg", outBytes)
            } else {
                null
            }

            withContext(Dispatchers.Main) {
                if (savedUri != null) {
                    Toast.makeText(this@PhotoEditorActivity, "Guardada en Pictures/VisorFlashGrid", Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    Toast.makeText(this@PhotoEditorActivity, "Error al guardar", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
