/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.os.AsyncTask
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.lifecycle.LiveData
import com.lightning.files.R
import com.lightning.files.app.application
import com.lightning.files.app.contentResolver
import com.lightning.files.compat.isPrimaryCompat
import com.lightning.files.compat.pathCompat
import com.lightning.files.file.FileItem
import com.lightning.files.file.JavaFile
import com.lightning.files.file.loadFileItem
import com.lightning.files.storage.StorageVolumeListLiveData
import com.lightning.files.util.Failure
import com.lightning.files.util.Loading
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import com.lightning.files.util.isMounted
import com.lightning.files.util.valueCompat
import java8.nio.file.Paths
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

enum class FormatCategory(
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int,
    val isFilterable: Boolean = true
) {
    IMAGES(R.string.storage_analysis_category_images, R.drawable.image_icon_white_24dp),
    VIDEOS(R.string.storage_analysis_category_videos, R.drawable.video_icon_white_24dp),
    AUDIO(R.string.storage_analysis_category_audio, R.drawable.audio_icon_white_24dp),
    DOCUMENTS(R.string.storage_analysis_category_documents, R.drawable.document_icon_white_24dp),
    ARCHIVES(R.string.storage_analysis_category_archives, R.drawable.file_archive_icon),
    APKS(R.string.storage_analysis_category_apks, R.drawable.tools_icon_white_24dp),
    OTHER(R.string.storage_analysis_category_other, R.drawable.file_icon_white_24dp),
    SYSTEM(R.string.storage_analysis_category_system, R.drawable.device_icon_white_24dp, isFilterable = false)
}

data class FormatCategoryStat(
    val category: FormatCategory,
    val totalBytes: Long,
    val fileCount: Int,
    val percent: Int
)

data class StorageAnalysisData(
    val totalBytes: Long,
    val usedBytes: Long,
    val freeBytes: Long,
    val usedPercent: Int,
    val categories: List<FormatCategoryStat>,
    val largestFiles: List<Pair<FormatCategory, FileItem>>
)

class StorageAnalysisLiveData : LiveData<Stateful<StorageAnalysisData>>() {
    private var future: Future<Unit>? = null

    init {
        reload()
    }

    fun reload() {
        future?.cancel(true)
        value = Loading(value?.value)
        future = (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit<Unit> {
            val result = try {
                val primaryPath = StorageVolumeListLiveData.valueCompat
                    .firstOrNull { it.isMounted && it.isPrimaryCompat }
                    ?.pathCompat
                    ?: Environment.getExternalStorageDirectory().path

                val totalBytes = JavaFile.getTotalSpace(primaryPath)
                val freeBytes = JavaFile.getFreeSpace(primaryPath)
                val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
                val usedPercent = if (totalBytes > 0L) {
                    ((usedBytes * 100.0) / totalBytes).toInt().coerceIn(0, 100)
                } else {
                    0
                }

                val categorySizes = mutableMapOf<FormatCategory, Long>()
                val categoryCounts = mutableMapOf<FormatCategory, Int>()
                val candidateLargest = mutableListOf<Triple<Long, FormatCategory, String>>()

                val uri = MediaStore.Files.getContentUri("external")
                @Suppress("DEPRECATION")
                val projection = arrayOf(
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.SIZE,
                    MediaStore.Files.FileColumns.MIME_TYPE,
                    MediaStore.Files.FileColumns.MEDIA_TYPE
                )
                val sortOrder = "${MediaStore.Files.FileColumns.SIZE} DESC"
                contentResolver.query(uri, projection, null, null, sortOrder)?.use { cursor ->
                    @Suppress("DEPRECATION")
                    val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
                    val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                    val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
                    val mediaTypeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
                    while (cursor.moveToNext()) {
                        val filePath = cursor.getString(dataIdx) ?: continue
                        val size = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                        if (size <= 0L) continue
                        val mime = cursor.getString(mimeIdx)
                        val mediaType = cursor.getInt(mediaTypeIdx)
                        val category = classifyFile(filePath, mime, mediaType)
                        categorySizes[category] = (categorySizes[category] ?: 0L) + size
                        categoryCounts[category] = (categoryCounts[category] ?: 0) + 1
                        if (candidateLargest.size < 80) {
                            candidateLargest += Triple(size, category, filePath)
                        }
                    }
                }

                val mediaTotal = categorySizes.values.sum()
                val systemOtherBytes = (usedBytes - mediaTotal).coerceAtLeast(0L)
                if (systemOtherBytes > 0L) {
                    categorySizes[FormatCategory.SYSTEM] = systemOtherBytes
                }

                val stats = FormatCategory.entries
                    .mapNotNull { category ->
                        val catBytes = categorySizes[category] ?: 0L
                        val catCount = categoryCounts[category] ?: 0
                        if (catBytes <= 0L && catCount == 0) {
                            null
                        } else {
                            val pct = if (usedBytes > 0L) {
                                ((catBytes * 100.0) / usedBytes).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            FormatCategoryStat(category, catBytes, catCount, pct)
                        }
                    }
                    .sortedByDescending { it.totalBytes }

                val largestFiles = mutableListOf<Pair<FormatCategory, FileItem>>()
                for ((_, category, filePath) in candidateLargest) {
                    if (largestFiles.size >= 30) break
                    val javaFile = File(filePath)
                    if (!javaFile.isFile) continue
                    try {
                        largestFiles += category to Paths.get(filePath).loadFileItem()
                    } catch (_: Exception) {
                    }
                }

                Success(
                    StorageAnalysisData(
                        totalBytes = totalBytes,
                        usedBytes = usedBytes,
                        freeBytes = freeBytes,
                        usedPercent = usedPercent,
                        categories = stats,
                        largestFiles = largestFiles
                    )
                )
            } catch (e: Exception) {
                Failure(value?.value, e)
            }
            postValue(result)
        }
    }

    fun loadFilesForCategory(
        category: FormatCategory,
        onLoaded: (List<FileItem>) -> Unit
    ) {
        (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit {
            val result = mutableListOf<FileItem>()
            try {
                val uri = MediaStore.Files.getContentUri("external")
                @Suppress("DEPRECATION")
                val projection = arrayOf(
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.SIZE,
                    MediaStore.Files.FileColumns.MIME_TYPE,
                    MediaStore.Files.FileColumns.MEDIA_TYPE
                )
                val sortOrder = "${MediaStore.Files.FileColumns.SIZE} DESC"
                contentResolver.query(uri, projection, null, null, sortOrder)?.use { cursor ->
                    @Suppress("DEPRECATION")
                    val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
                    val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                    val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
                    val mediaTypeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
                    while (cursor.moveToNext()) {
                        val filePath = cursor.getString(dataIdx) ?: continue
                        val size = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                        if (size <= 0L) continue
                        val mime = cursor.getString(mimeIdx)
                        val mediaType = cursor.getInt(mediaTypeIdx)
                        if (classifyFile(filePath, mime, mediaType) != category) continue
                        val javaFile = File(filePath)
                        if (!javaFile.isFile) continue
                        try {
                            result += Paths.get(filePath).loadFileItem()
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                onLoaded(result)
            }
        }
    }

    private fun classifyFile(path: String, mimeType: String?, mediaType: Int): FormatCategory {
        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE ||
                mimeType?.startsWith("image/") == true -> FormatCategory.IMAGES
            mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ||
                mimeType?.startsWith("video/") == true -> FormatCategory.VIDEOS
            mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO ||
                mimeType?.startsWith("audio/") == true -> FormatCategory.AUDIO
            ext == "apk" || ext == "apks" || ext == "xapk" ||
                mimeType == "application/vnd.android.package-archive" -> FormatCategory.APKS
            ext in ARCHIVE_EXTENSIONS -> FormatCategory.ARCHIVES
            ext in DOCUMENT_EXTENSIONS || mimeType?.startsWith("text/") == true ||
                mimeType == "application/pdf" -> FormatCategory.DOCUMENTS
            else -> FormatCategory.OTHER
        }
    }

    companion object {
        private val ARCHIVE_EXTENSIONS = setOf(
            "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "iso"
        )
        private val DOCUMENT_EXTENSIONS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "json", "xml",
            "html", "epub", "odt", "ods", "odp", "rtf"
        )
    }
}
