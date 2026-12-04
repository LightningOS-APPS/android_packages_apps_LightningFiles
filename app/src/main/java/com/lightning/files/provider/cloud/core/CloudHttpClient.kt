/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.cloud.core

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.nio.charset.StandardCharsets

data class CloudHttpResponse(
    val code: Int,
    val headers: Map<String, List<String>>,
    val bodyBytes: ByteArray
) {
    val isSuccessful: Boolean
        get() = code in 200..299

    val bodyString: String
        get() = String(bodyBytes, StandardCharsets.UTF_8)

    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull()
}

/**
 * Shared HttpURLConnection client enforcing:
 * 1. Zero-buffer streaming uploads (fixed-length or chunked 64 KiB)
 * 2. Manual redirect handling that strips Authorization on cross-host hops
 * 3. Safe PATCH with X-HTTP-Method-Override fallback on JVM test runners
 * 4. Strict connect/read timeouts and clean stream/socket draining
 */
object CloudHttpClient {
    private const val CONNECT_TIMEOUT_MS = 25_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val STREAM_CHUNK_BYTES = 65_536
    private const val MAX_REDIRECTS = 5

    @Throws(IOException::class)
    fun execute(
        urlString: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        contentType: String? = null,
        contentLength: Long = -1L,
        streamWriter: ((OutputStream) -> Unit)? = null
    ): CloudHttpResponse {
        val conn = openConnection(
            urlString = urlString,
            method = method,
            headers = headers,
            bodyBytes = bodyBytes,
            contentType = contentType,
            contentLength = contentLength,
            streamWriter = streamWriter
        )
        return try {
            val code = conn.responseCode
            val bytes = readAndDrain(conn, code)
            CloudHttpResponse(
                code = code,
                headers = conn.headerFields.filterKeys { it != null },
                bodyBytes = bytes
            )
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    fun openStream(
        urlString: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        contentType: String? = null
    ): Pair<Int, InputStream> {
        val conn = openConnection(
            urlString = urlString,
            method = method,
            headers = headers,
            bodyBytes = bodyBytes,
            contentType = contentType
        )
        val code = conn.responseCode
        if (code !in 200..299 && code != 206) {
            val err = readAndDrain(conn, code)
            conn.disconnect()
            throw IOException("HTTP $code: ${String(err, StandardCharsets.UTF_8)}")
        }
        val rawStream = conn.inputStream
        val wrapped = object : FilterInputStream(rawStream) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    conn.disconnect()
                }
            }
        }
        return code to wrapped
    }

    @Throws(IOException::class)
    private fun openConnection(
        urlString: String,
        method: String,
        headers: Map<String, String>,
        bodyBytes: ByteArray?,
        contentType: String?,
        contentLength: Long = -1L,
        streamWriter: ((OutputStream) -> Unit)? = null
    ): HttpURLConnection {
        var currentUrl = URL(urlString)
        var currentMethod = method
        var currentHeaders = headers.toMutableMap()
        var currentBody = bodyBytes
        var currentWriter = streamWriter
        var currentLength = contentLength

        for (hop in 0..MAX_REDIRECTS) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                if (currentMethod.equals("PATCH", ignoreCase = true)) {
                    try {
                        requestMethod = "PATCH"
                    } catch (_: ProtocolException) {
                        requestMethod = "POST"
                        setRequestProperty("X-HTTP-Method-Override", "PATCH")
                    }
                } else {
                    requestMethod = currentMethod
                }
                if (contentType != null && (currentBody != null || currentWriter != null)) {
                    setRequestProperty("Content-Type", contentType)
                }
                for ((k, v) in currentHeaders) {
                    setRequestProperty(k, v)
                }
                if (currentBody != null || currentWriter != null) {
                    doOutput = true
                    if (currentBody != null) {
                        setFixedLengthStreamingMode(currentBody.size)
                    } else if (currentLength >= 0L) {
                        setFixedLengthStreamingMode(currentLength)
                    } else {
                        setChunkedStreamingMode(STREAM_CHUNK_BYTES)
                    }
                }
            }

            if (currentBody != null) {
                conn.outputStream.use { it.write(currentBody) }
            } else if (currentWriter != null) {
                conn.outputStream.use { currentWriter(it) }
            }

            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                readAndDrain(conn, code)
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect ($code) missing Location header")
                }
                val nextUrl = URL(currentUrl, location)
                if (!nextUrl.host.equals(currentUrl.host, ignoreCase = true)) {
                    currentHeaders.keys.removeAll {
                        it.equals("Authorization", ignoreCase = true) ||
                            it.equals("Cookie", ignoreCase = true)
                    }
                }
                if (code == 303 || ((code == 301 || code == 302) && currentMethod == "POST")) {
                    currentMethod = "GET"
                    currentBody = null
                    currentWriter = null
                    currentLength = -1L
                }
                currentUrl = nextUrl
                continue
            }
            return conn
        }
        throw IOException("Too many redirects ($MAX_REDIRECTS)")
    }

    private fun readAndDrain(conn: HttpURLConnection, code: Int): ByteArray {
        val stream = if (code in 200..299 || code == 206) conn.inputStream else conn.errorStream
        return stream?.use { it.readBytes() } ?: ByteArray(0)
    }
}
