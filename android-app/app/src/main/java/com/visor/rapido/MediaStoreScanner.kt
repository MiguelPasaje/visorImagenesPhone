package com.visor.rapido

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import uniffi.photo_core.PhotoEntry
import java.io.File

object MediaStoreScanner {
    private val IMAGE_PROJECTION = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DATA,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.MIME_TYPE,
        MediaStore.Images.Media.WIDTH,
        MediaStore.Images.Media.HEIGHT,
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.DATE_TAKEN,
        MediaStore.Images.Media.DATE_MODIFIED,
        MediaStore.Images.Media.ORIENTATION,
        MediaStore.Images.Media.BUCKET_ID,
        MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Images.Media.RELATIVE_PATH,
    )

    private val VIDEO_PROJECTION = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DATA,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.MIME_TYPE,
        MediaStore.Video.Media.WIDTH,
        MediaStore.Video.Media.HEIGHT,
        MediaStore.Video.Media.SIZE,
        MediaStore.Video.Media.DATE_TAKEN,
        MediaStore.Video.Media.DATE_MODIFIED,
        MediaStore.Video.Media.DURATION,
        MediaStore.Video.Media.BUCKET_ID,
        MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Video.Media.RELATIVE_PATH,
    )

    fun scanAll(context: Context): List<PhotoEntry> {
        val result = ArrayList<PhotoEntry>(1024)
        scanImages(context, result)
        if (hasVideoAccess(context)) {
            scanVideos(context, result)
        }

        // Exact same sort order as Rust `sort_entries_desc`
        result.sortWith(
            compareByDescending<PhotoEntry> { it.dateTakenMs }
                .thenByDescending { it.dateModifiedSec }
                .thenByDescending { it.id }
        )
        return result
    }

    private fun scanImages(context: Context, out: MutableList<PhotoEntry>) {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC, ${MediaStore.Images.Media._ID} DESC"

        context.contentResolver.query(collection, IMAGE_PROJECTION, null, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val dataCol = cursor.getColumnIndex(MediaStore.Images.Media.DATA)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
            val widthCol = cursor.getColumnIndex(MediaStore.Images.Media.WIDTH)
            val heightCol = cursor.getColumnIndex(MediaStore.Images.Media.HEIGHT)
            val sizeCol = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
            val takenCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
            val modCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
            val orientCol = cursor.getColumnIndex(MediaStore.Images.Media.ORIENTATION)
            val bucketIdCol = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_ID)
            val bucketNameCol = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            val relPathCol = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val uri = ContentUris.withAppendedId(collection, id).toString()
                val path = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                val displayName = cursor.getString(nameCol).orEmpty()
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else "image/*"
                val width = if (widthCol >= 0) cursor.getInt(widthCol).coerceAtLeast(0).toUInt() else 0u
                val height = if (heightCol >= 0) cursor.getInt(heightCol).coerceAtLeast(0).toUInt() else 0u
                val sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol).coerceAtLeast(0L).toULong() else 0uL
                val dateMod = if (modCol >= 0) cursor.getLong(modCol).coerceAtLeast(0L) else 0L
                val rawTaken = if (takenCol >= 0) cursor.getLong(takenCol) else 0L
                val dateTaken = if (rawTaken > 0L) rawTaken else dateMod * 1000L
                val orientation = if (orientCol >= 0) cursor.getInt(orientCol).coerceIn(0, 360).toUShort() else 1u
                val relPath = if (relPathCol >= 0) cursor.getString(relPathCol).orEmpty() else ""
                val rawBucketName = if (bucketNameCol >= 0) cursor.getString(bucketNameCol).orEmpty() else ""
                val bucketName = deriveBucketName(rawBucketName, relPath, path)
                val rawBucketId = if (bucketIdCol >= 0) cursor.getString(bucketIdCol).orEmpty() else ""
                val bucketId = rawBucketId.ifEmpty { bucketName.lowercase() }

                out.add(
                    PhotoEntry(
                        id = id,
                        uri = uri,
                        path = path,
                        displayName = displayName,
                        mimeType = mime,
                        width = width,
                        height = height,
                        sizeBytes = sizeBytes,
                        dateTakenMs = dateTaken,
                        dateModifiedSec = dateMod,
                        orientation = orientation,
                        bucketId = bucketId,
                        bucketName = bucketName,
                        isVideo = false,
                        durationMs = 0uL,
                    )
                )
            }
        }
    }

    private fun scanVideos(context: Context, out: MutableList<PhotoEntry>) {
        val collection: Uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC, ${MediaStore.Video.Media._ID} DESC"

        context.contentResolver.query(collection, VIDEO_PROJECTION, null, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(MediaStore.Video.Media.MIME_TYPE)
            val widthCol = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
            val heightCol = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
            val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
            val takenCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_TAKEN)
            val modCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
            val durCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
            val bucketIdCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_ID)
            val bucketNameCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            val relPathCol = cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val uri = ContentUris.withAppendedId(collection, id).toString()
                val path = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                val displayName = cursor.getString(nameCol).orEmpty()
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else "video/*"
                val width = if (widthCol >= 0) cursor.getInt(widthCol).coerceAtLeast(0).toUInt() else 0u
                val height = if (heightCol >= 0) cursor.getInt(heightCol).coerceAtLeast(0).toUInt() else 0u
                val sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol).coerceAtLeast(0L).toULong() else 0uL
                val dateMod = if (modCol >= 0) cursor.getLong(modCol).coerceAtLeast(0L) else 0L
                val rawTaken = if (takenCol >= 0) cursor.getLong(takenCol) else 0L
                val dateTaken = if (rawTaken > 0L) rawTaken else dateMod * 1000L
                val durMs = if (durCol >= 0) cursor.getLong(durCol).coerceAtLeast(0L).toULong() else 0uL
                val relPath = if (relPathCol >= 0) cursor.getString(relPathCol).orEmpty() else ""
                val rawBucketName = if (bucketNameCol >= 0) cursor.getString(bucketNameCol).orEmpty() else ""
                val bucketName = deriveBucketName(rawBucketName, relPath, path)
                val rawBucketId = if (bucketIdCol >= 0) cursor.getString(bucketIdCol).orEmpty() else ""
                val bucketId = rawBucketId.ifEmpty { bucketName.lowercase() }

                out.add(
                    PhotoEntry(
                        id = id,
                        uri = uri,
                        path = path,
                        displayName = displayName,
                        mimeType = mime,
                        width = width,
                        height = height,
                        sizeBytes = sizeBytes,
                        dateTakenMs = dateTaken,
                        dateModifiedSec = dateMod,
                        orientation = 1u,
                        bucketId = bucketId,
                        bucketName = bucketName,
                        isVideo = true,
                        durationMs = durMs,
                    )
                )
            }
        }
    }

    private fun hasVideoAccess(context: Context): Boolean {
        val full = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) ==
            PackageManager.PERMISSION_GRANTED
        val partial = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
            PackageManager.PERMISSION_GRANTED
        return full || partial
    }

    private fun deriveBucketName(rawBucket: String, relPath: String, fullPath: String): String {
        if (rawBucket.isNotBlank()) return rawBucket.trim()
        val fromRel = relPath.trim('/').split('/').lastOrNull { it.isNotBlank() }
        if (!fromRel.isNullOrBlank()) return fromRel
        val parent = File(fullPath).parentFile?.name
        return parent?.takeIf { it.isNotBlank() } ?: "Almacenamiento"
    }
}
