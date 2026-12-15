/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.telegram

import android.content.Context
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.lightning.files.BuildConfig
import com.lightning.files.R
import com.lightning.files.filejob.fileJobNotificationTemplate
import com.lightning.files.provider.cloud.core.CloudAccountRecord
import com.lightning.files.provider.cloud.core.CloudCacheDatabase
import com.lightning.files.provider.cloud.core.CloudCredentialVault
import com.lightning.files.provider.cloud.core.CloudFileEntity
import com.lightning.files.provider.cloud.core.CloudProviderType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class TelegramManifestEntry(
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long,
    val messageIds: List<Long> = emptyList(),
    val chunkSizes: List<Long> = emptyList()
)

data class TelegramDriveManifest(
    val version: Int = 1,
    val manifestMessageId: Long = 0L,
    val entries: MutableMap<String, TelegramManifestEntry> = linkedMapOf()
)

internal object TelegramUploadProgressBus {
    private val listeners = ThreadLocal<((Long) -> Unit)?>()

    fun setListener(listener: (uploadedBytes: Long) -> Unit) {
        listeners.set(listener)
    }

    fun clearListener() {
        listeners.remove()
    }

    fun report(uploadedBytes: Long) {
        listeners.get()?.invoke(uploadedBytes)
    }
}

class TelegramTdSession private constructor(
    private val context: Context,
    val accountUuid: String,
    private val apiId: Int,
    private val apiHash: String
) {
    private val baseDir = File(context.filesDir, "tdlib/$accountUuid").apply { mkdirs() }
    private val dbDir = File(baseDir, "db").apply { mkdirs() }
    private val filesDir = File(baseDir, "files").apply { mkdirs() }

    private val _authState = MutableStateFlow<TdApi.AuthorizationState?>(null)
    val authState: StateFlow<TdApi.AuthorizationState?> = _authState

    private val pendingSends = ConcurrentHashMap<Long, CompletableDeferred<TdApi.Message>>()
    private val uploadProgressCallbacks = ConcurrentHashMap<Int, (Long) -> Unit>()

    @Volatile
    private var parametersSent = false

    val client: Client = Client.create(
        { obj -> handleUpdate(obj) },
        null,
        null
    )

    init {
        runCatching { Client.setLogMessageHandler(1, null) }
    }

    private fun handleUpdate(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateAuthorizationState -> {
                val state = obj.authorizationState
                _authState.value = state
                if (state is TdApi.AuthorizationStateWaitTdlibParameters && !parametersSent) {
                    parametersSent = true
                    val params = TdApi.SetTdlibParameters(
                        false,
                        dbDir.absolutePath,
                        filesDir.absolutePath,
                        ByteArray(0),
                        true,
                        true,
                        true,
                        false,
                        apiId,
                        apiHash,
                        "en",
                        Build.MODEL ?: "Android",
                        Build.VERSION.RELEASE ?: "14",
                        BuildConfig.VERSION_NAME
                    )
                    client.send(params) { /* handled via UpdateAuthorizationState */ }
                }
            }
            is TdApi.UpdateMessageSendSucceeded -> {
                pendingSends.remove(obj.oldMessageId)?.complete(obj.message)
            }
            is TdApi.UpdateMessageSendFailed -> {
                val err = TelegramUploadGuard.toAntiBanExceptionIfFlood(
                    context, accountUuid, obj.error.code, obj.error.message
                ) ?: IOException("Telegram send failed (${obj.error.code}): ${obj.error.message}")
                pendingSends.remove(obj.oldMessageId)?.completeExceptionally(err)
            }
            is TdApi.UpdateFile -> {
                val f = obj.file
                if (f.remote.isUploadingActive || f.remote.isUploadingCompleted) {
                    uploadProgressCallbacks[f.id]?.invoke(f.remote.uploadedSize)
                }
            }
        }
    }

    suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T {
        val deferred = CompletableDeferred<T>()
        client.send(function) { result ->
            if (result is TdApi.Error) {
                val err = TelegramUploadGuard.toAntiBanExceptionIfFlood(
                    context, accountUuid, result.code, result.message
                ) ?: IOException("Telegram error (${result.code}): ${result.message}")
                deferred.completeExceptionally(err)
            } else {
                @Suppress("UNCHECKED_CAST")
                deferred.complete(result as T)
            }
        }
        return deferred.await()
    }

    fun <T : TdApi.Object> sendBlocking(function: TdApi.Function<T>): T =
        runBlocking { send(function) }

    suspend fun sendDocumentAndWait(
        chatId: Long,
        file: File,
        caption: String = "",
        onUploadProgress: ((Long) -> Unit)? = null
    ): TdApi.Message {
        val inputFile = TdApi.InputFileLocal(file.absolutePath)
        val formattedCaption = if (caption.isNotEmpty()) TdApi.FormattedText(caption, emptyArray()) else null
        val content = TdApi.InputMessageDocument(inputFile, null, true, formattedCaption)
        val options = TdApi.MessageSendOptions().apply {
            disableNotification = true
        }
        val req = TdApi.SendMessage(chatId, null, null, options, null, content)

        val localMsg = send(req)
        if (localMsg.sendingState == null) {
            onUploadProgress?.invoke(file.length())
            return localMsg
        }
        val fileId = (localMsg.content as? TdApi.MessageDocument)?.document?.document?.id ?: 0
        if (fileId != 0 && onUploadProgress != null) {
            uploadProgressCallbacks[fileId] = onUploadProgress
        }
        val deferred = CompletableDeferred<TdApi.Message>()
        pendingSends[localMsg.id] = deferred
        try {
            // Re-check in case UpdateMessageSendSucceeded raced before put
            val check = runCatching { send(TdApi.GetMessage(chatId, localMsg.id)) }.getOrNull()
            if (check != null && check.sendingState == null && check.id != localMsg.id) {
                pendingSends.remove(localMsg.id)
                onUploadProgress?.invoke(file.length())
                return check
            }
            return withTimeout(UPLOAD_TIMEOUT_MS) { deferred.await() }.also {
                onUploadProgress?.invoke(file.length())
            }
        } finally {
            if (fileId != 0) {
                uploadProgressCallbacks.remove(fileId)
            }
        }
    }

    suspend fun awaitReady(timeoutMs: Long = 30_000L) {
        withTimeout(timeoutMs) {
            val state = _authState.first {
                it is TdApi.AuthorizationStateReady ||
                    it is TdApi.AuthorizationStateWaitPhoneNumber ||
                    it is TdApi.AuthorizationStateWaitCode ||
                    it is TdApi.AuthorizationStateWaitPassword ||
                    it is TdApi.AuthorizationStateClosed
            }
            if (state !is TdApi.AuthorizationStateReady) {
                throw IOException("Telegram account requires login (state=${state?.javaClass?.simpleName})")
            }
        }
    }

    fun close() {
        runCatching { client.send(TdApi.Close()) {} }
        sessions.remove(accountUuid, this)
    }

    companion object {
        private const val UPLOAD_TIMEOUT_MS = 10 * 60 * 1000L
        private val sessions = ConcurrentHashMap<String, TelegramTdSession>()

        fun getOrCreate(
            context: Context,
            accountUuid: String,
            apiId: Int,
            apiHash: String
        ): TelegramTdSession =
            sessions.getOrPut(accountUuid) {
                TelegramTdSession(context.applicationContext, accountUuid, apiId, apiHash)
            }

        fun getExisting(accountUuid: String): TelegramTdSession? = sessions[accountUuid]

        fun closeSession(accountUuid: String) {
            sessions.remove(accountUuid)?.close()
        }
    }
}

class TelegramClient(
    private val context: Context,
    private val accountUuid: String
) {
    private val vault = CloudCredentialVault.getInstance(context)
    private val cacheDb = CloudCacheDatabase.getInstance(context)
    private val manifestLock = ReentrantLock()
    private val baseDir = File(context.filesDir, "tdlib/$accountUuid").apply { mkdirs() }
    private val indexFile = File(baseDir, "index.json")

    @Volatile
    private var cachedManifest: TelegramDriveManifest? = null

    private fun requireAccountRecord(): CloudAccountRecord =
        runBlocking { vault.getAccount(accountUuid) }
            ?: throw IOException("Telegram account $accountUuid not found")

    private fun ensureSessionAndChat(): Pair<TelegramTdSession, Long> {
        val record = requireAccountRecord()
        val apiId = record.clientId.toIntOrNull()
            ?: throw IOException("Missing Telegram API ID")
        val apiHash = record.clientSecret.takeIf { it.isNotBlank() }
            ?: throw IOException("Missing Telegram API Hash")
        val session = TelegramTdSession.getOrCreate(context, accountUuid, apiId, apiHash)
        runBlocking {
            try {
                session.awaitReady()
            } catch (e: Exception) {
                vault.markReauthRequired(accountUuid)
                throw e as? IOException ?: IOException("Telegram auth error", e)
            }
        }
        val chatId = record.endpointUrl.toLongOrNull()?.takeIf { it != 0L }
            ?: runBlocking { resolveOrCreateDriveChat(session, record) }
        return session to chatId
    }

    suspend fun resolveOrCreateDriveChat(
        session: TelegramTdSession,
        record: CloudAccountRecord
    ): Long {
        val chats = session.send(TdApi.GetChats(TdApi.ChatListMain(), 100))
        for (id in chats.chatIds) {
            val chat = runCatching { session.send(TdApi.GetChat(id)) }.getOrNull() ?: continue
            if (chat.title == DRIVE_CHANNEL_TITLE && chat.type is TdApi.ChatTypeSupergroup) {
                vault.saveAccount(record.copy(endpointUrl = chat.id.toString()))
                return chat.id
            }
        }
        val created = runCatching {
            session.send(
                TdApi.CreateNewSupergroupChat(
                    DRIVE_CHANNEL_TITLE,
                    false,
                    true,
                    "Private storage channel for Lightning Files",
                    null,
                    0,
                    false
                )
            )
        }.getOrElse {
            val me = session.send(TdApi.GetMe())
            session.send(TdApi.CreatePrivateChat(me.id, false))
        }
        vault.saveAccount(record.copy(endpointUrl = created.id.toString()))
        return created.id
    }

    private fun loadManifest(forceRefresh: Boolean): TelegramDriveManifest = manifestLock.withLock {
        if (!forceRefresh) {
            cachedManifest?.let { return it }
            if (indexFile.exists()) {
                runCatching {
                    return parseManifest(indexFile.readText(StandardCharsets.UTF_8)).also {
                        cachedManifest = it
                    }
                }
            }
        }

        val (session, chatId) = ensureSessionAndChat()
        val pinned = runBlocking {
            runCatching { session.send(TdApi.GetChatPinnedMessage(chatId)) }.getOrNull()
        }
        val doc = (pinned?.content as? TdApi.MessageDocument)?.document
        if (pinned != null && doc != null && doc.fileName == INDEX_FILE_NAME) {
            val downloaded = runBlocking {
                session.send(TdApi.DownloadFile(doc.document.id, 32, 0, 0, true))
            }
            val localPath = downloaded.local.path
            if (localPath.isNotEmpty() && File(localPath).exists()) {
                val jsonText = File(localPath).readText(StandardCharsets.UTF_8)
                val parsed = parseManifest(jsonText).copy(manifestMessageId = pinned.id)
                indexFile.writeText(jsonText, StandardCharsets.UTF_8)
                cachedManifest = parsed
                syncCacheDb(parsed)
                return parsed
            }
        }

        val fresh = TelegramDriveManifest()
        cachedManifest = fresh
        return fresh
    }

    private fun saveManifest(manifest: TelegramDriveManifest) = manifestLock.withLock {
        val (session, chatId) = ensureSessionAndChat()
        val oldManifestMsgId = manifest.manifestMessageId

        val jsonText = serializeManifest(manifest)
        indexFile.writeText(jsonText, StandardCharsets.UTF_8)

        val tempUpload = File(baseDir, INDEX_FILE_NAME)
        tempUpload.writeText(jsonText, StandardCharsets.UTF_8)
        val sentMsg = runBlocking {
            session.sendDocumentAndWait(chatId, tempUpload, "LightningFiles Drive Index")
        }
        runBlocking {
            runCatching {
                session.send(TdApi.PinChatMessage(chatId, sentMsg.id, true, false))
            }
            if (oldManifestMsgId != 0L && oldManifestMsgId != sentMsg.id) {
                runCatching {
                    session.send(TdApi.DeleteMessages(chatId, longArrayOf(oldManifestMsgId), true))
                }
            }
        }
        val updated = manifest.copy(manifestMessageId = sentMsg.id)
        cachedManifest = updated
        syncCacheDb(updated)
    }

    private fun syncCacheDb(manifest: TelegramDriveManifest) {
        val byParent = manifest.entries.values.groupBy { parentOf(it.path) }
        for ((parent, children) in byParent) {
            cacheDb.replaceChildren(
                PROVIDER_KEY,
                accountUuid,
                parent,
                children.map { it.toEntity(accountUuid) }
            )
        }
    }

    fun listChildren(segments: List<String>, forceRefresh: Boolean = false): List<CloudFileEntity> {
        val manifest = loadManifest(forceRefresh)
        val parentPath = segmentsToPath(segments)
        return manifest.entries.values
            .filter { parentOf(it.path) == parentPath }
            .sortedWith(compareByDescending<TelegramManifestEntry> { it.isDir }.thenBy { nameOf(it.path).lowercase() })
            .map { it.toEntity(accountUuid) }
    }

    fun resolveSegments(segments: List<String>): CloudFileEntity? {
        if (segments.isEmpty()) {
            return CloudFileEntity(
                providerKey = PROVIDER_KEY,
                accountUuid = accountUuid,
                itemId = "/",
                parentPath = "/",
                name = "",
                isDirectory = true,
                size = 0L,
                modifiedTimeMillis = 0L,
                revisionOrEtag = null
            )
        }
        val targetPath = segmentsToPath(segments)
        val manifest = loadManifest(forceRefresh = false)
        return manifest.entries[targetPath]?.toEntity(accountUuid)
    }

    fun createFolder(segments: List<String>): CloudFileEntity = manifestLock.withLock {
        val targetPath = segmentsToPath(segments)
        val manifest = loadManifest(forceRefresh = false)
        if (manifest.entries.containsKey(targetPath)) {
            throw IOException("Directory already exists: $targetPath")
        }
        val now = System.currentTimeMillis()
        ensureParentDirsLocked(manifest, segments.dropLast(1), now)
        val entry = TelegramManifestEntry(
            path = targetPath,
            isDir = true,
            size = 0L,
            mtime = now
        )
        manifest.entries[targetPath] = entry
        saveManifest(manifest)
        return entry.toEntity(accountUuid)
    }

    fun uploadFile(segments: List<String>, tempFile: File, size: Long): CloudFileEntity {
        TelegramUploadGuard.checkBeforeUpload(context, accountUuid, size)
        val targetPath = segmentsToPath(segments)
        val (session, chatId) = ensureSessionAndChat()
        val fileName = segments.lastOrNull() ?: "file"

        val messageIds = mutableListOf<Long>()
        val chunkSizes = mutableListOf<Long>()

        if (size > 0L && size <= MAX_CHUNK_BYTES) {
            val uploadCopy = File(baseDir, "up_${System.nanoTime()}_$fileName")
            try {
                tempFile.copyTo(uploadCopy, overwrite = true)
                val sent = runBlocking {
                    session.sendDocumentAndWait(chatId, uploadCopy) { chunkUploaded ->
                        TelegramUploadProgressBus.report(chunkUploaded.coerceAtMost(size))
                    }
                }
                messageIds += sent.id
                chunkSizes += size
            } finally {
                uploadCopy.delete()
            }
        } else if (size > MAX_CHUNK_BYTES) {
            val totalParts = ((size + MAX_CHUNK_BYTES - 1L) / MAX_CHUNK_BYTES).toInt()
            val partFiles = mutableListOf<File>()
            val notifManager = NotificationManagerCompat.from(context)
            val splitChannelId = fileJobNotificationTemplate.channelTemplate.id
            val totalStr = Formatter.formatShortFileSize(context, size)
            try {
                val buffer = ByteArray(1024 * 1024)
                FileInputStream(tempFile).use { input ->
                    var remaining = size
                    var splitTotal = 0L
                    var partIndex = 1
                    var lastSplitNotifyMs = 0L
                    while (remaining > 0L) {
                        val partSize = minOf(remaining, MAX_CHUNK_BYTES)
                        val partFile = File(
                            baseDir,
                            "up_${System.nanoTime()}_${fileName}.part%03d".format(partIndex)
                        )
                        partFiles += partFile
                        FileOutputStream(partFile).use { out ->
                            var written = 0L
                            while (written < partSize) {
                                val toRead = minOf(buffer.size.toLong(), partSize - written).toInt()
                                val read = input.read(buffer, 0, toRead)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                                written += read
                                splitTotal += read
                                val nowMs = System.currentTimeMillis()
                                if (nowMs - lastSplitNotifyMs >= 250L || splitTotal >= size) {
                                    lastSplitNotifyMs = nowMs
                                    val splitStr = Formatter.formatShortFileSize(context, splitTotal)
                                    val pct = ((splitTotal * 100L) / size).toInt().coerceIn(0, 100)
                                    val notif = NotificationCompat.Builder(context, splitChannelId)
                                        .setSmallIcon(R.drawable.notification_icon)
                                        .setContentTitle(
                                            context.getString(R.string.telegram_splitting_notification_title, fileName)
                                        )
                                        .setContentText(
                                            context.getString(
                                                R.string.telegram_splitting_notification_text,
                                                partIndex,
                                                totalParts,
                                                splitStr,
                                                totalStr
                                            )
                                        )
                                        .setOngoing(true)
                                        .setOnlyAlertOnce(true)
                                        .setProgress(100, pct, false)
                                        .build()
                                    runCatching { notifManager.notify(SPLIT_NOTIFICATION_ID, notif) }
                                }
                            }
                        }
                        remaining -= partFile.length()
                        partIndex++
                    }
                }
                runCatching { notifManager.cancel(SPLIT_NOTIFICATION_ID) }

                var uploadedBefore = 0L
                for (partFile in partFiles) {
                    val partLen = partFile.length()
                    val baseOffset = uploadedBefore
                    val sent = runBlocking {
                        session.sendDocumentAndWait(chatId, partFile) { chunkUploaded ->
                            TelegramUploadProgressBus.report(
                                (baseOffset + chunkUploaded).coerceAtMost(size)
                            )
                        }
                    }
                    messageIds += sent.id
                    chunkSizes += partLen
                    uploadedBefore += partLen
                }
            } finally {
                runCatching { notifManager.cancel(SPLIT_NOTIFICATION_ID) }
                for (pf in partFiles) {
                    runCatching { pf.delete() }
                }
            }
        }

        return manifestLock.withLock {
            val manifest = loadManifest(forceRefresh = false)
            val now = System.currentTimeMillis()
            ensureParentDirsLocked(manifest, segments.dropLast(1), now)

            val oldIds = manifest.entries[targetPath]?.messageIds.orEmpty()
            val entry = TelegramManifestEntry(
                path = targetPath,
                isDir = false,
                size = size,
                mtime = now,
                messageIds = messageIds,
                chunkSizes = chunkSizes
            )
            manifest.entries[targetPath] = entry
            deleteUnreferencedMessages(session, chatId, manifest, oldIds)
            saveManifest(manifest)
            TelegramUploadGuard.recordUpload(context, accountUuid, size)
            entry.toEntity(accountUuid)
        }
    }

    fun openInputStream(segments: List<String>): InputStream {
        val targetPath = segmentsToPath(segments)
        val manifest = loadManifest(forceRefresh = false)
        val entry = manifest.entries[targetPath]
            ?: throw IOException("File not found: $targetPath")
        if (entry.isDir) throw IOException("Cannot open directory as stream: $targetPath")
        if (entry.size == 0L || entry.messageIds.isEmpty()) {
            return java.io.ByteArrayInputStream(ByteArray(0))
        }
        val (session, chatId) = ensureSessionAndChat()

        return object : InputStream() {
            private var chunkIdx = 0
            private var currentStream: FileInputStream? = null

            private fun ensureStream(): FileInputStream? {
                while (currentStream == null && chunkIdx < entry.messageIds.size) {
                    val localFile = downloadChunkFile(session, chatId, entry.messageIds[chunkIdx])
                    currentStream = FileInputStream(localFile)
                }
                return currentStream
            }

            override fun read(): Int {
                val b = ByteArray(1)
                val n = read(b, 0, 1)
                return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (true) {
                    val stream = ensureStream() ?: return -1
                    val n = stream.read(b, off, len)
                    if (n >= 0) return n
                    stream.close()
                    currentStream = null
                    chunkIdx++
                }
            }

            override fun close() {
                currentStream?.close()
                currentStream = null
            }
        }
    }

    fun downloadRange(segments: List<String>, start: Long, endInclusive: Long): ByteArray {
        val targetPath = segmentsToPath(segments)
        val manifest = loadManifest(forceRefresh = false)
        val entry = manifest.entries[targetPath]
            ?: throw IOException("File not found: $targetPath")
        if (entry.isDir || entry.size == 0L || start >= entry.size) return ByteArray(0)
        val clampedEnd = minOf(endInclusive, entry.size - 1L)
        if (clampedEnd < start) return ByteArray(0)

        val (session, chatId) = ensureSessionAndChat()
        val out = ByteArrayOutputStream((clampedEnd - start + 1L).toInt())

        var chunkStart = 0L
        for (i in entry.messageIds.indices) {
            val chunkLen = entry.chunkSizes.getOrElse(i) { entry.size }
            val chunkEnd = chunkStart + chunkLen - 1L
            if (chunkEnd >= start && chunkStart <= clampedEnd) {
                val localFile = downloadChunkFile(session, chatId, entry.messageIds[i])
                val readFrom = maxOf(0L, start - chunkStart)
                val readTo = minOf(chunkLen - 1L, clampedEnd - chunkStart)
                val count = (readTo - readFrom + 1L).toInt()
                val buf = ByteArray(count)
                RandomAccessFile(localFile, "r").use { raf ->
                    raf.seek(readFrom)
                    raf.readFully(buf)
                }
                out.write(buf)
            }
            chunkStart += chunkLen
            if (chunkStart > clampedEnd) break
        }
        return out.toByteArray()
    }

    private fun downloadChunkFile(session: TelegramTdSession, chatId: Long, messageId: Long): File {
        val msg = runBlocking { session.send(TdApi.GetMessage(chatId, messageId)) }
        val doc = (msg.content as? TdApi.MessageDocument)?.document
            ?: throw IOException("Telegram message $messageId has no document")
        val downloaded = runBlocking {
            session.send(TdApi.DownloadFile(doc.document.id, 32, 0, 0, true))
        }
        val path = downloaded.local.path
        if (path.isEmpty() || !File(path).exists()) {
            throw IOException("Failed to download Telegram file ${doc.document.id}")
        }
        return File(path)
    }

    fun delete(segments: List<String>) = manifestLock.withLock {
        val targetPath = segmentsToPath(segments)
        val manifest = loadManifest(forceRefresh = false)
        val removed = mutableListOf<Long>()
        val keysToRemove = manifest.entries.keys.filter {
            it == targetPath || it.startsWith("$targetPath/")
        }
        if (keysToRemove.isEmpty()) {
            throw IOException("Not found: $targetPath")
        }
        for (k in keysToRemove) {
            manifest.entries.remove(k)?.messageIds?.let { removed += it }
        }
        val (session, chatId) = ensureSessionAndChat()
        deleteUnreferencedMessages(session, chatId, manifest, removed)
        saveManifest(manifest)
    }

    fun move(sourceSegments: List<String>, targetSegments: List<String>) = manifestLock.withLock {
        val srcPath = segmentsToPath(sourceSegments)
        val dstPath = segmentsToPath(targetSegments)
        val manifest = loadManifest(forceRefresh = false)
        val now = System.currentTimeMillis()
        ensureParentDirsLocked(manifest, targetSegments.dropLast(1), now)

        val affected = manifest.entries.keys.filter { it == srcPath || it.startsWith("$srcPath/") }
        if (affected.isEmpty()) throw IOException("Source not found: $srcPath")

        for (oldKey in affected) {
            val entry = manifest.entries.remove(oldKey) ?: continue
            val newKey = if (oldKey == srcPath) dstPath else "$dstPath${oldKey.removePrefix(srcPath)}"
            manifest.entries[newKey] = entry.copy(path = newKey, mtime = now)
        }
        saveManifest(manifest)
    }

    fun copy(sourceSegments: List<String>, targetSegments: List<String>) = manifestLock.withLock {
        val srcPath = segmentsToPath(sourceSegments)
        val dstPath = segmentsToPath(targetSegments)
        val manifest = loadManifest(forceRefresh = false)
        val now = System.currentTimeMillis()
        ensureParentDirsLocked(manifest, targetSegments.dropLast(1), now)

        val affected = manifest.entries.keys.filter { it == srcPath || it.startsWith("$srcPath/") }
        if (affected.isEmpty()) throw IOException("Source not found: $srcPath")

        for (oldKey in affected) {
            val entry = manifest.entries[oldKey] ?: continue
            val newKey = if (oldKey == srcPath) dstPath else "$dstPath${oldKey.removePrefix(srcPath)}"
            manifest.entries[newKey] = entry.copy(path = newKey, mtime = now)
        }
        saveManifest(manifest)
    }

    fun getUsedBytes(): Long {
        val manifest = runCatching { loadManifest(forceRefresh = false) }.getOrNull() ?: return 0L
        return manifest.entries.values.filter { !it.isDir }.sumOf { it.size }
    }

    private fun deleteUnreferencedMessages(
        session: TelegramTdSession,
        chatId: Long,
        manifest: TelegramDriveManifest,
        candidateIds: List<Long>
    ) {
        if (candidateIds.isEmpty()) return
        val stillUsed = manifest.entries.values.flatMapTo(HashSet()) { it.messageIds }
        val toDelete = candidateIds.filter { it !in stillUsed }.distinct()
        if (toDelete.isEmpty()) return
        runBlocking {
            runCatching {
                session.send(TdApi.DeleteMessages(chatId, toDelete.toLongArray(), true))
            }
        }
    }

    private fun ensureParentDirsLocked(
        manifest: TelegramDriveManifest,
        parentSegments: List<String>,
        now: Long
    ) {
        var current = ""
        for (seg in parentSegments) {
            current = "$current/$seg"
            if (!manifest.entries.containsKey(current)) {
                manifest.entries[current] = TelegramManifestEntry(
                    path = current,
                    isDir = true,
                    size = 0L,
                    mtime = now
                )
            }
        }
    }

    private fun TelegramManifestEntry.toEntity(accountUuid: String): CloudFileEntity =
        CloudFileEntity(
            providerKey = PROVIDER_KEY,
            accountUuid = accountUuid,
            itemId = path,
            parentPath = parentOf(path),
            name = nameOf(path),
            isDirectory = isDir,
            size = size,
            modifiedTimeMillis = mtime,
            revisionOrEtag = messageIds.firstOrNull()?.toString()
        )

    private fun segmentsToPath(segments: List<String>): String =
        if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")

    private fun parentOf(path: String): String {
        val idx = path.lastIndexOf('/')
        return if (idx <= 0) "/" else path.substring(0, idx)
    }

    private fun nameOf(path: String): String = path.substringAfterLast('/')

    private fun parseManifest(jsonText: String): TelegramDriveManifest {
        val root = JSONObject(jsonText)
        val version = root.optInt("version", 1)
        val entries = linkedMapOf<String, TelegramManifestEntry>()
        val arr = root.optJSONArray("entries") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val path = obj.getString("path")
            val msgArr = obj.optJSONArray("messageIds") ?: JSONArray()
            val msgIds = List(msgArr.length()) { idx -> msgArr.getLong(idx) }
            val sizeArr = obj.optJSONArray("chunkSizes") ?: JSONArray()
            val chunkSizes = List(sizeArr.length()) { idx -> sizeArr.getLong(idx) }
            entries[path] = TelegramManifestEntry(
                path = path,
                isDir = obj.optBoolean("isDir", false),
                size = obj.optLong("size", 0L),
                mtime = obj.optLong("mtime", 0L),
                messageIds = msgIds,
                chunkSizes = chunkSizes
            )
        }
        return TelegramDriveManifest(version = version, entries = entries)
    }

    private fun serializeManifest(manifest: TelegramDriveManifest): String {
        val arr = JSONArray()
        for (entry in manifest.entries.values) {
            val obj = JSONObject()
                .put("path", entry.path)
                .put("isDir", entry.isDir)
                .put("size", entry.size)
                .put("mtime", entry.mtime)
                .put("messageIds", JSONArray(entry.messageIds))
                .put("chunkSizes", JSONArray(entry.chunkSizes))
            arr.put(obj)
        }
        return JSONObject()
            .put("version", manifest.version)
            .put("updatedAt", System.currentTimeMillis())
            .put("entries", arr)
            .toString()
    }

    companion object {
        const val PROVIDER_KEY = "telegram"
        private const val DRIVE_CHANNEL_TITLE = "LightningFiles Drive"
        private const val INDEX_FILE_NAME = "lightning_drive_index.json"
        private const val MAX_CHUNK_BYTES = 1_900_000_000L
        private const val SPLIT_NOTIFICATION_ID = 98421
    }
}
