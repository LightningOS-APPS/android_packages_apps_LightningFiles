/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.storage

import android.content.Context
import com.lightning.files.provider.dropbox.DropboxClient
import com.lightning.files.provider.gdrive.DriveRestClient
import com.lightning.files.provider.onedrive.OneDriveClient
import com.lightning.files.provider.telegram.TelegramClient

object CloudQuotaHelper {
    private const val PREFS_NAME = "cloud_storage_quota_prefs"
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    fun getCachedQuota(context: Context, storageId: Long): Pair<Long, Long>? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val used = prefs.getLong("quota_${storageId}_used", -1L)
        val total = prefs.getLong("quota_${storageId}_total", -1L)
        return if (used >= 0L && total >= 0L) used to total else null
    }

    fun isQuotaStale(context: Context, storageId: Long): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedAt = prefs.getLong("quota_${storageId}_ts", 0L)
        val cachedUsed = prefs.getLong("quota_${storageId}_used", -1L)
        val cachedTotal = prefs.getLong("quota_${storageId}_total", -1L)
        return cachedUsed < 0L || cachedTotal < 0L ||
            (System.currentTimeMillis() - cachedAt) >= CACHE_TTL_MS
    }

    fun isQuotaSupported(storage: Storage): Boolean =
        storage is GoogleDriveStorage ||
            storage is DropboxStorage ||
            storage is OneDriveStorage ||
            storage is TelegramStorage

    fun getOrFetchQuota(context: Context, storage: Storage): Pair<Long, Long>? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val keyPrefix = "quota_${storage.id}_"
        val cachedAt = prefs.getLong("${keyPrefix}ts", 0L)
        val cachedUsed = prefs.getLong("${keyPrefix}used", -1L)
        val cachedTotal = prefs.getLong("${keyPrefix}total", -1L)
        val now = System.currentTimeMillis()
        if (storage !is TelegramStorage &&
            cachedUsed >= 0L && cachedTotal >= 0L && (now - cachedAt) < CACHE_TTL_MS
        ) {
            return cachedUsed to cachedTotal
        }
        val fetched = when (storage) {
            is GoogleDriveStorage -> DriveRestClient(context, storage.accountUuid).getStorageQuota()
            is DropboxStorage -> DropboxClient(context, storage.accountUuid).getStorageQuota()
            is OneDriveStorage -> OneDriveClient(context, storage.accountUuid).getStorageQuota()
            is TelegramStorage -> TelegramClient(context, storage.accountUuid).getUsedBytes() to 0L
            else -> null
        }
        if (fetched != null) {
            prefs.edit()
                .putLong("${keyPrefix}used", fetched.first)
                .putLong("${keyPrefix}total", fetched.second)
                .putLong("${keyPrefix}ts", now)
                .apply()
            return fetched
        }
        return if (cachedUsed >= 0L && cachedTotal >= 0L) cachedUsed to cachedTotal else null
    }
}
