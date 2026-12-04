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
import android.os.storage.StorageVolume
import androidx.lifecycle.MediatorLiveData
import com.lightning.files.app.application
import com.lightning.files.compat.getDescriptionCompat
import com.lightning.files.compat.isPrimaryCompat
import com.lightning.files.compat.pathCompat
import com.lightning.files.file.JavaFile
import com.lightning.files.storage.StorageVolumeListLiveData
import com.lightning.files.util.isMounted
import com.lightning.files.util.valueCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

data class VolumeStats(
    val name: String,
    val path: String,
    val totalBytes: Long,
    val freeBytes: Long,
    val isPrimary: Boolean,
    val storageVolume: StorageVolume? = null
) {
    val usedBytes: Long
        get() = (totalBytes - freeBytes).coerceAtLeast(0L)

    val usedPercent: Int
        get() = if (totalBytes > 0L) {
            ((usedBytes * 100.0) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
}

data class HomeStorageStats(
    val primary: VolumeStats?,
    val secondaryVolumes: List<VolumeStats>
)

class StorageStatsLiveData : MediatorLiveData<HomeStorageStats>() {
    private var future: Future<Unit>? = null

    init {
        addSource(StorageVolumeListLiveData) { reload() }
        reload()
    }

    fun reload() {
        future?.cancel(true)
        future = (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit<Unit> {
            val volumes = StorageVolumeListLiveData.valueCompat
            val statsList = mutableListOf<VolumeStats>()
            for (volume in volumes) {
                if (!volume.isMounted) {
                    continue
                }
                val path = volume.pathCompat
                val total = JavaFile.getTotalSpace(path).coerceAtLeast(0L)
                val free = JavaFile.getFreeSpace(path).coerceAtLeast(0L)
                if (total > 0L || !volume.isPrimaryCompat) {
                    statsList += VolumeStats(
                        name = volume.getDescriptionCompat(application),
                        path = path,
                        totalBytes = total,
                        freeBytes = free,
                        isPrimary = volume.isPrimaryCompat,
                        storageVolume = volume
                    )
                }
            }
            if (statsList.none { it.isPrimary }) {
                @Suppress("DEPRECATION")
                val fallbackPath = Environment.getExternalStorageDirectory().path
                val total = JavaFile.getTotalSpace(fallbackPath)
                val free = JavaFile.getFreeSpace(fallbackPath)
                if (total > 0L) {
                    statsList.add(
                        0,
                        VolumeStats(
                            name = "Internal shared storage",
                            path = fallbackPath,
                            totalBytes = total,
                            freeBytes = free,
                            isPrimary = true
                        )
                    )
                }
            }
            val primary = statsList.firstOrNull { it.isPrimary } ?: statsList.firstOrNull()
            val secondary = statsList.filter { it != primary }
            postValue(HomeStorageStats(primary, secondary))
        }
    }
}
