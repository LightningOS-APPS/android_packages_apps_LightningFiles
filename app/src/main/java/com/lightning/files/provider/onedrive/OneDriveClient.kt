/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.onedrive

import android.content.Context
import com.lightning.files.provider.cloud.core.CloudAccountRecord
import com.lightning.files.provider.cloud.core.CloudAccountStore
import com.lightning.files.provider.cloud.core.CloudCacheDatabase
import com.lightning.files.provider.cloud.core.CloudCredentialVault
import com.lightning.files.provider.cloud.core.CloudFileEntity
import com.lightning.files.provider.cloud.core.CloudHttpClient
import com.lightning.files.provider.cloud.core.CloudHttpResponse
import com.lightning.files.provider.cloud.core.CloudTokenRefresher
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class OneDriveReauthRequiredException(
    val accountUuid: String,
    message: String = "OneDrive sign in required"
) : IOException(message)

class OneDriveClient(
    context: Context,
    private val accountUuid: String,
    private val store: CloudAccountStore = CloudCredentialVault.getInstance(context),
    private val cache: CloudCacheDatabase = CloudCacheDatabase.getInstance(context)
) {
    private val refresher = CloudTokenRefresher(
        accountUuid = accountUuid,
        store = store,
        tokenEndpoint = TOKEN_ENDPOINT,
        includeClientSecret = false
    )

    private fun currentToken(): String {
        val acc: CloudAccountRecord = runBlocking { store.getAccount(accountUuid) }
            ?: throw OneDriveReauthRequiredException(accountUuid, "OneDrive account not found")
        if (acc.reauthRequired || (acc.accessToken.isBlank() && acc.refreshToken.isBlank())) {
            throw OneDriveReauthRequiredException(accountUuid)
        }
        return acc.accessToken
    }

    private fun authorizedExecute(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        contentType: String? = null,
        contentLength: Long = -1L,
        streamWriter: ((java.io.OutputStream) -> Unit)? = null
    ): CloudHttpResponse {
        var token = currentToken()
        var attempt = 0
        while (true) {
            val allHeaders = buildMap {
                putAll(headers)
                put("Authorization", "Bearer $token")
            }
            val resp = CloudHttpClient.execute(
                urlString = url,
                method = method,
                headers = allHeaders,
                bodyBytes = bodyBytes,
                contentType = contentType,
                contentLength = contentLength,
                streamWriter = streamWriter
            )
            if (resp.code == 401 && attempt == 0) {
                val refreshed = refresher.refreshAfterUnauthorized(token)
                    ?: throw OneDriveReauthRequiredException(accountUuid)
                token = refreshed
                attempt++
                continue
            }
            if (resp.code == 401) throw OneDriveReauthRequiredException(accountUuid)
            return resp
        }
    }

    private fun encodeDrivePath(segments: List<String>): String =
        segments.joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }

    fun getStorageQuota(): Pair<Long, Long>? =
        try {
            val resp = authorizedExecute(
                url = "$GRAPH_BASE/me/drive?\$select=quota",
                method = "GET"
            )
            if (!resp.isSuccessful) {
                null
            } else {
                val json = JSONObject(resp.bodyString)
                val quota = json.optJSONObject("quota")
                val used = quota?.optLong("used", 0L) ?: 0L
                val total = quota?.optLong("total", 0L) ?: 0L
                used to total
            }
        } catch (_: Exception) {
            null
        }

    @Throws(IOException::class)
    fun resolveSegments(segments: List<String>): CloudFileEntity? {
        if (segments.isEmpty()) {
            return CloudFileEntity(
                providerKey = PROVIDER_KEY,
                accountUuid = accountUuid,
                itemId = "root",
                parentPath = "",
                name = "",
                isDirectory = true,
                size = 0L,
                modifiedTimeMillis = 0L,
                revisionOrEtag = null
            )
        }
        val parentPath = segments.dropLast(1).joinToString("/")
        val name = segments.last()
        var cached = cache.getItem(PROVIDER_KEY, accountUuid, parentPath, name)
        if (cached == null) {
            listChildren(segments.dropLast(1), forceRefresh = true)
            cached = cache.getItem(PROVIDER_KEY, accountUuid, parentPath, name)
        }
        return cached
    }

    @Throws(IOException::class)
    fun listChildren(dirSegments: List<String>, forceRefresh: Boolean = false): List<CloudFileEntity> {
        val parentPath = dirSegments.joinToString("/")
        if (!forceRefresh) {
            val cached = cache.listChildren(PROVIDER_KEY, accountUuid, parentPath)
            if (cached.isNotEmpty()) return cached
        }
        var nextUrl: String? = if (dirSegments.isEmpty()) {
            "$GRAPH_BASE/me/drive/root/children"
        } else {
            "$GRAPH_BASE/me/drive/root:/${encodeDrivePath(dirSegments)}:/children"
        }
        val collected = mutableListOf<CloudFileEntity>()
        while (nextUrl != null) {
            val resp = authorizedExecute(nextUrl, "GET")
            if (!resp.isSuccessful) {
                throw IOException("OneDrive list failed (${resp.code}): ${resp.bodyString}")
            }
            val json = JSONObject(resp.bodyString)
            val arr = json.optJSONArray("value") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                collected += parseDriveItem(obj, parentPath)
            }
            nextUrl = json.optString("@odata.nextLink", "").takeIf { it.isNotBlank() }
        }
        cache.replaceChildren(PROVIDER_KEY, accountUuid, parentPath, collected)
        return collected
    }

    private fun fetchPreAuthDownloadUrl(itemId: String): String {
        val resp = authorizedExecute("$GRAPH_BASE/me/drive/items/$itemId", "GET")
        if (!resp.isSuccessful) {
            throw IOException("OneDrive metadata failed (${resp.code}): ${resp.bodyString}")
        }
        return JSONObject(resp.bodyString).optString("@microsoft.graph.downloadUrl", "")
            .takeIf { it.isNotBlank() }
            ?: throw IOException("Missing @microsoft.graph.downloadUrl")
    }

    @Throws(IOException::class)
    fun openInputStream(itemId: String): InputStream {
        val downloadUrl = fetchPreAuthDownloadUrl(itemId)
        // Must NOT send Authorization header to pre-authenticated downloadUrl
        return CloudHttpClient.openStream(downloadUrl, "GET", emptyMap()).second
    }

    @Throws(IOException::class)
    fun downloadRange(itemId: String, start: Long, endInclusive: Long): ByteArray {
        val downloadUrl = fetchPreAuthDownloadUrl(itemId)
        val resp = CloudHttpClient.execute(
            urlString = downloadUrl,
            method = "GET",
            headers = mapOf("Range" to "bytes=$start-$endInclusive")
        )
        if (!resp.isSuccessful && resp.code != 206) {
            throw IOException("OneDrive range read failed (${resp.code})")
        }
        return resp.bodyBytes
    }

    @Throws(IOException::class)
    fun uploadFile(segments: List<String>, tempFile: File, totalBytes: Long) {
        val encodedPath = encodeDrivePath(segments)
        val resultObj = if (totalBytes < SESSION_THRESHOLD_BYTES) {
            val resp = authorizedExecute(
                url = "$GRAPH_BASE/me/drive/root:/$encodedPath:/content",
                method = "PUT",
                contentType = "application/octet-stream",
                contentLength = totalBytes,
                streamWriter = { out -> tempFile.inputStream().use { it.copyTo(out) } }
            )
            if (!resp.isSuccessful) {
                throw IOException("OneDrive upload failed (${resp.code}): ${resp.bodyString}")
            }
            JSONObject(resp.bodyString)
        } else {
            uploadViaSession(encodedPath, tempFile, totalBytes)
        }
        cache.upsert(parseDriveItem(resultObj, segments.dropLast(1).joinToString("/")))
    }

    private fun uploadViaSession(encodedPath: String, file: File, totalBytes: Long): JSONObject {
        val initBody = JSONObject().put(
            "item",
            JSONObject().put("@microsoft.graph.conflictBehavior", "replace")
        ).toString().toByteArray(StandardCharsets.UTF_8)
        val initResp = authorizedExecute(
            url = "$GRAPH_BASE/me/drive/root:/$encodedPath:/createUploadSession",
            method = "POST",
            bodyBytes = initBody,
            contentType = JSON_CONTENT_TYPE
        )
        if (!initResp.isSuccessful) {
            throw IOException("OneDrive upload session failed (${initResp.code}): ${initResp.bodyString}")
        }
        val uploadUrl = JSONObject(initResp.bodyString).getString("uploadUrl")
        RandomAccessFile(file, "r").use { raf ->
            var offset = 0L
            while (offset < totalBytes) {
                val chunkLen = minOf(SESSION_CHUNK_BYTES, totalBytes - offset)
                val chunkBytes = ByteArray(chunkLen.toInt())
                raf.seek(offset)
                raf.readFully(chunkBytes)
                val endInclusive = offset + chunkLen - 1L
                // Must NOT send Authorization header to createUploadSession uploadUrl
                val putResp = CloudHttpClient.execute(
                    urlString = uploadUrl,
                    method = "PUT",
                    headers = mapOf("Content-Range" to "bytes $offset-$endInclusive/$totalBytes"),
                    bodyBytes = chunkBytes,
                    contentType = "application/octet-stream"
                )
                if (!putResp.isSuccessful && putResp.code != 202) {
                    throw IOException("OneDrive chunk upload failed (${putResp.code}): ${putResp.bodyString}")
                }
                if (offset + chunkLen >= totalBytes) {
                    return JSONObject(putResp.bodyString)
                }
                offset += chunkLen
            }
        }
        throw IOException("OneDrive upload session ended without item response")
    }

    @Throws(IOException::class)
    fun createFolder(parentSegments: List<String>, name: String) {
        val parentId = resolveSegments(parentSegments)?.itemId ?: "root"
        val body = JSONObject()
            .put("name", name)
            .put("folder", JSONObject())
            .put("@microsoft.graph.conflictBehavior", "fail")
            .toString().toByteArray(StandardCharsets.UTF_8)
        val resp = authorizedExecute(
            url = "$GRAPH_BASE/me/drive/items/$parentId/children",
            method = "POST",
            bodyBytes = body,
            contentType = JSON_CONTENT_TYPE
        )
        if (!resp.isSuccessful) {
            throw IOException("OneDrive create folder failed (${resp.code}): ${resp.bodyString}")
        }
        cache.upsert(parseDriveItem(JSONObject(resp.bodyString), parentSegments.joinToString("/")))
    }

    @Throws(IOException::class)
    fun copyItem(
        itemId: String,
        targetParentSegments: List<String>,
        newName: String
    ) {
        val targetParentId = resolveSegments(targetParentSegments)?.itemId ?: "root"
        val body = JSONObject()
            .put("parentReference", JSONObject().put("id", targetParentId))
            .put("name", newName)
            .toString().toByteArray(StandardCharsets.UTF_8)
        val resp = authorizedExecute(
            url = "$GRAPH_BASE/me/drive/items/$itemId/copy",
            method = "POST",
            bodyBytes = body,
            contentType = JSON_CONTENT_TYPE
        )
        if (!resp.isSuccessful && resp.code != 202) {
            throw IOException("OneDrive copy failed (${resp.code}): ${resp.bodyString}")
        }
        val monitorUrl = resp.header("Location") ?: return
        for (attempt in 0 until 20) {
            val poll = CloudHttpClient.execute(monitorUrl, "GET")
            if (poll.isSuccessful) {
                val status = JSONObject(poll.bodyString).optString("status", "")
                if (status == "completed") return
                if (status == "failed") throw IOException("OneDrive server-side copy failed")
            }
            Thread.sleep(400L)
        }
    }

    @Throws(IOException::class)
    fun moveItem(
        itemId: String,
        sourceSegments: List<String>,
        targetParentSegments: List<String>,
        newName: String
    ) {
        val targetParentId = resolveSegments(targetParentSegments)?.itemId ?: "root"
        val body = JSONObject()
            .put("parentReference", JSONObject().put("id", targetParentId))
            .put("name", newName)
            .toString().toByteArray(StandardCharsets.UTF_8)
        val resp = authorizedExecute(
            url = "$GRAPH_BASE/me/drive/items/$itemId",
            method = "PATCH",
            bodyBytes = body,
            contentType = JSON_CONTENT_TYPE
        )
        if (!resp.isSuccessful) {
            throw IOException("OneDrive move failed (${resp.code}): ${resp.bodyString}")
        }
        cache.deleteItem(
            PROVIDER_KEY,
            accountUuid,
            sourceSegments.dropLast(1).joinToString("/"),
            sourceSegments.last()
        )
        cache.upsert(parseDriveItem(JSONObject(resp.bodyString), targetParentSegments.joinToString("/")))
    }

    @Throws(IOException::class)
    fun deleteItem(itemId: String, segments: List<String>) {
        val resp = authorizedExecute("$GRAPH_BASE/me/drive/items/$itemId", "DELETE")
        if (!resp.isSuccessful && resp.code != 404) {
            throw IOException("OneDrive delete failed (${resp.code})")
        }
        cache.deleteItem(
            PROVIDER_KEY,
            accountUuid,
            segments.dropLast(1).joinToString("/"),
            segments.last()
        )
    }

    private fun parseDriveItem(obj: JSONObject, parentPath: String): CloudFileEntity = CloudFileEntity(
        providerKey = PROVIDER_KEY,
        accountUuid = accountUuid,
        itemId = obj.getString("id"),
        parentPath = parentPath,
        name = obj.getString("name"),
        isDirectory = obj.has("folder"),
        size = obj.optLong("size", 0L),
        modifiedTimeMillis = parseIsoDate(obj.optString("lastModifiedDateTime", "")),
        revisionOrEtag = obj.optString("eTag", "").takeIf { it.isNotBlank() }
    )

    private fun parseIsoDate(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(value)?.time ?: 0L
        }.getOrElse {
            runCatching {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(value)?.time ?: 0L
            }.getOrDefault(0L)
        }
    }

    companion object {
        const val PROVIDER_KEY = "onedrive"
        const val AUTH_ENDPOINT = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
        const val TOKEN_ENDPOINT = "https://login.microsoftonline.com/common/oauth2/v2.0/token"
        const val SCOPES = "Files.ReadWrite.All offline_access User.Read"
        private const val GRAPH_BASE = "https://graph.microsoft.com/v1.0"
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        private const val SESSION_THRESHOLD_BYTES = 4L * 1024L * 1024L
        private const val SESSION_CHUNK_BYTES = 3_276_800L // 10 * 320 KiB (Graph requirement)

        fun fetchUserProfile(accessToken: String): Pair<String, String> {
            val resp = CloudHttpClient.execute(
                urlString = "$GRAPH_BASE/me",
                method = "GET",
                headers = mapOf("Authorization" to "Bearer $accessToken")
            )
            if (!resp.isSuccessful) return "OneDrive" to "OneDrive"
            val json = JSONObject(resp.bodyString)
            val email = json.optString("userPrincipalName", "")
                .ifBlank { json.optString("mail", "OneDrive") }
            val name = json.optString("displayName", "").ifBlank { email }
            return email to name
        }
    }
}
