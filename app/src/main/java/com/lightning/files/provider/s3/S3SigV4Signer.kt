/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.s3

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object S3SigV4Signer {
    const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"

    fun signHeaders(
        method: String,
        urlString: String,
        region: String,
        accessKeyId: String,
        secretAccessKey: String,
        extraHeaders: Map<String, String> = emptyMap(),
        payloadHash: String = UNSIGNED_PAYLOAD,
        now: Date = Date()
    ): Map<String, String> {
        val uri = URI(urlString)
        val amzDate = formatAmzDate(now)
        val dateStamp = amzDate.substring(0, 8)
        val hostHeader = if (uri.port != -1 && uri.port != 443 && uri.port != 80) {
            "${uri.host}:${uri.port}"
        } else {
            uri.host
        }

        val canonicalHeadersMap = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
            put("host", hostHeader)
            put("x-amz-content-sha256", payloadHash)
            put("x-amz-date", amzDate)
            for ((k, v) in extraHeaders) {
                put(k.lowercase(Locale.ROOT), v.trim().replace(Regex("\\s+"), " "))
            }
        }

        val canonicalHeaders = buildString {
            for ((k, v) in canonicalHeadersMap) {
                append(k.lowercase(Locale.ROOT)).append(':').append(v).append('\n')
            }
        }
        val signedHeaders = canonicalHeadersMap.keys.joinToString(";") { it.lowercase(Locale.ROOT) }
        val canonicalUri = encodePathPreserveSlashes(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
        val canonicalQuery = canonicalQueryString(uri.rawQuery.orEmpty())

        val canonicalRequest = buildString {
            append(method.uppercase(Locale.ROOT)).append('\n')
            append(canonicalUri).append('\n')
            append(canonicalQuery).append('\n')
            append(canonicalHeaders).append('\n')
            append(signedHeaders).append('\n')
            append(payloadHash)
        }

        val credentialScope = "$dateStamp/$region/s3/aws4_request"
        val stringToSign = buildString {
            append("AWS4-HMAC-SHA256\n")
            append(amzDate).append('\n')
            append(credentialScope).append('\n')
            append(sha256Hex(canonicalRequest.toByteArray(StandardCharsets.UTF_8)))
        }

        val signingKey = getSignatureKey(secretAccessKey, dateStamp, region, "s3")
        val signature = hmacSha256Hex(signingKey, stringToSign)
        val authHeader = "AWS4-HMAC-SHA256 Credential=$accessKeyId/$credentialScope, " +
            "SignedHeaders=$signedHeaders, Signature=$signature"

        return buildMap {
            putAll(extraHeaders)
            put("x-amz-date", amzDate)
            put("x-amz-content-sha256", payloadHash)
            put("Authorization", authHeader)
        }
    }

    internal fun canonicalQueryString(rawQuery: String): String {
        if (rawQuery.isBlank()) return ""
        return rawQuery.split('&')
            .filter { it.isNotEmpty() }
            .map { pair ->
                val idx = pair.indexOf('=')
                val key = if (idx >= 0) pair.substring(0, idx) else pair
                val value = if (idx >= 0) pair.substring(idx + 1) else ""
                uriEncode(urlDecodeRaw(key)) to uriEncode(urlDecodeRaw(value))
            }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { "${it.first}=${it.second}" }
    }

    internal fun encodePathPreserveSlashes(rawPath: String): String =
        rawPath.split('/').joinToString("/") { seg -> uriEncode(urlDecodeRaw(seg)) }

    internal fun uriEncode(input: String): String {
        val bytes = input.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            ) {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append(HEX[(c ushr 4) and 0xF])
                sb.append(HEX[c and 0xF])
            }
        }
        return sb.toString()
    }

    private fun urlDecodeRaw(s: String): String =
        java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")

    private fun getSignatureKey(
        key: String,
        dateStamp: String,
        regionName: String,
        serviceName: String
    ): ByteArray {
        val kSecret = ("AWS4$key").toByteArray(StandardCharsets.UTF_8)
        val kDate = hmacSha256(kSecret, dateStamp)
        val kRegion = hmacSha256(kDate, regionName)
        val kService = hmacSha256(kRegion, serviceName)
        return hmacSha256(kService, "aws4_request")
    }

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
    }

    private fun hmacSha256Hex(key: ByteArray, data: String): String =
        hmacSha256(key, data).toHex()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0xF])
        }
        return sb.toString()
    }

    private fun formatAmzDate(date: Date): String =
        SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(date)

    private val HEX = "0123456789abcdef".toCharArray()
}
