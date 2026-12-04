/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.lifecycle.LiveData
import com.lightning.files.R
import com.lightning.files.app.application
import com.lightning.files.app.contentResolver
import com.lightning.files.compat.getDescriptionCompat
import com.lightning.files.compat.isPrimaryCompat
import com.lightning.files.compat.pathCompat
import com.lightning.files.storage.StorageVolumeListLiveData
import com.lightning.files.util.Failure
import com.lightning.files.util.Loading
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import com.lightning.files.util.isMounted
import com.lightning.files.util.valueCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

enum class HomeFileCategory(
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int,
    val orderedFormats: List<String>
) {
    PHOTOS(
        R.string.home_category_photos,
        R.drawable.image_icon_white_24dp,
        listOf("JPG", "PNG", "WEBP", "GIF", "HEIC", "RAW", "SVG")
    ),
    VIDEOS(
        R.string.home_category_videos,
        R.drawable.video_icon_white_24dp,
        listOf("MP4", "MKV", "MOV", "AVI", "WEBM")
    ),
    DOCUMENTS(
        R.string.home_category_documents,
        R.drawable.document_icon_white_24dp,
        listOf("PDF", "DOC", "XLS", "PPT", "TXT", "MD", "CSV", "EPUB")
    ),
    AUDIOS(
        R.string.home_category_audios,
        R.drawable.audio_icon_white_24dp,
        listOf("MP3", "FLAC", "AAC", "WAV", "OGG", "OPUS")
    ),
    APKS(
        R.string.home_category_apks,
        R.drawable.tools_icon_white_24dp,
        listOf("APK", "APKM", "XAPK", "APKS")
    ),
    ARCHIVES(
        R.string.home_category_archives,
        R.drawable.file_archive_icon,
        listOf("ZIP", "RAR", "7Z", "TAR", "GZ")
    );

    companion object {
        const val FORMAT_OTHERS = "OTHERS"

        private val PHOTO_EXTS = mapOf(
            "jpg" to "JPG", "jpeg" to "JPG",
            "png" to "PNG",
            "webp" to "WEBP",
            "gif" to "GIF",
            "heic" to "HEIC", "heif" to "HEIC",
            "dng" to "RAW", "raw" to "RAW", "cr2" to "RAW", "nef" to "RAW", "arw" to "RAW",
            "svg" to "SVG",
            "bmp" to FORMAT_OTHERS, "ico" to FORMAT_OTHERS, "tif" to FORMAT_OTHERS,
            "tiff" to FORMAT_OTHERS, "avif" to FORMAT_OTHERS
        )
        private val VIDEO_EXTS = mapOf(
            "mp4" to "MP4", "m4v" to "MP4",
            "mkv" to "MKV",
            "mov" to "MOV",
            "avi" to "AVI",
            "webm" to "WEBM",
            "3gp" to FORMAT_OTHERS, "flv" to FORMAT_OTHERS, "wmv" to FORMAT_OTHERS,
            "ts" to FORMAT_OTHERS, "mpeg" to FORMAT_OTHERS, "mpg" to FORMAT_OTHERS
        )
        private val DOC_EXTS = mapOf(
            "pdf" to "PDF",
            "doc" to "DOC", "docx" to "DOC", "odt" to "DOC", "rtf" to FORMAT_OTHERS,
            "xls" to "XLS", "xlsx" to "XLS", "ods" to "XLS",
            "ppt" to "PPT", "pptx" to "PPT", "odp" to "PPT",
            "txt" to "TXT", "log" to FORMAT_OTHERS,
            "md" to "MD", "markdown" to "MD",
            "csv" to "CSV",
            "epub" to "EPUB", "mobi" to FORMAT_OTHERS, "azw3" to FORMAT_OTHERS,
            "json" to FORMAT_OTHERS, "xml" to FORMAT_OTHERS, "html" to FORMAT_OTHERS,
            "htm" to FORMAT_OTHERS, "yaml" to FORMAT_OTHERS, "yml" to FORMAT_OTHERS,
            "ini" to FORMAT_OTHERS, "conf" to FORMAT_OTHERS
        )
        private val AUDIO_EXTS = mapOf(
            "mp3" to "MP3",
            "flac" to "FLAC",
            "aac" to "AAC", "m4a" to "AAC",
            "wav" to "WAV",
            "ogg" to "OGG", "oga" to "OGG",
            "opus" to "OPUS",
            "amr" to FORMAT_OTHERS, "wma" to FORMAT_OTHERS, "mid" to FORMAT_OTHERS,
            "midi" to FORMAT_OTHERS, "aiff" to FORMAT_OTHERS
        )
        private val APK_EXTS = mapOf(
            "apk" to "APK",
            "apkm" to "APKM",
            "xapk" to "XAPK",
            "apks" to "APKS",
            "aab" to FORMAT_OTHERS
        )
        private val ARCHIVE_EXTS = mapOf(
            "zip" to "ZIP",
            "rar" to "RAR",
            "7z" to "7Z",
            "tar" to "TAR", "tbz2" to "TAR", "tgz" to "TAR", "txz" to "TAR",
            "gz" to "GZ", "gzip" to "GZ",
            "bz2" to FORMAT_OTHERS, "xz" to FORMAT_OTHERS, "zst" to FORMAT_OTHERS,
            "iso" to FORMAT_OTHERS, "cab" to FORMAT_OTHERS
        )

        fun classify(filePath: String, mime: String?): Pair<HomeFileCategory, String>? {
            val ext = filePath.substringAfterLast('.', "").lowercase(Locale.ROOT)
            PHOTO_EXTS[ext]?.let { return PHOTOS to it }
            VIDEO_EXTS[ext]?.let { return VIDEOS to it }
            AUDIO_EXTS[ext]?.let { return AUDIOS to it }
            APK_EXTS[ext]?.let { return APKS to it }
            ARCHIVE_EXTS[ext]?.let { return ARCHIVES to it }
            DOC_EXTS[ext]?.let { return DOCUMENTS to it }

            val lowerMime = mime?.lowercase(Locale.ROOT) ?: return null
            return when {
                lowerMime.startsWith("image/") -> PHOTOS to FORMAT_OTHERS
                lowerMime.startsWith("video/") -> VIDEOS to FORMAT_OTHERS
                lowerMime.startsWith("audio/") -> AUDIOS to FORMAT_OTHERS
                lowerMime == "application/vnd.android.package-archive" -> APKS to "APK"
                lowerMime.startsWith("text/") -> DOCUMENTS to FORMAT_OTHERS
                else -> null
            }
        }
    }
}

data class CategoryStorageBucket(
    val id: String,
    val label: String,
    val isPrimary: Boolean
)

data class CategoryFileEntry(
    val file: File,
    val subFormat: String,
    val storage: CategoryStorageBucket,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val mimeType: String?
)

data class CategoryScanResult(
    val entries: List<CategoryFileEntry>,
    val subFormatCounts: List<Pair<String, Int>>,
    val storages: List<CategoryStorageBucket>
)

class HomeCategoryCountsLiveData : LiveData<Map<HomeFileCategory, Int>>() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    init {
        reload()
    }

    fun reload() {
        job?.cancel()
        job = scope.launch {
            val counts = mutableMapOf<HomeFileCategory, Int>()
            HomeFileCategory.entries.forEach { counts[it] = 0 }
            val uri = MediaStore.Files.getContentUri("external")
            @Suppress("DEPRECATION")
            val projection = arrayOf(
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.MIME_TYPE
            )
            runCatching {
                contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    @Suppress("DEPRECATION")
                    val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
                    val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                    val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val path = cursor.getString(dataIdx) ?: continue
                        if (isIgnoredPath(path)) continue
                        val size = cursor.getLong(sizeIdx)
                        if (size <= 0L) continue
                        val mime = cursor.getString(mimeIdx)
                        val (cat, _) = HomeFileCategory.classify(path, mime) ?: continue
                        counts[cat] = (counts[cat] ?: 0) + 1
                    }
                }
            }
            postValue(counts)
        }
    }
}

class CategoryFilesLiveData(
    private val category: HomeFileCategory
) : LiveData<Stateful<CategoryScanResult>>() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    init {
        reload()
    }

    fun reload() {
        job?.cancel()
        value = Loading(value?.value)
        job = scope.launch {
            try {
                val volumes = StorageVolumeListLiveData.valueCompat
                    .filter { it.isMounted }
                    .map { vol ->
                        val path = vol.pathCompat.trimEnd('/')
                        CategoryStorageBucket(
                            id = path,
                            label = vol.getDescriptionCompat(application),
                            isPrimary = vol.isPrimaryCompat
                        ) to path
                    }
                    .sortedByDescending { it.second.length }

                val fallbackRoot = Environment.getExternalStorageDirectory().path.trimEnd('/')
                val fallbackBucket = CategoryStorageBucket(
                    id = fallbackRoot,
                    label = "Internal shared storage",
                    isPrimary = true
                )

                val entries = mutableListOf<CategoryFileEntry>()
                val formatCountMap = mutableMapOf<String, Int>()
                val storageMap = linkedMapOf<String, CategoryStorageBucket>()

                val uri = MediaStore.Files.getContentUri("external")
                @Suppress("DEPRECATION")
                val projection = arrayOf(
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.SIZE,
                    MediaStore.Files.FileColumns.DATE_MODIFIED,
                    MediaStore.Files.FileColumns.MIME_TYPE
                )
                val sortOrder = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
                contentResolver.query(uri, projection, null, null, sortOrder)?.use { cursor ->
                    @Suppress("DEPRECATION")
                    val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
                    val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                    val dateIdx =
                        cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)
                    val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val filePath = cursor.getString(dataIdx) ?: continue
                        if (isIgnoredPath(filePath)) continue
                        val size = cursor.getLong(sizeIdx)
                        if (size <= 0L) continue
                        val mime = cursor.getString(mimeIdx)
                        val (cat, subFormat) = HomeFileCategory.classify(filePath, mime) ?: continue
                        if (cat != category) continue
                        val file = File(filePath)
                        if (!file.exists()) continue

                        val bucket = volumes.firstOrNull { (_, volPath) ->
                            filePath == volPath || filePath.startsWith("$volPath/")
                        }?.first ?: fallbackBucket

                        val modifiedMillis = cursor.getLong(dateIdx) * 1000L
                        entries += CategoryFileEntry(
                            file = file,
                            subFormat = subFormat,
                            storage = bucket,
                            sizeBytes = size,
                            lastModifiedMillis = modifiedMillis,
                            mimeType = mime
                        )
                        formatCountMap[subFormat] = (formatCountMap[subFormat] ?: 0) + 1
                        storageMap.putIfAbsent(bucket.id, bucket)
                    }
                }

                val orderedFormats = buildList {
                    for (fmt in category.orderedFormats) {
                        val count = formatCountMap[fmt] ?: 0
                        if (count > 0) add(fmt to count)
                    }
                    val othersCount = formatCountMap[HomeFileCategory.FORMAT_OTHERS] ?: 0
                    if (othersCount > 0) {
                        add(HomeFileCategory.FORMAT_OTHERS to othersCount)
                    }
                }

                val orderedStorages = storageMap.values.sortedWith(
                    compareByDescending<CategoryStorageBucket> { it.isPrimary }
                        .thenBy { it.label.lowercase(Locale.ROOT) }
                )

                postValue(Success(CategoryScanResult(entries, orderedFormats, orderedStorages)))
            } catch (e: Exception) {
                postValue(Failure(value?.value, e))
            }
        }
    }
}

private fun isIgnoredPath(path: String): Boolean =
    path.contains("/.LightningTrash/") ||
        path.contains("/.Trash/") ||
        path.contains("/.lightning_trash/")
