package com.visor.rapido

import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.photo_core.PhotoEngine
import uniffi.photo_core.VaultItem
import java.nio.ByteBuffer

class VaultActivity : AppCompatActivity() {

    private lateinit var engine: PhotoEngine
    private lateinit var vaultGrid: RecyclerView
    private lateinit var emptyText: TextView
    private lateinit var countText: TextView

    private var vaultKey: ByteArray? = null
    private var items: List<VaultItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vault)

        engine = EngineHolder.get(this)
        vaultGrid = findViewById(R.id.vaultGrid)
        emptyText = findViewById(R.id.vaultEmptyText)
        countText = findViewById(R.id.vaultCountText)

        vaultGrid.layoutManager = GridLayoutManager(this, 3)
        findViewById<TextView>(R.id.btnVaultBack).setOnClickListener { finish() }

        VaultKeyManager.authenticate(
            activity = this,
            title = "Bóveda privada",
            subtitle = "Verifica tu identidad para descifrar tus fotos",
            onSuccess = {
                vaultKey = VaultKeyManager.getOrCreateVaultKey(this)
                loadVaultItems()
            },
            onError = { msg ->
                Toast.makeText(this, "Acceso denegado: $msg", Toast.LENGTH_SHORT).show()
                finish()
            }
        )
    }

    private fun loadVaultItems() {
        val key = vaultKey ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val loaded = runCatching { engine.vaultListItems(key) }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                items = loaded
                countText.text = "${loaded.size}"
                vaultGrid.adapter = VaultAdapter()
                emptyText.visibility = if (loaded.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun openVaultItem(item: VaultItem) {
        val key = vaultKey ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val decoded = runCatching {
                engine.vaultReadViewerImage(key, item.vaultId, 2048u)
            }.getOrNull()

            withContext(Dispatchers.Main) {
                if (decoded == null) {
                    Toast.makeText(this@VaultActivity, "No se pudo descifrar", Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                val imgView = ZoomableImageView(this@VaultActivity).apply {
                    setImageBitmap(BitmapUtils.toBitmap(decoded))
                    minimumHeight = 900
                }
                MaterialAlertDialogBuilder(this@VaultActivity)
                    .setTitle(item.originalName)
                    .setView(imgView)
                    .setPositiveButton("Cerrar", null)
                    .setNeutralButton("Restaurar") { _, _ -> restoreItem(item) }
                    .setNegativeButton("Eliminar") { _, _ -> deleteItem(item) }
                    .show()
            }
        }
    }

    private fun restoreItem(item: VaultItem) {
        val key = vaultKey ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                val raw = engine.vaultReadRawBytes(key, item.vaultId)
                val uri = BitmapUtils.saveBytesToGallery(
                    applicationContext,
                    item.originalName,
                    item.mimeType.ifEmpty { "image/jpeg" },
                    raw
                )
                if (uri != null) {
                    engine.vaultDeleteItem(item.vaultId)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)

            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@VaultActivity,
                    if (ok) "Restaurada en Pictures/VisorFlashGrid" else "No se pudo restaurar",
                    Toast.LENGTH_SHORT
                ).show()
                loadVaultItems()
            }
        }
    }

    private fun deleteItem(item: VaultItem) {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { engine.vaultDeleteItem(item.vaultId) }
            withContext(Dispatchers.Main) { loadVaultItems() }
        }
    }

    inner class VaultAdapter : RecyclerView.Adapter<VaultAdapter.Holder>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false)
            val iv = v.findViewById<ImageView>(R.id.thumbImage)
            iv.layoutParams = iv.layoutParams.apply { height = 340 }
            return Holder(v, iv)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            if (item.thumbWidth > 0u && item.thumbHeight > 0u && item.thumbRgba.isNotEmpty()) {
                val bmp = Bitmap.createBitmap(
                    item.thumbWidth.toInt(),
                    item.thumbHeight.toInt(),
                    Bitmap.Config.ARGB_8888
                )
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(item.thumbRgba))
                holder.imageView.setImageBitmap(bmp)
            } else {
                holder.imageView.setImageDrawable(null)
            }
            holder.itemView.setOnClickListener { openVaultItem(item) }
        }

        inner class Holder(v: View, val imageView: ImageView) : RecyclerView.ViewHolder(v)
    }
}
