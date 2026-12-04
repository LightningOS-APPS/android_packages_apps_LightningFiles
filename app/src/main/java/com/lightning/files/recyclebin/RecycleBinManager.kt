/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.recyclebin

import android.content.Context
import android.os.Environment
import com.lightning.files.app.application
import com.lightning.files.provider.linux.isLinuxPath
import com.lightning.files.provider.root.isRunningAsRoot
import com.lightning.files.settings.Settings
import com.lightning.files.util.valueCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

data class RecycleBinItem(
    val id: String,
    val originalPath: String,
    val trashedPath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val deletedAt: Long,
)

object RecycleBinManager {

    private const val TRASH_DIR_NAME = ".LightningTrash"
    private const val INDEX_FILE_NAME = "recycle_bin_index.json"
    private val lock = Any()

    fun isEnabled(): Boolean = Settings.DELETE_ACTION.valueCompat != "permanent"

    fun deleteAction(): String = Settings.DELETE_ACTION.valueCompat

    fun retentionHours(): Long =
        Settings.RECYCLE_BIN_RETENTION_HOURS.valueCompat.toLongOrNull() ?: 24L

    fun trashRootDir(context: Context = application): File {
        @Suppress("DEPRECATION")
        val extRoot = Environment.getExternalStorageDirectory()
        val base = if (extRoot != null && extRoot.canWrite()) {
            File(extRoot, TRASH_DIR_NAME)
        } else {
            File(context.getExternalFilesDir(null) ?: context.filesDir, TRASH_DIR_NAME)
        }
        if (!base.exists()) {
            base.mkdirs()
        }
        val nomedia = File(base, ".nomedia")
        if (!nomedia.exists()) {
            runCatching { nomedia.createNewFile() }
        }
        return base
    }

    fun canTrash(path: java8.nio.file.Path, context: Context = application): Boolean {
        if (!isEnabled()) return false
        if (!path.isLinuxPath) return false
        if (isRunningAsRoot) return false
        val file = path.toFile()
        val trashPath = trashRootDir(context).absolutePath
        val targetPath = file.absolutePath
        if (targetPath == trashPath || targetPath.startsWith("$trashPath/")) {
            return false
        }
        return true
    }

    @Throws(IOException::class)
    fun moveToRecycleBin(path: java8.nio.file.Path, context: Context = application): RecycleBinItem {
        val source = path.toFile()
        if (!source.exists()) {
            throw IOException("Source does not exist: ${source.absolutePath}")
        }
        val id = UUID.randomUUID().toString()
        val itemDir = File(trashRootDir(context), id)
        if (!itemDir.exists() && !itemDir.mkdirs()) {
            throw IOException("Failed to create recycle bin folder: ${itemDir.absolutePath}")
        }
        val dest = File(itemDir, source.name)
        val isDir = source.isDirectory
        val size = computeSize(source)

        if (!source.renameTo(dest)) {
            source.copyRecursively(dest, overwrite = true)
            if (!source.deleteRecursively()) {
                dest.deleteRecursively()
                itemDir.deleteRecursively()
                throw IOException("Failed to move ${source.absolutePath} to recycle bin")
            }
        }

        val item = RecycleBinItem(
            id = id,
            originalPath = source.absolutePath,
            trashedPath = dest.absolutePath,
            name = source.name,
            isDirectory = isDir,
            size = size,
            deletedAt = System.currentTimeMillis(),
        )
        synchronized(lock) {
            val items = readIndexLocked(context).toMutableList()
            items.add(0, item)
            writeIndexLocked(context, items)
        }
        return item
    }

    fun listItems(context: Context = application): List<RecycleBinItem> {
        purgeExpired(context)
        synchronized(lock) {
            return readIndexLocked(context).filter { File(it.trashedPath).exists() }
        }
    }

    fun countItems(context: Context = application): Int = listItems(context).size

    @Throws(IOException::class)
    fun restore(item: RecycleBinItem, context: Context = application): File {
        val staged = File(item.trashedPath)
        if (!staged.exists()) {
            removeFromIndex(item.id, context)
            throw IOException("Trashed file no longer exists")
        }
        var target = File(item.originalPath)
        target.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }
        if (target.exists()) {
            target = uniqueRestoreTarget(target)
        }
        if (!staged.renameTo(target)) {
            staged.copyRecursively(target, overwrite = false)
            if (!staged.deleteRecursively()) {
                throw IOException("Failed to move file back to ${target.absolutePath}")
            }
        }
        File(trashRootDir(context), item.id).deleteRecursively()
        removeFromIndex(item.id, context)
        return target
    }

    fun deletePermanently(item: RecycleBinItem, context: Context = application) {
        File(item.trashedPath).deleteRecursively()
        File(trashRootDir(context), item.id).deleteRecursively()
        removeFromIndex(item.id, context)
    }

    fun emptyAll(context: Context = application) {
        val items = synchronized(lock) {
            readIndexLocked(context).also { writeIndexLocked(context, emptyList()) }
        }
        for (item in items) {
            File(item.trashedPath).deleteRecursively()
            File(trashRootDir(context), item.id).deleteRecursively()
        }
        trashRootDir(context).listFiles()?.forEach { child ->
            if (child.name != ".nomedia") {
                child.deleteRecursively()
            }
        }
    }

    fun purgeExpired(context: Context = application) {
        val hours = retentionHours()
        if (hours <= 0L) return
        val cutoff = System.currentTimeMillis() - hours * 3_600_000L
        val toDelete = mutableListOf<RecycleBinItem>()
        synchronized(lock) {
            val items = readIndexLocked(context)
            val kept = mutableListOf<RecycleBinItem>()
            for (item in items) {
                if (item.deletedAt <= cutoff || !File(item.trashedPath).exists()) {
                    toDelete += item
                } else {
                    kept += item
                }
            }
            if (toDelete.isNotEmpty()) {
                writeIndexLocked(context, kept)
            }
        }
        for (item in toDelete) {
            File(item.trashedPath).deleteRecursively()
            File(trashRootDir(context), item.id).deleteRecursively()
        }
    }

    private fun removeFromIndex(id: String, context: Context) {
        synchronized(lock) {
            val updated = readIndexLocked(context).filterNot { it.id == id }
            writeIndexLocked(context, updated)
        }
    }

    private fun uniqueRestoreTarget(original: File): File {
        val parent = original.parentFile ?: return original
        val name = original.name
        val dot = if (original.isDirectory) -1 else name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = File(parent, "$stem ($index)$ext")
            if (!candidate.exists()) return candidate
            index++
        }
    }

    private fun computeSize(file: File): Long {
        if (!file.isDirectory) return file.length()
        var total = 0L
        file.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun indexFile(context: Context): File = File(context.filesDir, INDEX_FILE_NAME)

    private fun readIndexLocked(context: Context): List<RecycleBinItem> {
        val file = indexFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        RecycleBinItem(
                            id = obj.getString("id"),
                            originalPath = obj.getString("originalPath"),
                            trashedPath = obj.getString("trashedPath"),
                            name = obj.getString("name"),
                            isDirectory = obj.optBoolean("isDirectory", false),
                            size = obj.optLong("size", 0L),
                            deletedAt = obj.optLong("deletedAt", 0L),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeIndexLocked(context: Context, items: List<RecycleBinItem>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("originalPath", item.originalPath)
                    .put("trashedPath", item.trashedPath)
                    .put("name", item.name)
                    .put("isDirectory", item.isDirectory)
                    .put("size", item.size)
                    .put("deletedAt", item.deletedAt)
            )
        }
        indexFile(context).writeText(arr.toString())
    }
}
