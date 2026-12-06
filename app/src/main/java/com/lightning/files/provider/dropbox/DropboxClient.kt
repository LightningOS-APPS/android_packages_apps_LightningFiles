/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.dropbox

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
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class DropboxReauthRequiredException(
    val accountUuid: String,
    message: String = "Dropbox sign in required"
) : IOException(message)

class DropboxClient(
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
            ?: throw DropboxReauthRequiredException(accountUuid, "Dropbox account not found")
        if (acc.reauthRequired || (acc.accessToken.isBlank() && acc.refreshToken.isBlank())) {
            throw DropboxReauthRequiredException(accountUuid)
        }
        return acc.accessToken
    }

    private fun authorizedExecute(
        url: String,
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        contentType: String? = JSON_CONTENT_TYPE,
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
                method = "POST",
                headers = allHeaders,
                bodyBytes = bodyBytes,
                contentType = contentType,
                contentLength = contentLength,
                streamWriter = streamWriter
            )
            if (resp.code == 401 && attempt == 0) {
                val refreshed = refresher.refreshAfterUnauthorized(token)
                    ?: throw DropboxReauthRequiredException(accountUuid)
                token = refreshed
                attempt++
                continue
            }
            if (resp.code == 401) throw DropboxReauthRequiredException(accountUuid)
            return resp
        }
    }

    private fun rpcCall(endpoint: String, payload: JSONObject): JSONObject {
        val resp = authorizedExecute(
            url = "$API_BASE$endpoint",
            bodyBytes = payload.toString().toByteArray(StandardCharsets.UTF_8),
            contentType = JSON_CONTENT_TYPE
        )
        if (!resp.isSuccessful) {
            throw IOException("Dropbox API error (${resp.code}): ${resp.bodyString}")
        }
        return JSONObject(resp.bodyString)
    }

    fun getStorageQuota(): Pair<Long, Long>? =
        try {
            val resp = authorizedExecute(
                url = "$API_BASE/users/get_space_usage",
                bodyBytes = null,
                contentType = null
            )
            if (!resp.isSuccessful) {
                null
            } else {
                val json = JSONObject(resp.bodyString)
                val used = json.optLong("used", 0L)
                val total = json.optJSONObject("allocation")?.optLong("allocated", 0L) ?: 0L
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
                itemId = "",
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
        val dbxPath = if (parentPath.isEmpty()) "" else "/$parentPath"
        val collected = mutableListOf<CloudFileEntity>()
        var json = rpcCall("/files/list_folder", JSONObject().put("path", dbxPath))
        while (true) {
            val entries = json.optJSONArray("entries") ?: JSONArray()
            for (i in 0 until entries.length()) {
                val obj = entries.optJSONObject(i) ?: continue
                val tag = obj.optString(".tag", "")
                if (tag != "file" && tag != "folder") continue
                collected += CloudFileEntity(
                    providerKey = PROVIDER_KEY,
                    accountUuid = accountUuid,
                    itemId = obj.optString("id", obj.optString("path_lower", "")),
                    parentPath = parentPath,
                    name = obj.getString("name"),
                    isDirectory = tag == "folder",
                    size = obj.optLong("size", 0L),
                    modifiedTimeMillis = parseIsoDate(obj.optString("server_modified", "")),
                    revisionOrEtag = obj.optString("rev", "").takeIf { it.isNotBlank() }
                )
            }
            if (!json.optBoolean("has_more", false)) break
            val cursor = json.getString("cursor")
            json = rpcCall("/files/list_folder/continue", JSONObject().put("cursor", cursor))
        }
        cache.replaceChildren(PROVIDER_KEY, accountUuid, parentPath, collected)
        return collected
    }

    @Throws(IOException::class)
    fun openInputStream(segments: List<String>): InputStream {
        val dbxPath = "/${segments.joinToString("/")}"
        val apiArg = escapeNonAsciiForHeader(JSONObject().put("path", dbxPath).toString())
        val token = currentToken()
        return try {
            CloudHttpClient.openStream(
                urlString = "$CONTENT_BASE/files/download",
                method = "POST",
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "Dropbox-API-Arg" to apiArg
                )
            ).second
        } catch (e: IOException) {
            if (e.message?.contains("HTTP 401") == true) {
                val refreshed = refresher.refreshAfterUnauthorized(token)
                    ?: throw DropboxReauthRequiredException(accountUuid)
                CloudHttpClient.openStream(
                    urlString = "$CONTENT_BASE/files/download",
                    method = "POST",
                    headers = mapOf(
                        "Authorization" to "Bearer $refreshed",
                        "Dropbox-API-Arg" to apiArg
                    )
                ).second
            } else {
                throw e
            }
        }
    }

    @Throws(IOException::class)
    fun downloadRange(segments: List<String>, start: Long, endInclusive: Long): ByteArray {
        val dbxPath = "/${segments.joinToString("/")}"
        val apiArg = escapeNonAsciiForHeader(JSONObject().put("path", dbxPath).toString())
        val resp = authorizedExecute(
            url = "$CONTENT_BASE/files/download",
            headers = mapOf(
                "Dropbox-API-Arg" to apiArg,
                "Range" to "bytes=$start-$endInclusive"
            ),
            contentType = null
        )
        if (!resp.isSuccessful && resp.code != 206) {
            throw IOException("Dropbox range download failed (${resp.code})")
        }
        return resp.bodyBytes
    }

    @Throws(IOException::class)
    fun uploadFile(
        segments: List<String>,
        tempFile: File,
        totalBytes: Long,
        expectedRev: String?
    ) {
        val dbxPath = "/${segments.joinToString("/")}"
        val mode = if (!expectedRev.isNullOrBlank()) {
            JSONObject().put(".tag", "update").put("update", expectedRev)
        } else {
            JSONObject().put(".tag", "overwrite")
        }
        val resultObj = if (totalBytes < SESSION_THRESHOLD_BYTES) {
            val commitArg = escapeNonAsciiForHeader(
                JSONObject()
                    .put("path", dbxPath)
                    .put("mode", mode)
                    .put("autorename", false)
                    .toString()
            )
            val resp = authorizedExecute(
                url = "$CONTENT_BASE/files/upload",
                headers = mapOf("Dropbox-API-Arg" to commitArg),
                contentType = "application/octet-stream",
                contentLength = totalBytes,
                streamWriter = { out -> tempFile.inputStream().use { it.copyTo(out) } }
            )
            if (!resp.isSuccessful) {
                throw IOException("Dropbox upload failed (${resp.code}): ${resp.bodyString}")
            }
            JSONObject(resp.bodyString)
        } else {
            uploadViaSession(dbxPath, mode, tempFile, totalBytes)
        }
        cache.upsert(
            CloudFileEntity(
                providerKey = PROVIDER_KEY,
                accountUuid = accountUuid,
                itemId = resultObj.optString("id", dbxPath),
                parentPath = segments.dropLast(1).joinToString("/"),
                name = segments.last(),
                isDirectory = false,
                size = resultObj.optLong("size", totalBytes),
                modifiedTimeMillis = parseIsoDate(resultObj.optString("server_modified", "")),
                revisionOrEtag = resultObj.optString("rev", "").takeIf { it.isNotBlank() }
            )
        )
    }

    private fun uploadViaSession(
        dbxPath: String,
        mode: JSONObject,
        file: File,
        totalBytes: Long
    ): JSONObject {
        val startArg = escapeNonAsciiForHeader(JSONObject().put("close", false).toString())
        val startResp = authorizedExecute(
            url = "$CONTENT_BASE/files/upload_session/start",
            headers = mapOf("Dropbox-API-Arg" to startArg),
            bodyBytes = ByteArray(0),
            contentType = "application/octet-stream"
        )
        if (!startResp.isSuccessful) {
            throw IOException("Dropbox session start failed (${startResp.code}): ${startResp.bodyString}")
        }
        val sessionId = JSONObject(startResp.bodyString).getString("session_id")
        RandomAccessFile(file, "r").use { raf ->
            var offset = 0L
            while (offset < totalBytes) {
                val chunkLen = minOf(SESSION_CHUNK_BYTES, totalBytes - offset)
                val chunkBytes = ByteArray(chunkLen.toInt())
                raf.seek(offset)
                raf.readFully(chunkBytes)
                val isLast = offset + chunkLen >= totalBytes
                if (!isLast) {
                    val appendArg = escapeNonAsciiForHeader(
                        JSONObject()
                            .put("cursor", JSONObject().put("session_id", sessionId).put("offset", offset))
                            .put("close", false)
                            .toString()
                    )
                    val appResp = authorizedExecute(
                        url = "$CONTENT_BASE/files/upload_session/append_v2",
                        headers = mapOf("Dropbox-API-Arg" to appendArg),
                        bodyBytes = chunkBytes,
                        contentType = "application/octet-stream"
                    )
                    if (!appResp.isSuccessful) {
                        throw IOException("Dropbox session append failed (${appResp.code}): ${appResp.bodyString}")
                    }
                } else {
                    val finishArg = escapeNonAsciiForHeader(
                        JSONObject()
                            .put("cursor", JSONObject().put("session_id", sessionId).put("offset", offset))
                            .put(
                                "commit",
                                JSONObject()
                                    .put("path", dbxPath)
                                    .put("mode", mode)
                                    .put("autorename", false)
                            )
                            .toString()
                    )
                    val finResp = authorizedExecute(
                        url = "$CONTENT_BASE/files/upload_session/finish",
                        headers = mapOf("Dropbox-API-Arg" to finishArg),
                        bodyBytes = chunkBytes,
                        contentType = "application/octet-stream"
                    )
                    if (!finResp.isSuccessful) {
                        throw IOException("Dropbox session finish failed (${finResp.code}): ${finResp.bodyString}")
                    }
                    return JSONObject(finResp.bodyString)
                }
                offset += chunkLen
            }
        }
        throw IOException("Dropbox upload session ended unexpectedly")
    }

    @Throws(IOException::class)
    fun createFolder(segments: List<String>) {
        val dbxPath = "/${segments.joinToString("/")}"
        val res = rpcCall("/files/create_folder_v2", JSONObject().put("path", dbxPath))
        val meta = res.optJSONObject("metadata")
        cache.upsert(
            CloudFileEntity(
                providerKey = PROVIDER_KEY,
                accountUuid = accountUuid,
                itemId = meta?.optString("id", dbxPath) ?: dbxPath,
                parentPath = segments.dropLast(1).joinToString("/"),
                name = segments.last(),
                isDirectory = true,
                size = 0L,
                modifiedTimeMillis = System.currentTimeMillis(),
                revisionOrEtag = null
            )
        )
    }

    @Throws(IOException::class)
    fun copy(sourceSegments: List<String>, targetSegments: List<String>) {
        rpcCall(
            "/files/copy_v2",
            JSONObject()
                .put("from_path", "/${sourceSegments.joinToString("/")}")
                .put("to_path", "/${targetSegments.joinToString("/")}")
        )
    }

    @Throws(IOException::class)
    fun move(sourceSegments: List<String>, targetSegments: List<String>) {
        rpcCall(
            "/files/move_v2",
            JSONObject()
                .put("from_path", "/${sourceSegments.joinToString("/")}")
                .put("to_path", "/${targetSegments.joinToString("/")}")
        )
        cache.deleteItem(
            PROVIDER_KEY,
            accountUuid,
            sourceSegments.dropLast(1).joinToString("/"),
            sourceSegments.last()
        )
    }

    @Throws(IOException::class)
    fun delete(segments: List<String>) {
        rpcCall("/files/delete_v2", JSONObject().put("path", "/${segments.joinToString("/")}"))
        cache.deleteItem(
            PROVIDER_KEY,
            accountUuid,
            segments.dropLast(1).joinToString("/"),
            segments.last()
        )
    }

    private fun parseIsoDate(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(value)?.time ?: 0L
        }.getOrDefault(0L)
    }

    companion object {
        const val PROVIDER_KEY = "dropbox"
        const val AUTH_ENDPOINT = "https://www.dropbox.com/oauth2/authorize"
        const val TOKEN_ENDPOINT = "https://api.dropboxapi.com/oauth2/token"
        private const val API_BASE = "https://api.dropboxapi.com/2"
        private const val CONTENT_BASE = "https://content.dropboxapi.com/2"
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        private const val SESSION_THRESHOLD_BYTES = 8L * 1024L * 1024L
        private const val SESSION_CHUNK_BYTES = 4L * 1024L * 1024L

        /**
         * Dropbox passes JSON in the Dropbox-API-Arg HTTP header; HttpURLConnection rejects
         * non-ASCII characters in headers, so escape them as \uXXXX.
         */
        fun escapeNonAsciiForHeader(json: String): String {
            val sb = StringBuilder(json.length)
            for (ch in json) {
                if (ch.code > 0x7F) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        fun fetchAccountEmail(accessToken: String): Pair<String, String> {
            val resp = CloudHttpClient.execute(
                urlString = "$API_BASE/users/get_current_account",
                method = "POST",
                headers = mapOf("Authorization" to "Bearer $accessToken"),
                bodyBytes = null
            )
            if (!resp.isSuccessful) return "Dropbox" to "Dropbox"
            val json = JSONObject(resp.bodyString)
            val email = json.optString("email", "").ifBlank { "Dropbox" }
            val name = json.optJSONObject("name")?.optString("display_name", "").orEmpty().ifBlank { email }
            return email to name
        }
    }
}
