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
import androidx.lifecycle.LiveData
import com.lightning.files.util.Failure
import com.lightning.files.util.Loading
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

data class DuplicateGroup(
    val hash: String,
    val fileSize: Long,
    val files: List<File>
) {
    val reclaimableBytes: Long
        get() = fileSize * (files.size - 1).coerceAtLeast(0)
}

data class DuplicateScanResult(
    val groups: List<DuplicateGroup>,
    val totalDuplicateFiles: Int,
    val totalReclaimableBytes: Long
)

class DuplicateFinderLiveData : LiveData<Stateful<DuplicateScanResult>>() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scanJob: Job? = null

    init {
        scan()
    }

    fun scan() {
        scanJob?.cancel()
        value = Loading(value?.value)
        scanJob = scope.launch {
            try {
                val root = Environment.getExternalStorageDirectory()
                val bySize = HashMap<Long, MutableList<File>>()
                collectFiles(root, bySize) { isActive }
                if (!isActive) return@launch

                // Stage 2: Partial SHA-256 (head + tail 8 KB) for size-colliding files
                val byPartialHash = HashMap<Pair<Long, String>, MutableList<File>>()
                for ((size, candidates) in bySize) {
                    if (!isActive) return@launch
                    if (candidates.size < 2) continue
                    for (file in candidates) {
                        if (!isActive) return@launch
                        val partial = computePartialSha256(file, size) ?: continue
                        byPartialHash.getOrPut(size to partial) { mutableListOf() }.add(file)
                    }
                }

                // Stage 3: Full SHA-256 for partial-hash collisions
                val byFullHash = HashMap<String, MutableList<File>>()
                for ((key, candidates) in byPartialHash) {
                    if (!isActive) return@launch
                    if (candidates.size < 2) continue
                    val size = key.first
                    for (file in candidates) {
                        if (!isActive) return@launch
                        val full = if (size <= PARTIAL_CHUNK_BYTES * 2L) {
                            key.second
                        } else {
                            computeFullSha256(file) ?: continue
                        }
                        byFullHash.getOrPut("$size:$full") { mutableListOf() }.add(file)
                    }
                }

                val groups = byFullHash.entries
                    .filter { it.value.size >= 2 }
                    .map { (compositeKey, files) ->
                        val size = files.first().length()
                        val hash = compositeKey.substringAfter(':')
                        // Sort newest first so keeping the first item preserves the newest copy
                        val sorted = files.sortedByDescending { it.lastModified() }
                        DuplicateGroup(hash, size, sorted)
                    }
                    .sortedByDescending { it.reclaimableBytes }

                val totalDupFiles = groups.sumOf { it.files.size - 1 }
                val totalReclaimable = groups.sumOf { it.reclaimableBytes }
                postValue(Success(DuplicateScanResult(groups, totalDupFiles, totalReclaimable)))
            } catch (e: Exception) {
                postValue(Failure(value?.value, e))
            }
        }
    }

    fun cancel() {
        scanJob?.cancel()
    }

    private fun collectFiles(
        dir: File,
        bySize: MutableMap<Long, MutableList<File>>,
        isActiveCheck: () -> Boolean
    ) {
        if (!isActiveCheck()) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (!isActiveCheck()) return
            val name = child.name
            if (name == ".LightningTrash" || name == ".Trash" || name == ".lightning_trash" ||
                name == ".RecycleBin"
            ) {
                continue
            }
            if (child.isDirectory) {
                if (name == "Android") {
                    // Skip Android/data and Android/obb scoped dirs
                    val sub = child.listFiles() ?: continue
                    for (s in sub) {
                        if (s.isDirectory && s.name != "data" && s.name != "obb") {
                            collectFiles(s, bySize, isActiveCheck)
                        }
                    }
                } else {
                    collectFiles(child, bySize, isActiveCheck)
                }
            } else if (child.isFile) {
                val len = child.length()
                if (len > 0L) {
                    bySize.getOrPut(len) { mutableListOf() }.add(child)
                }
            }
        }
    }

    private fun computePartialSha256(file: File, size: Long): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        if (size <= PARTIAL_CHUNK_BYTES * 2L) {
            return computeFullSha256(file)
        }
        val buf = ByteArray(PARTIAL_CHUNK_BYTES)
        RandomAccessFile(file, "r").use { raf ->
            val headRead = raf.read(buf)
            if (headRead > 0) digest.update(buf, 0, headRead)
            raf.seek(size - PARTIAL_CHUNK_BYTES)
            val tailRead = raf.read(buf)
            if (tailRead > 0) digest.update(buf, 0, tailRead)
        }
        digest.digest().toHex()
    }.getOrNull()

    private fun computeFullSha256(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(FULL_BUFFER_BYTES)
        file.inputStream().buffered().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        digest.digest().toHex()
    }.getOrNull()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        private const val PARTIAL_CHUNK_BYTES = 8 * 1024
        private const val FULL_BUFFER_BYTES = 64 * 1024
    }
}
