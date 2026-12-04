/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.gdrive

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java8.nio.channels.SeekableByteChannel
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException

internal class DriveReadSeekableByteChannel(
    private val client: DriveRestClient,
    private val entity: DriveFileEntity
) : SeekableByteChannel {
    private var position = 0L
    private var open = true

    override fun isOpen(): Boolean = open

    override fun close() {
        open = false
    }

    override fun position(): Long {
        ensureOpen()
        return position
    }

    override fun position(newPosition: Long): SeekableByteChannel {
        ensureOpen()
        require(newPosition >= 0L) { "Negative position: $newPosition" }
        position = newPosition
        return this
    }

    override fun size(): Long {
        ensureOpen()
        return entity.size
    }

    @Throws(IOException::class)
    override fun read(dst: ByteBuffer): Int {
        ensureOpen()
        val remaining = dst.remaining()
        if (remaining == 0) return 0
        if (position >= entity.size) return -1
        val endInclusive = minOf(position + remaining - 1L, entity.size - 1L)
        val bytes = client.downloadRange(entity.fileId, position, endInclusive)
        if (bytes.isEmpty()) return -1
        dst.put(bytes, 0, minOf(bytes.size, remaining))
        position += bytes.size
        return bytes.size
    }

    override fun write(src: ByteBuffer): Int {
        throw NonWritableChannelException()
    }

    override fun truncate(size: Long): SeekableByteChannel {
        throw NonWritableChannelException()
    }

    private fun ensureOpen() {
        if (!open) throw ClosedChannelException()
    }

    private class NonWritableChannelException : UnsupportedOperationException("Read-only channel")
}

internal class DriveWriteSeekableByteChannel(
    private val context: Context,
    private val accountUuid: String,
    private val existingFileId: String?,
    private val expectedMd5: String?,
    private val parentId: String,
    private val fileName: String,
    private val mimeType: String,
    private val onCompleted: (() -> Unit)? = null
) : SeekableByteChannel {
    private val tempFile = File.createTempFile("gdrive_write_", ".tmp", context.cacheDir)
    private val raf = RandomAccessFile(tempFile, "rw")
    private val channel = raf.channel
    private var open = true

    override fun isOpen(): Boolean = open

    override fun position(): Long = channel.position()

    override fun position(newPosition: Long): SeekableByteChannel {
        channel.position(newPosition)
        return this
    }

    override fun size(): Long = channel.size()

    override fun read(dst: ByteBuffer): Int = channel.read(dst)

    override fun write(src: ByteBuffer): Int = channel.write(src)

    override fun truncate(size: Long): SeekableByteChannel {
        channel.truncate(size)
        return this
    }

    @Throws(IOException::class)
    override fun close() {
        if (!open) return
        open = false
        try {
            channel.close()
            raf.close()
            if (existingFileId != null) {
                DriveWriteBackWorker.enqueue(
                    context = context,
                    accountUuid = accountUuid,
                    fileId = existingFileId,
                    expectedMd5 = expectedMd5,
                    parentId = parentId,
                    fileName = fileName,
                    mimeType = mimeType,
                    tempFilePath = tempFile.absolutePath
                )
            } else {
                val client = DriveRestClient(context, accountUuid)
                client.resumableUpload(
                    existingFileId = null,
                    parentId = parentId,
                    name = fileName,
                    mimeType = mimeType,
                    totalBytes = tempFile.length(),
                    streamProvider = { tempFile.inputStream().buffered() }
                )
                tempFile.delete()
            }
            onCompleted?.invoke()
        } catch (e: Exception) {
            tempFile.delete()
            throw e as? IOException ?: IOException("Drive upload failed", e)
        }
    }
}

class DriveWriteBackWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val accountUuid = inputData.getString(KEY_ACCOUNT_UUID) ?: return Result.failure()
        val fileId = inputData.getString(KEY_FILE_ID) ?: return Result.failure()
        val expectedMd5 = inputData.getString(KEY_EXPECTED_MD5)
        val parentId = inputData.getString(KEY_PARENT_ID) ?: DriveRestClient.ROOT_ID
        val fileName = inputData.getString(KEY_FILE_NAME) ?: "file"
        val mimeType = inputData.getString(KEY_MIME_TYPE) ?: "application/octet-stream"
        val tempPath = inputData.getString(KEY_TEMP_PATH) ?: return Result.failure()
        val tempFile = File(tempPath)
        if (!tempFile.exists()) return Result.failure()

        return try {
            val client = DriveRestClient(applicationContext, accountUuid)
            val remoteMeta = client.getFileMetadata(fileId)
            if (!expectedMd5.isNullOrBlank() &&
                !remoteMeta.md5Checksum.isNullOrBlank() &&
                remoteMeta.md5Checksum != expectedMd5
            ) {
                // Remote file changed since it was opened; abort silent overwrite.
                tempFile.delete()
                return Result.failure()
            }
            client.resumableUpload(
                existingFileId = fileId,
                parentId = parentId,
                name = fileName,
                mimeType = mimeType,
                totalBytes = tempFile.length(),
                streamProvider = { tempFile.inputStream().buffered() }
            )
            tempFile.delete()
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else {
                tempFile.delete()
                Result.failure()
            }
        }
    }

    companion object {
        private const val KEY_ACCOUNT_UUID = "account_uuid"
        private const val KEY_FILE_ID = "file_id"
        private const val KEY_EXPECTED_MD5 = "expected_md5"
        private const val KEY_PARENT_ID = "parent_id"
        private const val KEY_FILE_NAME = "file_name"
        private const val KEY_MIME_TYPE = "mime_type"
        private const val KEY_TEMP_PATH = "temp_path"

        fun enqueue(
            context: Context,
            accountUuid: String,
            fileId: String,
            expectedMd5: String?,
            parentId: String,
            fileName: String,
            mimeType: String,
            tempFilePath: String
        ) {
            val request = OneTimeWorkRequestBuilder<DriveWriteBackWorker>()
                .setInputData(
                    workDataOf(
                        KEY_ACCOUNT_UUID to accountUuid,
                        KEY_FILE_ID to fileId,
                        KEY_EXPECTED_MD5 to expectedMd5,
                        KEY_PARENT_ID to parentId,
                        KEY_FILE_NAME to fileName,
                        KEY_MIME_TYPE to mimeType,
                        KEY_TEMP_PATH to tempFilePath
                    )
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "gdrive_writeback_$fileId",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
