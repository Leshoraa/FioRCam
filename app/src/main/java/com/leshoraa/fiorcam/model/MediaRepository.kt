/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
@file:Suppress("DEPRECATION")

package com.leshoraa.fiorcam.model

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MediaRepository - Storage, digital-zoom JPEG crop, thumbnail, and scan I/O.
 *
 * Isolates filesystem and MediaStore operations under DCIM/FioRCam from UI
 * components and camera hardware controllers.
 */
class MediaRepository(private val appContext: Context) {

    data class SavedPhoto(
        val file: File,
        val thumbnail: Bitmap?
    )

    var lastSavedFile: File? = null
        private set

    @Volatile
    private var lastSavedUri: Uri? = null

    @Volatile
    private var lastSavedMime: String? = null

    fun createOutputFile(prefix: String, ext: String): File {
        val dir = outputDirectory()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(dir, "FIOR_${prefix}_$ts.$ext")
    }

    /**
     * savePhoto() - Persist captured JPEG, applying center-crop when zoomed.
     * @jpegData:   Raw sensor JPEG bytes from Camera1.
     * @zoomFactor: Active GPU digital zoom factor (>= 1.0f).
     *
     * Return: SavedPhoto containing the written file and 144x144 thumbnail.
     */
    fun savePhoto(jpegData: ByteArray, zoomFactor: Float): SavedPhoto {
        val outFile = createOutputFile("IMG", "jpg")
        val bmp = BitmapFactory.decodeByteArray(jpegData, 0, jpegData.size)
        var thumb: Bitmap? = null

        if (bmp != null && zoomFactor > 1.05f) {
            val cropW = (bmp.width / zoomFactor).toInt().coerceAtLeast(1)
            val cropH = (bmp.height / zoomFactor).toInt().coerceAtLeast(1)
            val startX = ((bmp.width - cropW) / 2).coerceAtLeast(0)
            val startY = ((bmp.height - cropH) / 2).coerceAtLeast(0)
            val cropped = Bitmap.createBitmap(bmp, startX, startY, cropW, cropH)
            FileOutputStream(outFile).use {
                cropped.compress(Bitmap.CompressFormat.JPEG, 95, it)
            }
            thumb = ThumbnailUtils.extractThumbnail(cropped, 144, 144)
            cropped.recycle()
            bmp.recycle()
        } else {
            FileOutputStream(outFile).use { it.write(jpegData) }
            if (bmp != null) {
                thumb = ThumbnailUtils.extractThumbnail(bmp, 144, 144)
                bmp.recycle()
            }
        }

        lastSavedFile = outFile
        scanFile(outFile, "image/jpeg")
        return SavedPhoto(outFile, thumb)
    }

    fun registerVideo(file: File): Bitmap? {
        lastSavedFile = file
        return ThumbnailUtils.createVideoThumbnail(
            file.absolutePath,
            MediaStore.Images.Thumbnails.MINI_KIND
        )
    }

    fun finalizeVideo(file: File) {
        lastSavedFile = file
        scanFile(file, "video/mp4")
    }

    fun loadLatestThumbnail(): Bitmap? {
        val latest = outputDirectory().listFiles()?.maxByOrNull { it.lastModified() } ?: return null
        lastSavedFile = latest
        return if (latest.extension.equals("mp4", ignoreCase = true)) {
            ThumbnailUtils.createVideoThumbnail(
                latest.absolutePath,
                MediaStore.Images.Thumbnails.MINI_KIND
            )
        } else {
            val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
            BitmapFactory.decodeFile(latest.absolutePath, opts)
        }
    }

    /**
     * resolveLatestMediaTarget() - Return MediaStore content URI and MIME type
     * for the most recent photo or video in DCIM/FioRCam.
     *
     * Return: Pair of (contentUri, mimeType), or null if no indexed media exists.
     */
    fun resolveLatestMediaTarget(): Pair<Uri, String>? {
        val cachedUri = lastSavedUri
        val cachedMime = lastSavedMime
        if (cachedUri != null && cachedMime != null) {
            return cachedUri to cachedMime
        }

        val targetFile = lastSavedFile
            ?: outputDirectory().listFiles()?.maxByOrNull { it.lastModified() }
            ?: return null
        val isVideo = targetFile.extension.equals("mp4", ignoreCase = true)
        val mime = if (isVideo) "video/mp4" else "image/jpeg"

        queryMediaStoreUri(targetFile.absolutePath, isVideo)?.let { uri ->
            lastSavedUri = uri
            lastSavedMime = mime
            return uri to mime
        }
        return queryLatestFolderMediaUri()
    }

    private fun queryMediaStoreUri(filePath: String, isVideo: Boolean): Uri? {
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        return try {
            appContext.contentResolver.query(
                collection,
                projection,
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(filePath),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(collection, cursor.getLong(0))
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryLatestFolderMediaUri(): Pair<Uri, String>? {
        val folderLike = "${outputDirectory().absolutePath}/%"
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        val selection = "${MediaStore.MediaColumns.DATA} LIKE ? AND (" +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE} OR " +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"
        return try {
            appContext.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                projection,
                selection,
                arrayOf(folderLike),
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(0)
                val mediaType = cursor.getInt(1)
                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val baseUri = if (isVideo) {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                val mime = cursor.getString(2) ?: if (isVideo) "video/mp4" else "image/jpeg"
                ContentUris.withAppendedId(baseUri, id) to mime
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun outputDirectory(): File {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
            "FioRCam"
        )
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun scanFile(file: File, mimeType: String) {
        lastSavedUri = null
        lastSavedMime = null
        MediaScannerConnection.scanFile(
            appContext,
            arrayOf(file.absolutePath),
            arrayOf(mimeType)
        ) { _, uri ->
            if (uri != null) {
                lastSavedUri = uri
                lastSavedMime = mimeType
            }
        }
    }
}
