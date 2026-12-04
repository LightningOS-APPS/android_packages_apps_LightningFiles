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
import androidx.lifecycle.LiveData
import java8.nio.file.Paths
import com.lightning.files.app.contentResolver
import com.lightning.files.file.FileItem
import com.lightning.files.file.loadFileItem
import com.lightning.files.util.Failure
import com.lightning.files.util.Loading
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

class RecentFilesLiveData(private val limit: Int = 10) : LiveData<Stateful<List<FileItem>>>() {
    private var future: Future<Unit>? = null

    init {
        reload()
    }

    fun reload() {
        future?.cancel(true)
        value = Loading(value?.value)
        future = (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit<Unit> {
            val result = try {
                val items = mutableListOf<FileItem>()
                val seenPaths = mutableSetOf<String>()

                val uri = MediaStore.Files.getContentUri("external")
                @Suppress("DEPRECATION")
                val projection = arrayOf(
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.MEDIA_TYPE
                )
                val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} != ?"
                val selectionArgs = arrayOf(
                    MediaStore.Files.FileColumns.MEDIA_TYPE_NONE.toString()
                )
                val sortOrder = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
                contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)
                    ?.use { cursor ->
                        @Suppress("DEPRECATION")
                        val dataIndex = cursor.getColumnIndexOrThrow(
                            MediaStore.Files.FileColumns.DATA
                        )
                        while (cursor.moveToNext() && items.size < limit) {
                            val filePath = cursor.getString(dataIndex) ?: continue
                            if (!seenPaths.add(filePath)) {
                                continue
                            }
                            val javaFile = File(filePath)
                            if (!javaFile.isFile || javaFile.name.startsWith(".")) {
                                continue
                            }
                            try {
                                items += Paths.get(filePath).loadFileItem()
                            } catch (_: Exception) {
                            }
                        }
                    }

                // Fallback: include recent files from Download/Documents if MediaStore returned few.
                if (items.size < limit) {
                    @Suppress("DEPRECATION")
                    val dirs = listOf(
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        ),
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOCUMENTS
                        )
                    )
                    val extraFiles = dirs
                        .filter { it.isDirectory }
                        .flatMap { it.listFiles()?.toList().orEmpty() }
                        .filter { it.isFile && !it.name.startsWith(".") }
                        .sortedByDescending { it.lastModified() }
                    for (file in extraFiles) {
                        if (items.size >= limit) {
                            break
                        }
                        if (!seenPaths.add(file.path)) {
                            continue
                        }
                        try {
                            items += Paths.get(file.path).loadFileItem()
                        } catch (_: Exception) {
                        }
                    }
                }

                Success(
                    items.sortedByDescending { it.attributes.lastModifiedTime().toMillis() }
                        .take(limit)
                )
            } catch (e: Exception) {
                Failure(value?.value, e)
            }
            postValue(result)
        }
    }
}
