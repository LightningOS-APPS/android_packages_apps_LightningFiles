/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.storage.StorageManager
import android.view.View
import android.widget.RemoteViews
import com.lightning.files.R
import com.lightning.files.compat.getDescriptionCompat
import com.lightning.files.compat.isPrimaryCompat
import com.lightning.files.compat.pathCompat
import com.lightning.files.file.JavaFile
import com.lightning.files.file.asFileSize
import com.lightning.files.file.storageVolume
import com.lightning.files.filelist.FileListActivity
import com.lightning.files.home.StorageAnalysisActivity
import com.lightning.files.home.VolumeStats
import com.lightning.files.provider.root.RootAccessLiveData
import com.lightning.files.settings.Settings
import com.lightning.files.storage.CloudQuotaHelper
import com.lightning.files.storage.DocumentTree
import com.lightning.files.storage.DropboxStorage
import com.lightning.files.storage.FileSystemRoot
import com.lightning.files.storage.GoogleDriveStorage
import com.lightning.files.storage.OneDriveStorage
import com.lightning.files.storage.PrimaryStorageVolume
import com.lightning.files.storage.S3Storage
import com.lightning.files.storage.Storage
import com.lightning.files.util.createIntent
import com.lightning.files.util.isMounted
import java8.nio.file.Paths
import java.util.concurrent.Executors

class LightningFilesWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        updateWidgetsAsync(context, appWidgetManager, appWidgetIds, delta = 0)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        for (id in appWidgetIds) {
            prefs.remove("$KEY_PAGE_PREFIX$id")
        }
        prefs.apply()
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val widgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        )
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return

        val delta = when (intent.action) {
            ACTION_PREV -> -1
            ACTION_NEXT -> 1
            else -> return
        }
        updateWidgetsAsync(
            context,
            AppWidgetManager.getInstance(context),
            intArrayOf(widgetId),
            delta = delta
        )
    }

    private sealed class CardModel {
        data class Primary(val stats: VolumeStats?) : CardModel()
        data class Secondary(val stats: VolumeStats) : CardModel()
        data class Configured(val storage: Storage) : CardModel()
    }

    private fun updateWidgetsAsync(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        delta: Int
    ) {
        val configuredStorages = Settings.STORAGES.value.orEmpty()
        val isRootAvailable = RootAccessLiveData.value == true
        val pendingResult = goAsync()
        executor.execute {
            try {
                val cards = loadCards(context, configuredStorages)
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val totalCount = cards.size.coerceAtLeast(1)

                for (widgetId in appWidgetIds) {
                    val savedIndex = prefs.getInt("$KEY_PAGE_PREFIX$widgetId", 0)
                    val newIndex = ((savedIndex + delta) % totalCount + totalCount) % totalCount
                    if (delta != 0) {
                        prefs.edit().putInt("$KEY_PAGE_PREFIX$widgetId", newIndex).apply()
                    }
                    val card = cards[newIndex]
                    val cachedQuota = (card as? CardModel.Configured)?.storage?.let { storage ->
                        CloudQuotaHelper.getCachedQuota(context, storage.id)
                    }
                    val views = buildRemoteViews(
                        context,
                        widgetId,
                        card,
                        newIndex,
                        totalCount,
                        isRootAvailable,
                        cachedQuota
                    )
                    appWidgetManager.updateAppWidget(widgetId, views)

                    if (card is CardModel.Configured &&
                        CloudQuotaHelper.isQuotaSupported(card.storage) &&
                        CloudQuotaHelper.isQuotaStale(context, card.storage.id)
                    ) {
                        val appContext = context.applicationContext
                        val targetStorage = card.storage
                        quotaExecutor.execute {
                            val freshQuota = CloudQuotaHelper.getOrFetchQuota(appContext, targetStorage)
                                ?: return@execute
                            val currentPrefs = appContext.getSharedPreferences(
                                PREFS_NAME, Context.MODE_PRIVATE
                            )
                            val currentIndex = ((currentPrefs.getInt(
                                "$KEY_PAGE_PREFIX$widgetId", 0
                            ) % totalCount) + totalCount) % totalCount
                            if (currentIndex == newIndex) {
                                val updatedViews = buildRemoteViews(
                                    appContext,
                                    widgetId,
                                    card,
                                    newIndex,
                                    totalCount,
                                    isRootAvailable,
                                    freshQuota
                                )
                                AppWidgetManager.getInstance(appContext)
                                    .updateAppWidget(widgetId, updatedViews)
                            }
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun loadCards(context: Context, configuredStorages: List<Storage>): List<CardModel> {
        val cards = mutableListOf<CardModel>()
        val storageManager = context.getSystemService(StorageManager::class.java)
        val volumes = storageManager?.storageVolumes.orEmpty()
        val statsList = mutableListOf<VolumeStats>()

        for (volume in volumes) {
            if (!volume.isMounted) continue
            val path = volume.pathCompat
            val total = JavaFile.getTotalSpace(path).coerceAtLeast(0L)
            val free = JavaFile.getFreeSpace(path).coerceAtLeast(0L)
            if (total > 0L || !volume.isPrimaryCompat) {
                statsList += VolumeStats(
                    name = volume.getDescriptionCompat(context),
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
            val total = JavaFile.getTotalSpace(fallbackPath).coerceAtLeast(0L)
            val free = JavaFile.getFreeSpace(fallbackPath).coerceAtLeast(0L)
            statsList.add(
                0,
                VolumeStats(
                    name = context.getString(R.string.home_storage_title),
                    path = fallbackPath,
                    totalBytes = total,
                    freeBytes = free,
                    isPrimary = true
                )
            )
        }

        val primary = statsList.firstOrNull { it.isPrimary } ?: statsList.firstOrNull()
        val secondary = statsList.filter { it != primary }

        cards += CardModel.Primary(primary)
        for (vol in secondary) {
            cards += CardModel.Secondary(vol)
        }

        val secondaryPaths = secondary.mapTo(mutableSetOf()) { it.path }
        val configured = configuredStorages.filter { storage ->
            if (!storage.isVisible || storage is PrimaryStorageVolume || storage is FileSystemRoot) {
                return@filter false
            }
            if (storage is DocumentTree &&
                storage.uri.value.authority == "com.android.externalstorage.documents" &&
                !storage.uri.value.lastPathSegment.orEmpty().startsWith("primary:")
            ) {
                val vol = storage.uri.storageVolume
                if (vol == null || !vol.isMounted) {
                    return@filter false
                }
            }
            storage.linuxPath == null || storage.linuxPath !in secondaryPaths
        }
        for (storage in configured) {
            cards += CardModel.Configured(storage)
        }
        return cards
    }

    private fun buildRemoteViews(
        context: Context,
        widgetId: Int,
        card: CardModel,
        index: Int,
        totalCount: Int,
        isRootAvailable: Boolean,
        cloudQuota: Pair<Long, Long>? = null
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.lightning_files_widget)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        if (totalCount > 1) {
            views.setViewVisibility(R.id.widgetPagerControls, View.VISIBLE)
            views.setTextViewText(R.id.widgetPageIndicator, "${index + 1}/$totalCount")

            val prevIntent = Intent(context, LightningFilesWidgetProvider::class.java).apply {
                action = ACTION_PREV
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            }
            views.setOnClickPendingIntent(
                R.id.widgetPrevButton,
                PendingIntent.getBroadcast(context, widgetId * 10 + 1, prevIntent, flags)
            )

            val nextIntent = Intent(context, LightningFilesWidgetProvider::class.java).apply {
                action = ACTION_NEXT
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            }
            views.setOnClickPendingIntent(
                R.id.widgetNextButton,
                PendingIntent.getBroadcast(context, widgetId * 10 + 2, nextIntent, flags)
            )
        } else {
            views.setViewVisibility(R.id.widgetPagerControls, View.GONE)
        }

        when (card) {
            is CardModel.Primary -> {
                views.setTextViewText(
                    R.id.widgetStorageTitleText,
                    context.getString(R.string.home_storage_title)
                )
                views.setViewVisibility(
                    R.id.widgetRootPill,
                    if (isRootAvailable) View.VISIBLE else View.GONE
                )
                if (isRootAvailable) {
                    val rootIntent = FileListActivity.createViewIntent(Paths.get("/")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    views.setOnClickPendingIntent(
                        R.id.widgetRootPill,
                        PendingIntent.getActivity(context, widgetId * 10 + 3, rootIntent, flags)
                    )
                }
                val vol = card.stats
                if (vol != null && vol.totalBytes > 0L) {
                    val usedText = vol.usedBytes.asFileSize().formatHumanReadable(context)
                    val totalText = vol.totalBytes.asFileSize().formatHumanReadable(context)
                    val freeText = vol.freeBytes.asFileSize().formatHumanReadable(context)
                    views.setTextViewText(
                        R.id.widgetStorageUsedText,
                        context.getString(R.string.home_storage_used_format, usedText)
                    )
                    views.setTextViewText(
                        R.id.widgetStorageSummaryText,
                        context.getString(R.string.home_storage_summary_format, totalText, freeText)
                    )
                    views.setViewVisibility(R.id.widgetStorageProgress, View.VISIBLE)
                    views.setProgressBar(R.id.widgetStorageProgress, 100, vol.usedPercent, false)
                } else {
                    views.setTextViewText(R.id.widgetStorageUsedText, context.getString(R.string.loading))
                    views.setTextViewText(R.id.widgetStorageSummaryText, "")
                    views.setViewVisibility(R.id.widgetStorageProgress, View.GONE)
                }
                val analysisIntent = StorageAnalysisActivity::class.createIntent().apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                views.setOnClickPendingIntent(
                    R.id.widgetCardBody,
                    PendingIntent.getActivity(context, widgetId * 10 + 4, analysisIntent, flags)
                )
            }
            is CardModel.Secondary -> {
                val vol = card.stats
                views.setTextViewText(R.id.widgetStorageTitleText, vol.name)
                views.setViewVisibility(R.id.widgetRootPill, View.GONE)
                if (vol.totalBytes > 0L) {
                    val usedText = vol.usedBytes.asFileSize().formatHumanReadable(context)
                    val totalText = vol.totalBytes.asFileSize().formatHumanReadable(context)
                    val freeText = vol.freeBytes.asFileSize().formatHumanReadable(context)
                    views.setTextViewText(
                        R.id.widgetStorageUsedText,
                        context.getString(R.string.home_storage_used_format, usedText)
                    )
                    views.setTextViewText(
                        R.id.widgetStorageSummaryText,
                        context.getString(R.string.home_storage_summary_format, totalText, freeText)
                    )
                    views.setViewVisibility(R.id.widgetStorageProgress, View.VISIBLE)
                    views.setProgressBar(R.id.widgetStorageProgress, 100, vol.usedPercent, false)
                } else {
                    views.setTextViewText(
                        R.id.widgetStorageUsedText,
                        context.getString(R.string.storage_mounted)
                    )
                    views.setTextViewText(R.id.widgetStorageSummaryText, vol.path)
                    views.setViewVisibility(R.id.widgetStorageProgress, View.GONE)
                }
                val openIntent = FileListActivity.createViewIntent(Paths.get(vol.path)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                views.setOnClickPendingIntent(
                    R.id.widgetCardBody,
                    PendingIntent.getActivity(context, widgetId * 10 + 5, openIntent, flags)
                )
            }
            is CardModel.Configured -> {
                val storage = card.storage
                val providerLabel = when (storage) {
                    is GoogleDriveStorage -> context.getString(R.string.storage_add_storage_google_drive)
                    is DropboxStorage -> context.getString(R.string.storage_add_storage_dropbox)
                    is OneDriveStorage -> context.getString(R.string.storage_add_storage_onedrive)
                    is S3Storage -> context.getString(R.string.storage_add_storage_s3)
                    is com.lightning.files.storage.TelegramStorage ->
                        context.getString(R.string.storage_add_storage_telegram)
                    else -> context.getString(R.string.tools_section_storages)
                }
                views.setTextViewText(R.id.widgetStorageTitleText, providerLabel)
                views.setViewVisibility(R.id.widgetRootPill, View.GONE)
                val quota = cloudQuota
                if (quota != null && (storage is com.lightning.files.storage.TelegramStorage || quota.first > 0L || quota.second > 0L)) {
                    val (usedBytes, totalBytes) = quota
                    val usedText = usedBytes.asFileSize().formatHumanReadable(context)
                    views.setTextViewText(
                        R.id.widgetStorageUsedText,
                        context.getString(R.string.home_storage_used_format, usedText)
                    )
                    if (totalBytes > 0L) {
                        val totalText = totalBytes.asFileSize().formatHumanReadable(context)
                        val freeText = (totalBytes - usedBytes).coerceAtLeast(0L)
                            .asFileSize().formatHumanReadable(context)
                        val percent = ((usedBytes * 100.0) / totalBytes).toInt().coerceIn(0, 100)
                        val summary = when (storage) {
                            is GoogleDriveStorage -> "of $totalText · ${storage.email}"
                            else -> context.getString(
                                R.string.home_storage_summary_format,
                                totalText,
                                freeText
                            )
                        }
                        views.setTextViewText(R.id.widgetStorageSummaryText, summary)
                        views.setViewVisibility(R.id.widgetStorageProgress, View.VISIBLE)
                        views.setProgressBar(R.id.widgetStorageProgress, 100, percent, false)
                    } else {
                        val accountHint = when (storage) {
                            is GoogleDriveStorage -> storage.email
                            is com.lightning.files.storage.TelegramStorage ->
                                storage.accountLabel.takeIf { it.isNotBlank() }
                                    ?.let { "$it · Unlimited" } ?: "Unlimited"
                            else -> context.getString(R.string.tools_section_storages)
                        }
                        views.setTextViewText(R.id.widgetStorageSummaryText, accountHint)
                        views.setViewVisibility(R.id.widgetStorageProgress, View.GONE)
                    }
                } else {
                    val mainTitle = when (storage) {
                        is GoogleDriveStorage -> storage.customName?.takeIf { it.isNotBlank() }
                            ?: context.getString(R.string.storage_add_storage_google_drive)
                        else -> storage.getName(context)
                    }
                    val summary = when (storage) {
                        is GoogleDriveStorage -> storage.email
                        is com.lightning.files.storage.TelegramStorage -> "Unlimited"
                        is DropboxStorage, is OneDriveStorage, is S3Storage ->
                            context.getString(R.string.tools_section_storages)
                        else -> storage.linuxPath ?: storage.description.ifBlank {
                            storage.path?.toString().orEmpty()
                        }
                    }
                    views.setTextViewText(R.id.widgetStorageUsedText, mainTitle)
                    views.setTextViewText(R.id.widgetStorageSummaryText, summary)
                    views.setViewVisibility(R.id.widgetStorageProgress, View.GONE)
                }
                val path = storage.path
                val openIntent = (if (path != null) {
                    FileListActivity.createViewIntent(path)
                } else {
                    storage.createIntent()
                })?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (openIntent != null) {
                    views.setOnClickPendingIntent(
                        R.id.widgetCardBody,
                        PendingIntent.getActivity(context, widgetId * 10 + 6, openIntent, flags)
                    )
                }
            }
        }
        return views
    }

    companion object {
        private const val PREFS_NAME = "lightning_files_widget_prefs"
        private const val KEY_PAGE_PREFIX = "page_"
        private const val ACTION_PREV = "com.lightning.files.widget.ACTION_PREV"
        private const val ACTION_NEXT = "com.lightning.files.widget.ACTION_NEXT"
        private val executor = Executors.newSingleThreadExecutor()
        private val quotaExecutor = Executors.newCachedThreadPool()
    }
}
