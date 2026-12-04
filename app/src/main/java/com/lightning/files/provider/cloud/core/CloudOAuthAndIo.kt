/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.cloud.core

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Parcelable
import androidx.browser.customtabs.CustomTabsIntent
import com.lightning.files.provider.common.AbstractBasicFileAttributes
import com.lightning.files.provider.common.BasicFileType
import com.lightning.files.provider.common.FileTimeParceler
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.attribute.FileTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

object CloudPkceHelper {
    private val secureRandom = SecureRandom()

    fun generateCodeVerifier(): String {
        val bytes = ByteArray(64)
        secureRandom.nextBytes(bytes)
        return base64UrlEncode(bytes)
    }

    fun deriveCodeChallengeS256(codeVerifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII))
        return base64UrlEncode(digest)
    }

    fun generateState(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        return base64UrlEncode(bytes)
    }

    internal fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

data class CloudLoopbackSession(
    val code: String,
    val codeVerifier: String,
    val redirectUri: String
)

data class CloudOAuthTokenResult(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long
)

object CloudLoopbackOAuthHelper {
    private const val TIMEOUT_MS = 120_000L

    fun launchBrowser(context: Context, url: String) {
        val uri = Uri.parse(url)
        try {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
                .launchUrl(context, uri)
        } catch (_: Exception) {
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun parseCallbackRequestLine(requestLine: String, expectedState: String): String {
        val target = requestLine.split(" ").getOrNull(1).orEmpty()
        val query = target.substringAfter('?', "")
        val params = mutableMapOf<String, String>()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val key = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                    val value = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                    params[key] = value
                }
            }
        }
        val state = params["state"]
        val stateMatches = state != null && MessageDigest.isEqual(
            state.toByteArray(StandardCharsets.UTF_8),
            expectedState.toByteArray(StandardCharsets.UTF_8)
        )
        if (!stateMatches) {
            throw SecurityException("OAuth state mismatch")
        }
        val error = params["error"]
        if (!error.isNullOrBlank()) {
            throw IOException("Sign-in failed: $error")
        }
        return params["code"]?.takeIf { it.isNotBlank() }
            ?: throw IOException("Missing authorization code in callback")
    }

    suspend fun awaitLoopbackCallback(
        context: Context,
        preferredPort: Int = 0,
        authUrlBuilder: (redirectUri: String, codeChallenge: String, state: String) -> String
    ): CloudLoopbackSession = withContext(Dispatchers.IO) {
        val codeVerifier = CloudPkceHelper.generateCodeVerifier()
        val codeChallenge = CloudPkceHelper.deriveCodeChallengeS256(codeVerifier)
        val expectedState = CloudPkceHelper.generateState()

        val loopAddr = InetAddress.getByName("127.0.0.1")
        val serverSocket = if (preferredPort > 0) {
            runCatching { ServerSocket(preferredPort, 1, loopAddr) }
                .getOrElse { ServerSocket(0, 1, loopAddr) }
        } else {
            ServerSocket(0, 1, loopAddr)
        }
        try {
            val port = serverSocket.localPort
            val redirectUri = "http://127.0.0.1:$port"
            val authUrl = authUrlBuilder(redirectUri, codeChallenge, expectedState)
            withContext(Dispatchers.Main) {
                launchBrowser(context, authUrl)
            }

            val code = withTimeout(TIMEOUT_MS) {
                serverSocket.soTimeout = TIMEOUT_MS.toInt()
                while (true) {
                    serverSocket.accept().use { client ->
                        val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                        val requestLine = reader.readLine().orEmpty()
                        while (true) {
                            val headerLine = reader.readLine()
                            if (headerLine.isNullOrEmpty()) break
                        }
                        if (requestLine.startsWith("GET /favicon.ico")) {
                            writeHtmlResponse(client, 404, "Not Found")
                            continue
                        }
                        val parsedCode = try {
                            parseCallbackRequestLine(requestLine, expectedState)
                        } catch (e: Exception) {
                            writeHtmlResponse(
                                client,
                                400,
                                "<html><body style='font-family:sans-serif;text-align:center;padding:40px;'>" +
                                    "<h3>Authentication failed</h3>" +
                                    "<p>You can close this tab and return to Lightning Files.</p>" +
                                    "</body></html>"
                            )
                            throw e
                        }
                        writeHtmlResponse(
                            client,
                            200,
                            "<html><body style='font-family:sans-serif;text-align:center;padding:40px;'>" +
                                "<h2>Signed in</h2>" +
                                "<p>You can close this tab and return to Lightning Files.</p>" +
                                "<script>setTimeout(function(){window.close();},300);</script>" +
                                "</body></html>"
                        )
                        return@withTimeout parsedCode
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("Unreachable")
            }
            CloudLoopbackSession(code = code, codeVerifier = codeVerifier, redirectUri = redirectUri)
        } finally {
            runCatching { serverSocket.close() }
        }
    }

    suspend fun exchangeCodeForTokens(
        tokenEndpoint: String,
        clientId: String,
        clientSecret: String? = null,
        session: CloudLoopbackSession
    ): CloudOAuthTokenResult = withContext(Dispatchers.IO) {
        val params = buildList {
            add("client_id" to clientId)
            if (!clientSecret.isNullOrBlank()) {
                add("client_secret" to clientSecret)
            }
            add("code" to session.code)
            add("code_verifier" to session.codeVerifier)
            add("redirect_uri" to session.redirectUri)
            add("grant_type" to "authorization_code")
        }
        val body = params.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }.toByteArray(StandardCharsets.UTF_8)
        val resp = CloudHttpClient.execute(
            urlString = tokenEndpoint,
            method = "POST",
            bodyBytes = body,
            contentType = "application/x-www-form-urlencoded"
        )
        if (!resp.isSuccessful) {
            throw IOException("Token exchange failed (${resp.code}): ${resp.bodyString}")
        }
        val json = JSONObject(resp.bodyString)
        val accessToken = json.getString("access_token")
        val refreshToken = json.optString("refresh_token", "")
        val expiresIn = json.optLong("expires_in", 3600L)
        CloudOAuthTokenResult(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000L
        )
    }

    private fun writeHtmlResponse(socket: java.net.Socket, statusCode: Int, htmlBody: String) {
        val bodyBytes = htmlBody.toByteArray(StandardCharsets.UTF_8)
        val statusText = if (statusCode == 200) "OK" else "Bad Request"
        val headers = "HTTP/1.1 $statusCode $statusText\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(headers.toByteArray(StandardCharsets.US_ASCII))
            write(bodyBytes)
            flush()
        }
    }
}

data class CloudFileEntity(
    val providerKey: String,
    val accountUuid: String,
    val itemId: String,
    val parentPath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedTimeMillis: Long,
    val revisionOrEtag: String?
)

class CloudCacheDatabase private constructor(
    context: Context
) : SQLiteOpenHelper(context, "cloud_cache.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cloud_files (
                providerKey TEXT NOT NULL,
                accountUuid TEXT NOT NULL,
                itemId TEXT NOT NULL,
                parentPath TEXT NOT NULL,
                name TEXT NOT NULL,
                isDirectory INTEGER NOT NULL,
                size INTEGER NOT NULL,
                modifiedTimeMillis INTEGER NOT NULL,
                revisionOrEtag TEXT,
                PRIMARY KEY (providerKey, accountUuid, parentPath, name)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_cloud_parent ON cloud_files(providerKey, accountUuid, parentPath)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS cloud_files")
        onCreate(db)
    }

    fun getItem(
        providerKey: String,
        accountUuid: String,
        parentPath: String,
        name: String
    ): CloudFileEntity? {
        readableDatabase.rawQuery(
            "SELECT * FROM cloud_files WHERE providerKey = ? AND accountUuid = ? AND parentPath = ? AND name = ? LIMIT 1",
            arrayOf(providerKey, accountUuid, parentPath, name)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toEntity() else null
        }
    }

    fun listChildren(
        providerKey: String,
        accountUuid: String,
        parentPath: String
    ): List<CloudFileEntity> {
        val list = mutableListOf<CloudFileEntity>()
        readableDatabase.rawQuery(
            "SELECT * FROM cloud_files WHERE providerKey = ? AND accountUuid = ? AND parentPath = ?",
            arrayOf(providerKey, accountUuid, parentPath)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list += cursor.toEntity()
            }
        }
        return list
    }

    fun replaceChildren(
        providerKey: String,
        accountUuid: String,
        parentPath: String,
        entities: List<CloudFileEntity>
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "cloud_files",
                "providerKey = ? AND accountUuid = ? AND parentPath = ?",
                arrayOf(providerKey, accountUuid, parentPath)
            )
            for (entity in entities) {
                db.insertWithOnConflict(
                    "cloud_files", null, entity.toValues(), SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsert(entity: CloudFileEntity) {
        writableDatabase.insertWithOnConflict(
            "cloud_files", null, entity.toValues(), SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun deleteItem(providerKey: String, accountUuid: String, parentPath: String, name: String) {
        writableDatabase.delete(
            "cloud_files",
            "providerKey = ? AND accountUuid = ? AND parentPath = ? AND name = ?",
            arrayOf(providerKey, accountUuid, parentPath, name)
        )
    }

    fun deleteAccount(providerKey: String, accountUuid: String) {
        writableDatabase.delete(
            "cloud_files",
            "providerKey = ? AND accountUuid = ?",
            arrayOf(providerKey, accountUuid)
        )
    }

    private fun CloudFileEntity.toValues() = ContentValues().apply {
        put("providerKey", providerKey)
        put("accountUuid", accountUuid)
        put("itemId", itemId)
        put("parentPath", parentPath)
        put("name", name)
        put("isDirectory", if (isDirectory) 1 else 0)
        put("size", size)
        put("modifiedTimeMillis", modifiedTimeMillis)
        put("revisionOrEtag", revisionOrEtag)
    }

    private fun Cursor.toEntity(): CloudFileEntity = CloudFileEntity(
        providerKey = getString(getColumnIndexOrThrow("providerKey")),
        accountUuid = getString(getColumnIndexOrThrow("accountUuid")),
        itemId = getString(getColumnIndexOrThrow("itemId")),
        parentPath = getString(getColumnIndexOrThrow("parentPath")),
        name = getString(getColumnIndexOrThrow("name")),
        isDirectory = getInt(getColumnIndexOrThrow("isDirectory")) != 0,
        size = getLong(getColumnIndexOrThrow("size")),
        modifiedTimeMillis = getLong(getColumnIndexOrThrow("modifiedTimeMillis")),
        revisionOrEtag = getString(getColumnIndexOrThrow("revisionOrEtag"))
    )

    companion object {
        @Volatile
        private var instance: CloudCacheDatabase? = null

        fun getInstance(context: Context): CloudCacheDatabase {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: CloudCacheDatabase(context.applicationContext).also { instance = it }
            }
        }
    }
}

@Parcelize
data class CloudFileAttributes(
    override val lastModifiedTime: @WriteWith<FileTimeParceler> FileTime,
    override val lastAccessTime: @WriteWith<FileTimeParceler> FileTime,
    override val creationTime: @WriteWith<FileTimeParceler> FileTime,
    override val type: BasicFileType,
    override val size: Long,
    override val fileKey: Parcelable
) : AbstractBasicFileAttributes() {
    companion object {
        fun from(entity: CloudFileEntity, fileKey: Parcelable): CloudFileAttributes {
            val instant = if (entity.modifiedTimeMillis > 0L) {
                Instant.ofEpochMilli(entity.modifiedTimeMillis)
            } else {
                Instant.EPOCH
            }
            val fileTime = FileTime.from(instant)
            val type = if (entity.isDirectory) {
                BasicFileType.DIRECTORY
            } else {
                BasicFileType.REGULAR_FILE
            }
            return CloudFileAttributes(
                lastModifiedTime = fileTime,
                lastAccessTime = fileTime,
                creationTime = fileTime,
                type = type,
                size = entity.size,
                fileKey = fileKey
            )
        }
    }
}

class CloudRangeSeekableByteChannel(
    private val totalSize: Long,
    private val rangeReader: (start: Long, endInclusive: Long) -> ByteArray
) : SeekableByteChannel {
    private var position = 0L
    private var open = true

    override fun isOpen(): Boolean = open

    override fun close() {
        open = false
    }

    override fun position(): Long = position

    override fun position(newPosition: Long): SeekableByteChannel {
        if (!open) throw ClosedChannelException()
        require(newPosition >= 0L)
        position = newPosition
        return this
    }

    override fun size(): Long = totalSize

    @Throws(IOException::class)
    override fun read(dst: ByteBuffer): Int {
        if (!open) throw ClosedChannelException()
        val remaining = dst.remaining()
        if (remaining == 0) return 0
        if (position >= totalSize) return -1
        val endInclusive = minOf(position + remaining - 1L, totalSize - 1L)
        val bytes = rangeReader(position, endInclusive)
        if (bytes.isEmpty()) return -1
        val toCopy = minOf(bytes.size, remaining)
        dst.put(bytes, 0, toCopy)
        position += toCopy
        return toCopy
    }

    override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException("Read-only")

    override fun truncate(size: Long): SeekableByteChannel =
        throw UnsupportedOperationException("Read-only")
}

class CloudWriteSeekableByteChannel(
    context: Context,
    private val uploader: (tempFile: File, size: Long) -> Unit,
    private val onCompleted: (() -> Unit)? = null
) : SeekableByteChannel {
    private val tempFile = File.createTempFile("cloud_write_", ".tmp", context.cacheDir)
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
            uploader(tempFile, tempFile.length())
            onCompleted?.invoke()
        } catch (e: Exception) {
            throw e as? IOException ?: IOException("Cloud upload failed", e)
        } finally {
            runCatching { tempFile.delete() }
        }
    }
}
