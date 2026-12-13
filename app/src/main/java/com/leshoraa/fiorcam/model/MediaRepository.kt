/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
@file:Suppress("DEPRECATION")

package com.leshoraa.fiorcam.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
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

    private fun outputDirectory(): File {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
            "FioRCam"
        )
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun scanFile(file: File, mimeType: String) {
        MediaScannerConnection.scanFile(
            appContext,
            arrayOf(file.absolutePath),
            arrayOf(mimeType),
            null
        )
    }
}
