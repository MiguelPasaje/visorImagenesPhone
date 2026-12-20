package com.visor.rapido

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import uniffi.photo_core.DecodedImage
import uniffi.photo_core.PhotoEngine
import uniffi.photo_core.PhotoEntry
import java.io.File
import java.nio.ByteBuffer

object BitmapUtils {
    private const val THUMB_TARGET_SIZE = 256

    fun toBitmap(decoded: DecodedImage): Bitmap {
        val w = decoded.width.toInt().coerceAtLeast(1)
        val h = decoded.height.toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(decoded.rgbaBytes))
        return bitmap
    }

    fun readUriBytes(context: Context, uri: Uri): ByteArray? {
        return context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }

    fun prewarmThumbnail(context: Context, engine: PhotoEngine, entry: PhotoEntry) {
        if (engine.hasCachedThumbnail(entry.id, entry.dateModifiedSec)) return
        loadThumbnailBitmap(context, engine, entry)
    }

    fun loadThumbnailBitmap(context: Context, engine: PhotoEngine, entry: PhotoEntry): Bitmap? {
        engine.getCachedThumbnail(entry.id, entry.dateModifiedSec)?.let {
            return toBitmap(it)
        }

        if (entry.isVideo) {
            val videoThumb = loadVideoThumbnail(context, Uri.parse(entry.uri), entry.path)
            if (videoThumb != null) {
                val scaled = scaleAndRotateBitmap(videoThumb, THUMB_TARGET_SIZE, 0)
                storeBitmapInRustCache(engine, entry.id, entry.dateModifiedSec, scaled)
                return scaled
            }
            return null
        }

        // Fast path 1: Rust reads only the EXIF header (~64 KB) and decodes embedded thumbnail
        if (entry.path.isNotEmpty()) {
            engine.tryExifThumbnailFromPath(entry.id, entry.dateModifiedSec, entry.path)?.let {
                return toBitmap(it)
            }
        }

        // Fast path 2: libjpeg-turbo inSampleSize DCT downscale via BitmapFactory -> cache in Rust
        val fastBitmap = decodeThumbWithSampleSize(context, entry, THUMB_TARGET_SIZE)
            ?: decodeWithAndroidFallback(context, Uri.parse(entry.uri), THUMB_TARGET_SIZE)

        if (fastBitmap != null) {
            storeBitmapInRustCache(engine, entry.id, entry.dateModifiedSec, fastBitmap)
            return fastBitmap
        }

        if (entry.path.isNotEmpty()) {
            runCatching {
                return toBitmap(engine.getThumbnailFromPath(entry.id, entry.dateModifiedSec, entry.path))
            }
        }

        val bytes = readUriBytes(context, Uri.parse(entry.uri)) ?: return null
        return runCatching {
            toBitmap(engine.getThumbnailFromBytes(entry.id, entry.dateModifiedSec, bytes))
        }.getOrNull()
    }

    private fun loadVideoThumbnail(context: Context, uri: Uri, path: String): Bitmap? {
        try {
            return context.contentResolver.loadThumbnail(uri, Size(THUMB_TARGET_SIZE, THUMB_TARGET_SIZE), null)
        } catch (_: Throwable) {
            // Fallback to MediaMetadataRetriever
        }
        val retriever = MediaMetadataRetriever()
        return try {
            if (path.isNotEmpty() && File(path).canRead()) {
                retriever.setDataSource(path)
            } else {
                retriever.setDataSource(context, uri)
            }
            retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun saveBytesToGallery(
        context: Context,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
        subFolder: String = "VisorFlashGrid"
    ): Uri? {
        val isVideo = mimeType.startsWith("video/")
        val collection = if (isVideo) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val baseDir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$baseDir/$subFolder")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val outUri = context.contentResolver.insert(collection, values) ?: return null
        return try {
            context.contentResolver.openOutputStream(outUri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            context.contentResolver.update(outUri, values, null, null)
            outUri
        } catch (_: Throwable) {
            runCatching { context.contentResolver.delete(outUri, null, null) }
            null
        }
    }

    private fun decodeThumbWithSampleSize(
        context: Context,
        entry: PhotoEntry,
        targetSize: Int
    ): Bitmap? {
        val uri = Uri.parse(entry.uri)
        val hasReadablePath = entry.path.isNotEmpty() && File(entry.path).canRead()

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (hasReadablePath) {
            BitmapFactory.decodeFile(entry.path, bounds)
        } else {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
        }

        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var inSampleSize = 1
        val halfW = srcW / 2
        val halfH = srcH / 2
        while ((halfW / inSampleSize) >= targetSize && (halfH / inSampleSize) >= targetSize) {
            inSampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val decoded = if (hasReadablePath) {
            BitmapFactory.decodeFile(entry.path, decodeOpts)
        } else {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        } ?: return null

        val degrees = readExifRotationDegrees(context, entry, uri, hasReadablePath)
        return scaleAndRotateBitmap(decoded, targetSize, degrees)
    }

    private fun readExifRotationDegrees(
        context: Context,
        entry: PhotoEntry,
        uri: Uri,
        hasReadablePath: Boolean
    ): Int {
        val mediaStoreOrient = entry.orientation.toInt()
        if (mediaStoreOrient == 90 || mediaStoreOrient == 180 || mediaStoreOrient == 270) {
            return mediaStoreOrient
        }
        return try {
            val exif = if (hasReadablePath) {
                ExifInterface(entry.path)
            } else {
                context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
            }
            when (exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun scaleAndRotateBitmap(src: Bitmap, maxSide: Int, degrees: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        val scale = if (longest > maxSide && longest > 0) maxSide.toFloat() / longest.toFloat() else 1f

        if (scale == 1f && degrees == 0 && src.config == Bitmap.Config.ARGB_8888) {
            return src
        }

        val matrix = Matrix()
        if (scale != 1f) {
            matrix.postScale(scale, scale)
        }
        if (degrees != 0) {
            matrix.postRotate(degrees.toFloat())
        }

        val out = Bitmap.createBitmap(src, 0, 0, w, h, matrix, true)
        if (out != src) {
            src.recycle()
        }
        return if (out.config == Bitmap.Config.ARGB_8888) {
            out
        } else {
            val argb = out.copy(Bitmap.Config.ARGB_8888, false)
            if (argb != out) out.recycle()
            argb
        }
    }

    private fun storeBitmapInRustCache(
        engine: PhotoEngine,
        id: Long,
        dateModifiedSec: Long,
        bitmap: Bitmap
    ) {
        if (bitmap.config != Bitmap.Config.ARGB_8888) return
        val buf = ByteBuffer.allocate(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(buf)
        engine.storeCachedThumbnail(
            id = id,
            dateModifiedSec = dateModifiedSec,
            width = bitmap.width.toUInt(),
            height = bitmap.height.toUInt(),
            rgbaBytes = buf.array()
        )
    }

    fun loadViewerBitmap(
        context: Context,
        engine: PhotoEngine,
        entry: PhotoEntry,
        maxDim: Int = 2560
    ): Bitmap? {
        val maxU = maxDim.toUInt()
        engine.getCachedViewerImage(entry.id, maxU)?.let {
            return toBitmap(it)
        }

        if (entry.path.isNotEmpty()) {
            try {
                return toBitmap(engine.decodeViewerImageFromPath(entry.id, entry.path, maxU))
            } catch (_: Throwable) {
                // Fallback to ContentResolver
            }
        }

        val uri = Uri.parse(entry.uri)
        val bytes = readUriBytes(context, uri)
        if (bytes != null) {
            try {
                return toBitmap(engine.decodeViewerImageFromBytes(entry.id, bytes, maxU))
            } catch (_: Throwable) {
                // Fallback to ImageDecoder
            }
        }

        return decodeWithAndroidFallback(context, uri, maxDim)
    }

    fun loadExternalUriBitmap(
        context: Context,
        engine: PhotoEngine,
        uri: Uri,
        maxDim: Int = 2560
    ): Bitmap? {
        val bytes = readUriBytes(context, uri)
        if (bytes != null) {
            try {
                val tempId = uri.toString().hashCode().toLong()
                return toBitmap(engine.decodeViewerImageFromBytes(tempId, bytes, maxDim.toUInt()))
            } catch (_: Throwable) {
                // Fallback to ImageDecoder
            }
        }
        return decodeWithAndroidFallback(context, uri, maxDim)
    }

    private fun decodeWithAndroidFallback(context: Context, uri: Uri, maxSide: Int): Bitmap? {
        return try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val size: Size = info.size
                val longest = maxOf(size.width, size.height)
                if (longest > maxSide && longest > 0) {
                    val scale = maxSide.toFloat() / longest.toFloat()
                    decoder.setTargetSize(
                        (size.width * scale).toInt().coerceAtLeast(1),
                        (size.height * scale).toInt().coerceAtLeast(1)
                    )
                }
            }
        } catch (_: Throwable) {
            null
        }
    }
}
