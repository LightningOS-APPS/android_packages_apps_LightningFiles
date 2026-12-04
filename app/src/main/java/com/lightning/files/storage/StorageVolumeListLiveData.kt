/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.storage

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import com.lightning.files.app.application
import com.lightning.files.app.storageManager
import com.lightning.files.compat.registerReceiverCompat
import com.lightning.files.compat.storageVolumesCompat

object StorageVolumeListLiveData : LiveData<List<StorageVolume>>() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val delayedRefreshRunnable = Runnable { loadValue() }

    init {
        loadValue()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            storageManager.registerStorageVolumeCallback(
                application.mainExecutor,
                object : StorageManager.StorageVolumeCallback() {
                    override fun onStateChanged(volume: StorageVolume) {
                        loadValue()
                        mainHandler.removeCallbacks(delayedRefreshRunnable)
                        mainHandler.postDelayed(delayedRefreshRunnable, 500)
                    }
                }
            )
        }
        application.registerReceiverCompat(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    loadValue()
                    mainHandler.removeCallbacks(delayedRefreshRunnable)
                    mainHandler.postDelayed(delayedRefreshRunnable, 500)
                }
            },
            IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_CHECKING)
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_UNMOUNTABLE)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
                addDataScheme(ContentResolver.SCHEME_FILE)
            },
            ContextCompat.RECEIVER_EXPORTED
        )
        application.registerReceiverCompat(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    mainHandler.removeCallbacks(delayedRefreshRunnable)
                    mainHandler.postDelayed(delayedRefreshRunnable, 800)
                }
            },
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    fun refresh() {
        loadValue()
    }

    private fun loadValue() {
        value = storageManager.storageVolumesCompat
    }
}
