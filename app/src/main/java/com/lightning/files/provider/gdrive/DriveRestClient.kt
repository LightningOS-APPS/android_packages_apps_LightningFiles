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
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class DriveReauthRequiredException(
    val accountUuid: String,
    message: String = "Google Drive sign in required"
) : IOException(message)

class DriveRestClient(
    private val context: Context,
    private val accountUuid: String,
    private val store: DriveAccountStore = DriveCredentialVault.getInstance(context),
    private val dao: DriveFileDao = DriveCacheDatabase.getInstance(context).driveFileDao()
) {
    private val authenticator = DriveTokenAuthenticator(accountUuid, store)
    @Volatile
    private var lastChangesSyncAtMs: Long = 0L
    @Volatile
    private var realRootId: String? = null

    private fun currentAccessToken(): String {
        val account = runBlocking { store.getAccount(accountUuid) }
            ?: throw DriveReauthRequiredException(accountUuid, "Google Drive account not found")
        if (account.reauthRequired || (account.accessToken.isBlank() && account.refreshToken.isBlank())) {
            throw DriveReauthRequiredException(accountUuid)
        }
        return account.accessToken
    }

    private fun openAuthorizedConnection(
        urlString: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        contentType: String? = null,
        streamWriter: ((HttpURLConnection) -> Unit)? = null
    ): HttpURLConnection {
        var token = currentAccessToken()
        var attempt = 0
        while (true) {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 25_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                if (method == "PATCH") {
                    try {
                        requestMethod = "PATCH"
                    } catch (_: Exception) {
                        requestMethod = "POST"
                        setRequestProperty("X-HTTP-Method-Override", "PATCH")
                    }
                } else {
                    requestMethod = method
                }
                setRequestProperty("Authorization", "Bearer $token")
                if (contentType != null) {
                    setRequestProperty("Content-Type", contentType)
                }
                for ((k, v) in headers) {
                    setRequestProperty(k, v)
                }
                if (bodyBytes != null || streamWriter != null) {
                    doOutput = true
                }
            }
            if (bodyBytes != null) {
                conn.setFixedLengthStreamingMode(bodyBytes.size)
                conn.outputStream.use { it.write(bodyBytes) }
            } else if (streamWriter != null) {
                streamWriter(conn)
            }
            val code = conn.responseCode
            if (code == 401 && attempt == 0) {
                conn.disconnect()
                val refreshed = authenticator.refreshAfterUnauthorized(token)
                if (refreshed.isNullOrBlank()) {
                    throw DriveReauthRequiredException(accountUuid)
                }
                token = refreshed
                attempt++
                continue
            }
            if (code == 401) {
                conn.disconnect()
                throw DriveReauthRequiredException(accountUuid)
            }
            return conn
        }
    }

    private fun readConnectionBody(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    @Throws(IOException::class)
    fun resolveSegments(segments: List<String>): DriveFileEntity? {
        if (segments.isEmpty()) {
            return DriveFileEntity(
                accountUuid = accountUuid,
                fileId = ROOT_ID,
                parentId = "",
                name = "",
                mimeType = MIME_FOLDER,
                size = 0L,
                modifiedTime = 0L,
                md5Checksum = null
            )
        }
        syncChangesIfNeeded()
        var currentParentId = ROOT_ID
        var currentEntity: DriveFileEntity? = null
        for (segment in segments) {
            var cached = dao.getByParentAndName(accountUuid, currentParentId, segment)
            if (cached == null) {
                listChildren(currentParentId, forceRefresh = true)
                cached = dao.getByParentAndName(accountUuid, currentParentId, segment)
            }
            currentEntity = cached ?: return null
            currentParentId = currentEntity.fileId
        }
        return currentEntity
    }

    @Throws(IOException::class)
    fun listChildren(parentId: String, forceRefresh: Boolean = false): List<DriveFileEntity> {
        if (!forceRefresh) {
            syncChangesIfNeeded()
            val cached = dao.listByParent(accountUuid, parentId)
            if (cached.isNotEmpty()) {
                return cached
            }
        }
        val collected = mutableListOf<DriveFileEntity>()
        var pageToken: String? = null
        do {
            val q = URLEncoder.encode("'$parentId' in parents and trashed = false", "UTF-8")
            val fields = URLEncoder.encode(
                "nextPageToken,files(id,name,mimeType,size,modifiedTime,md5Checksum,parents)",
                "UTF-8"
            )
            val url = buildString {
                append("$BASE_URL/files?q=$q&fields=$fields&pageSize=1000")
                if (!pageToken.isNullOrBlank()) {
                    append("&pageToken=${URLEncoder.encode(pageToken, "UTF-8")}")
                }
            }
            val conn = openAuthorizedConnection(url)
            try {
                val code = conn.responseCode
                val body = readConnectionBody(conn)
                if (code !in 200..299) {
                    throw IOException("Drive list failed ($code): $body")
                }
                val json = JSONObject(body)
                val filesArray = json.optJSONArray("files") ?: JSONArray()
                for (i in 0 until filesArray.length()) {
                    val item = filesArray.optJSONObject(i) ?: continue
                    if (parentId == ROOT_ID && realRootId == null) {
                        val rawParent = item.optJSONArray("parents")?.optString(0, "").orEmpty()
                        if (rawParent.isNotBlank() && rawParent != ROOT_ID) {
                            realRootId = rawParent
                        }
                    }
                    collected += parseFileEntity(
                        item,
                        fallbackParent = parentId,
                        overrideParent = if (parentId == ROOT_ID) ROOT_ID else null
                    )
                }
                pageToken = json.optString("nextPageToken", "").takeIf { it.isNotBlank() }
            } finally {
                conn.disconnect()
            }
        } while (pageToken != null)

        dao.deleteByParent(accountUuid, parentId)
        if (collected.isNotEmpty()) {
            dao.upsertAll(collected)
        }
        ensureStartPageTokenInitialized()
        lastChangesSyncAtMs = System.currentTimeMillis()
        return collected
    }

    fun syncChangesIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastChangesSyncAtMs < CHANGES_SYNC_INTERVAL_MS) return
        val state = dao.getAccountState(accountUuid) ?: return
        if (state.startPageToken.isBlank()) return
        lastChangesSyncAtMs = now
        runCatching {
            var token: String? = state.startPageToken
            var newStartToken: String? = null
            while (token != null) {
                val fields = URLEncoder.encode(
                    "nextPageToken,newStartPageToken,changes(fileId,removed,file(id,name,mimeType,size,modifiedTime,md5Checksum,parents,trashed))",
                    "UTF-8"
                )
                val url = "$BASE_URL/changes?pageToken=${URLEncoder.encode(token, "UTF-8")}&fields=$fields"
                val conn = openAuthorizedConnection(url)
                try {
                    if (conn.responseCode !in 200..299) return
                    val json = JSONObject(readConnectionBody(conn))
                    val changes = json.optJSONArray("changes") ?: JSONArray()
                    for (i in 0 until changes.length()) {
                        val ch = changes.optJSONObject(i) ?: continue
                        val fileId = ch.optString("fileId", "")
                        val removed = ch.optBoolean("removed", false)
                        val fileObj = ch.optJSONObject("file")
                        val trashed = fileObj?.optBoolean("trashed", false) == true
                        if (removed || trashed || fileObj == null) {
                            if (fileId.isNotEmpty()) dao.deleteById(accountUuid, fileId)
                        } else {
                            dao.upsert(parseFileEntity(fileObj, fallbackParent = ROOT_ID))
                        }
                    }
                    token = json.optString("nextPageToken", "").takeIf { it.isNotBlank() }
                    val candidateStart = json.optString("newStartPageToken", "")
                    if (candidateStart.isNotBlank()) newStartToken = candidateStart
                } finally {
                    conn.disconnect()
                }
            }
            if (!newStartToken.isNullOrBlank()) {
                dao.saveAccountState(DriveAccountStateEntity(accountUuid, newStartToken!!))
            }
        }
    }

    private fun ensureStartPageTokenInitialized() {
        if (dao.getAccountState(accountUuid) != null) return
        runCatching {
            val conn = openAuthorizedConnection("$BASE_URL/changes/startPageToken")
            try {
                if (conn.responseCode !in 200..299) return
                val token = JSONObject(readConnectionBody(conn)).optString("startPageToken", "")
                if (token.isNotBlank()) {
                    dao.saveAccountState(DriveAccountStateEntity(accountUuid, token))
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    @Throws(IOException::class)
    fun getStorageQuota(): Pair<Long, Long>? {
        val conn = openAuthorizedConnection(
            "https://www.googleapis.com/drive/v3/about?fields=storageQuota(limit,usage)"
        )
        return try {
            if (conn.responseCode !in 200..299) return null
            val json = JSONObject(readConnectionBody(conn))
            val quota = json.optJSONObject("storageQuota") ?: return null
            val used = quota.optString("usage").toLongOrNull() ?: 0L
            val total = quota.optString("limit").toLongOrNull() ?: 0L
            used to total
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun getFileMetadata(fileId: String): DriveFileEntity {
        val fields = URLEncoder.encode(
            "id,name,mimeType,size,modifiedTime,md5Checksum,parents,trashed",
            "UTF-8"
        )
        val conn = openAuthorizedConnection("$BASE_URL/files/$fileId?fields=$fields")
        try {
            val code = conn.responseCode
            val body = readConnectionBody(conn)
            if (code !in 200..299) throw IOException("Drive metadata failed ($code): $body")
            val entity = parseFileEntity(JSONObject(body), fallbackParent = ROOT_ID)
            dao.upsert(entity)
            return entity
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun openMediaInputStream(entity: DriveFileEntity): InputStream {
        val url = if (entity.isWorkspaceDocument) {
            val exportMime = workspaceExportMime(entity.mimeType)
            "$BASE_URL/files/${entity.fileId}/export?mimeType=${URLEncoder.encode(exportMime, "UTF-8")}"
        } else {
            "$BASE_URL/files/${entity.fileId}?alt=media"
        }
        val conn = openAuthorizedConnection(url)
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = readConnectionBody(conn)
            conn.disconnect()
            throw IOException("Drive download failed ($code): $err")
        }
        val stream = conn.inputStream
        return object : FilterInputStream(stream) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    @Throws(IOException::class)
    fun downloadRange(fileId: String, start: Long, endInclusive: Long): ByteArray {
        val conn = openAuthorizedConnection(
            urlString = "$BASE_URL/files/$fileId?alt=media",
            headers = mapOf("Range" to "bytes=$start-$endInclusive")
        )
        try {
            val code = conn.responseCode
            if (code !in 200..299 && code != 206) {
                throw IOException("Drive range read failed ($code)")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun resumableUpload(
        existingFileId: String?,
        parentId: String,
        name: String,
        mimeType: String,
        totalBytes: Long,
        streamProvider: () -> InputStream,
        onProgress: ((Long) -> Unit)? = null
    ): DriveFileEntity {
        val meta = JSONObject().apply {
            if (existingFileId == null) {
                put("name", name)
                put("parents", JSONArray().put(parentId))
            }
        }
        val initUrl = if (existingFileId == null) {
            "$UPLOAD_BASE_URL/files?uploadType=resumable&fields=id,name,mimeType,size,modifiedTime,md5Checksum,parents"
        } else {
            "$UPLOAD_BASE_URL/files/$existingFileId?uploadType=resumable&fields=id,name,mimeType,size,modifiedTime,md5Checksum,parents"
        }
        val initHeaders = buildMap {
            put("X-Upload-Content-Type", mimeType)
            if (totalBytes >= 0L) {
                put("X-Upload-Content-Length", totalBytes.toString())
            }
        }
        val initConn = openAuthorizedConnection(
            urlString = initUrl,
            method = if (existingFileId == null) "POST" else "PATCH",
            headers = initHeaders,
            bodyBytes = meta.toString().toByteArray(StandardCharsets.UTF_8),
            contentType = JSON_CONTENT_TYPE
        )
        val sessionUri = try {
            val code = initConn.responseCode
            if (code !in 200..299) {
                throw IOException("Upload init failed ($code): ${readConnectionBody(initConn)}")
            }
            initConn.getHeaderField("Location")
                ?: throw IOException("Missing resumable upload Location header")
        } finally {
            initConn.disconnect()
        }

        val putConn = openAuthorizedConnection(
            urlString = sessionUri,
            method = "PUT",
            contentType = mimeType,
            streamWriter = { conn ->
                if (totalBytes >= 0L) {
                    conn.setFixedLengthStreamingMode(totalBytes)
                } else {
                    conn.setChunkedStreamingMode(64 * 1024)
                }
                conn.outputStream.use { out ->
                    streamProvider().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var written = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            written += read
                            onProgress?.invoke(written)
                        }
                    }
                }
            }
        )
        try {
            val code = putConn.responseCode
            val body = readConnectionBody(putConn)
            if (code !in 200..299) {
                throw IOException("Resumable upload failed ($code): $body")
            }
            val entity = parseFileEntity(JSONObject(body), fallbackParent = parentId)
            dao.upsert(entity)
            return entity
        } finally {
            putConn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun createFolder(parentId: String, name: String): DriveFileEntity {
        val meta = JSONObject()
            .put("name", name)
            .put("mimeType", MIME_FOLDER)
            .put("parents", JSONArray().put(parentId))
        val conn = openAuthorizedConnection(
            urlString = "$BASE_URL/files?fields=id,name,mimeType,size,modifiedTime,md5Checksum,parents",
            method = "POST",
            bodyBytes = meta.toString().toByteArray(StandardCharsets.UTF_8),
            contentType = JSON_CONTENT_TYPE
        )
        try {
            val code = conn.responseCode
            val body = readConnectionBody(conn)
            if (code !in 200..299) throw IOException("Create folder failed ($code): $body")
            val entity = parseFileEntity(JSONObject(body), fallbackParent = parentId)
            dao.upsert(entity)
            return entity
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun copyFile(fileId: String, targetParentId: String, newName: String): DriveFileEntity {
        val meta = JSONObject()
            .put("name", newName)
            .put("parents", JSONArray().put(targetParentId))
        val conn = openAuthorizedConnection(
            urlString = "$BASE_URL/files/$fileId/copy?fields=id,name,mimeType,size,modifiedTime,md5Checksum,parents",
            method = "POST",
            bodyBytes = meta.toString().toByteArray(StandardCharsets.UTF_8),
            contentType = JSON_CONTENT_TYPE
        )
        try {
            val code = conn.responseCode
            val body = readConnectionBody(conn)
            if (code !in 200..299) throw IOException("Copy failed ($code): $body")
            val entity = parseFileEntity(JSONObject(body), fallbackParent = targetParentId)
            dao.upsert(entity)
            return entity
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun moveFile(
        fileId: String,
        oldParentId: String,
        newParentId: String,
        newName: String? = null
    ): DriveFileEntity {
        val url = buildString {
            append("$BASE_URL/files/$fileId?fields=id,name,mimeType,size,modifiedTime,md5Checksum,parents")
            if (oldParentId != newParentId) {
                append("&addParents=${URLEncoder.encode(newParentId, "UTF-8")}")
                append("&removeParents=${URLEncoder.encode(oldParentId, "UTF-8")}")
            }
        }
        val meta = JSONObject().apply {
            if (!newName.isNullOrBlank()) put("name", newName)
        }
        val conn = openAuthorizedConnection(
            urlString = url,
            method = "PATCH",
            bodyBytes = meta.toString().toByteArray(StandardCharsets.UTF_8),
            contentType = JSON_CONTENT_TYPE
        )
        try {
            val code = conn.responseCode
            val body = readConnectionBody(conn)
            if (code !in 200..299) throw IOException("Move failed ($code): $body")
            val entity = parseFileEntity(JSONObject(body), fallbackParent = newParentId)
            dao.upsert(entity)
            return entity
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun deleteFile(fileId: String) {
        val conn = openAuthorizedConnection(
            urlString = "$BASE_URL/files/$fileId",
            method = "DELETE"
        )
        try {
            val code = conn.responseCode
            if (code !in 200..299 && code != 404) {
                throw IOException("Delete failed ($code)")
            }
            dao.deleteById(accountUuid, fileId)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseFileEntity(
        obj: JSONObject,
        fallbackParent: String,
        overrideParent: String? = null
    ): DriveFileEntity {
        val parents = obj.optJSONArray("parents")
        val rawParent = if (parents != null && parents.length() > 0) {
            parents.optString(0, fallbackParent)
        } else {
            fallbackParent
        }
        val parentId = overrideParent ?: if (rawParent == realRootId) ROOT_ID else rawParent
        val modifiedStr = obj.optString("modifiedTime", "")
        val modifiedMs = parseRfc3339Millis(modifiedStr)
        return DriveFileEntity(
            accountUuid = accountUuid,
            fileId = obj.getString("id"),
            parentId = parentId,
            name = obj.optString("name", ""),
            mimeType = obj.optString("mimeType", "application/octet-stream"),
            size = obj.optString("size", "0").toLongOrNull() ?: 0L,
            modifiedTime = modifiedMs,
            md5Checksum = obj.optString("md5Checksum", "").takeIf { it.isNotBlank() }
        )
    }

    private fun parseRfc3339Millis(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            fmt.parse(value)?.time ?: 0L
        }.getOrElse {
            runCatching {
                val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                fmt.parse(value)?.time ?: 0L
            }.getOrDefault(0L)
        }
    }

    companion object {
        const val ROOT_ID = "root"
        const val BASE_URL = "https://www.googleapis.com/drive/v3"
        const val UPLOAD_BASE_URL = "https://www.googleapis.com/upload/drive/v3"
        const val MIME_FOLDER = "application/vnd.google-apps.folder"
        const val MIME_GOOGLE_APPS_PREFIX = "application/vnd.google-apps."
        private const val CHANGES_SYNC_INTERVAL_MS = 30_000L
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"

        fun workspaceExportMime(googleMime: String): String = when (googleMime) {
            "application/vnd.google-apps.document" ->
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "application/vnd.google-apps.spreadsheet" ->
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "application/vnd.google-apps.presentation" ->
                "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "application/vnd.google-apps.drawing" -> "image/png"
            else -> "application/pdf"
        }
    }
}
