/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.root

import android.content.pm.PackageManager
import android.os.AsyncTask
import androidx.lifecycle.MediatorLiveData
import com.lightning.files.settings.Settings
import com.topjohnwu.superuser.Shell
import rikka.shizuku.Shizuku
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

object RootAccessLiveData : MediatorLiveData<Boolean>() {
    private var future: Future<Unit>? = null

    init {
        value = false
        addSource(Settings.ROOT_STRATEGY) { refresh() }
        refresh()
    }

    fun refresh() {
        val strategy = Settings.ROOT_STRATEGY.value ?: RootStrategy.AUTOMATIC
        if (strategy == RootStrategy.NEVER) {
            future?.cancel(true)
            value = false
            return
        }
        future?.cancel(true)
        future = (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit<Unit> {
            val shizukuGranted = try {
                ShizukuFileServiceLauncher.isAvailable() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
            val rootGranted = shizukuGranted || try {
                Shell.isAppGrantedRoot() == true ||
                    (LibSuFileServiceLauncher.isSuAvailable() && Shell.getShell().isRoot)
            } catch (_: Throwable) {
                false
            }
            postValue(rootGranted)
        }
    }
}
