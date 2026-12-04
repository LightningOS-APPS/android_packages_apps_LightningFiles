/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.storage

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.AsyncTask
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.Settings
import com.lightning.files.R
import com.lightning.files.app.storageManager
import com.lightning.files.compat.getDescriptionCompat
import com.lightning.files.compat.pathCompat
import com.lightning.files.provider.root.LibSuFileServiceLauncher
import com.lightning.files.provider.root.ShizukuFileServiceLauncher
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe
import com.topjohnwu.superuser.Shell
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.io.File
import java.util.concurrent.ExecutorService

object StorageVolumeEjectHelper {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun eject(volume: StorageVolume, context: Context) {
        val label = volume.getDescriptionCompat(context)
        val appContext = context.applicationContext

        (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit {
            val volumeId = resolveVolumeId(volume)
            if (volumeId != null && tryDirectUnmount(volumeId)) {
                mainHandler.post {
                    appContext.showToast(appContext.getString(R.string.storage_ejecting_format, label))
                    StorageVolumeListLiveData.refresh()
                }
                return@submit
            }

            mainHandler.post {
                appContext.showToast(R.string.storage_eject_open_settings)
                val intent = Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).apply {
                    if (context !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivitySafe(intent)
            }
        }
    }

    private fun tryDirectUnmount(volumeId: String): Boolean {
        try {
            val unmountMethod = StorageManager::class.java.getMethod(
                "unmount", String::class.java
            )
            unmountMethod.invoke(storageManager, volumeId)
            return true
        } catch (_: Throwable) {
        }

        if (LibSuFileServiceLauncher.isSuAvailable()) {
            try {
                if (Shell.getShell().isRoot) {
                    val result = Shell.cmd("sm unmount $volumeId").exec()
                    if (result.isSuccess) {
                        return true
                    }
                }
            } catch (_: Throwable) {
            }
        }

        try {
            if (ShizukuFileServiceLauncher.isAvailable() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            ) {
                val smClass = Class.forName("android.os.ServiceManager")
                val getService = smClass.getMethod("getService", String::class.java)
                val rawBinder = getService.invoke(null, "mount") as? IBinder
                if (rawBinder != null) {
                    val stubClass = Class.forName("android.os.storage.IStorageManager\$Stub")
                    val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                    val iStorageManager = asInterface.invoke(null, ShizukuBinderWrapper(rawBinder))
                    val unmountMethod = iStorageManager.javaClass.getMethod(
                        "unmount", String::class.java
                    )
                    unmountMethod.invoke(iStorageManager, volumeId)
                    return true
                }
            }
        } catch (_: Throwable) {
        }

        return false
    }

    private fun resolveVolumeId(volume: StorageVolume): String? {
        try {
            val id = StorageVolume::class.java.getMethod("getId").invoke(volume) as? String
            if (!id.isNullOrEmpty()) return id
        } catch (_: Throwable) {
        }

        val targetUuid = volume.uuid
        val targetPath = runCatching { volume.pathCompat }.getOrNull()
        try {
            val volumes = StorageManager::class.java.getMethod("getVolumes")
                .invoke(storageManager) as? List<*>
            if (volumes != null) {
                for (volInfo in volumes) {
                    if (volInfo == null) continue
                    val id = volInfo.javaClass.getMethod("getId").invoke(volInfo) as? String
                    val fsUuid = volInfo.javaClass.getMethod("getFsUuid").invoke(volInfo) as? String
                    val path = (volInfo.javaClass.getMethod("getPath").invoke(volInfo) as? File)?.path
                    if ((targetUuid != null && targetUuid == fsUuid) ||
                        (targetPath != null && targetPath == path)
                    ) {
                        if (!id.isNullOrEmpty()) return id
                    }
                }
            }
        } catch (_: Throwable) {
        }

        if (LibSuFileServiceLauncher.isSuAvailable() && targetUuid != null) {
            try {
                if (Shell.getShell().isRoot) {
                    val out = Shell.cmd("sm list-volumes public").exec().out
                    for (line in out) {
                        val parts = line.trim().split(Regex("\\s+"))
                        if (parts.size >= 3 && parts[2].equals(targetUuid, ignoreCase = true)) {
                            return parts[0]
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        return null
    }
}
