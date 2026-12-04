/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.s3

import android.content.Context
import android.util.Xml
import com.lightning.files.provider.cloud.core.CloudAccountRecord
import com.lightning.files.provider.cloud.core.CloudAccountStore
import com.lightning.files.provider.cloud.core.CloudCacheDatabase
import com.lightning.files.provider.cloud.core.CloudCredentialVault
import com.lightning.files.provider.cloud.core.CloudFileEntity
import com.lightning.files.provider.cloud.core.CloudHttpClient
import com.lightning.files.provider.cloud.core.CloudHttpResponse
import kotlinx.coroutines.runBlocking
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class S3Client(
    context: Context,
    private val accountUuid: String,
    private val store: CloudAccountStore = CloudCredentialVault.getInstance(context),
    private val cache: CloudCacheDatabase = CloudCacheDatabase.getInstance(context)
) {
    private fun account(): CloudAccountRecord =
        runBlocking { store.getAccount(accountUuid) }
            ?: throw IOException("S3 account not found: $accountUuid")

    private fun objectUrl(acc: CloudAccountRecord, key: String, query: String? = null): String {
        val base = acc.endpointUrl.trimEnd('/')
        val bucket = S3SigV4Signer.uriEncode(acc.bucket.trim('/'))
        val cleanKey = key.trimStart('/')
        val encodedKey = if (cleanKey.isEmpty()) "" else "/${S3SigV4Signer.encodePathPreserveSlashes(cleanKey)}"
        return buildString {
            append(base).append('/').append(bucket).append(encodedKey)
            if (!query.isNullOrBlank()) {
                append('?').append(query)
            }
        }
    }

    private fun signedExecute(
        acc: CloudAccountRecord,
        method: String,
        url: String,
        extraHeaders: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        contentType: String? = null,
        contentLength: Long = -1L,
        streamWriter: ((java.io.OutputStream) -> Unit)? = null
    ): CloudHttpResponse {
        val headers = S3SigV4Signer.signHeaders(
            method = method,
            urlString = url,
            region = acc.region.ifBlank { "us-east-1" },
            accessKeyId = acc.clientId,
            secretAccessKey = acc.clientSecret,
            extraHeaders = extraHeaders
        )
        return CloudHttpClient.execute(
            urlString = url,
            method = method,
            headers = headers,
            bodyBytes = bodyBytes,
            contentType = contentType,
            contentLength = contentLength,
            streamWriter = streamWriter
        )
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
        val acc = account()
        val prefix = if (parentPath.isEmpty()) "" else "$parentPath/"
        val collected = mutableMapOf<String, CloudFileEntity>()
        var continuationToken: String? = null

        do {
            val query = buildString {
                append("delimiter=").append(S3SigV4Signer.uriEncode("/"))
                append("&list-type=2")
                if (prefix.isNotEmpty()) {
                    append("&prefix=").append(S3SigV4Signer.uriEncode(prefix))
                }
                if (!continuationToken.isNullOrBlank()) {
                    append("&continuation-token=").append(S3SigV4Signer.uriEncode(continuationToken!!))
                }
            }
            val url = objectUrl(acc, "", query)
            val resp = signedExecute(acc, "GET", url)
            if (!resp.isSuccessful) {
                throw IOException("S3 list failed (${resp.code}): ${resp.bodyString}")
            }
            val page = parseListObjectsV2(resp.bodyString, parentPath, prefix)
            for (entity in page.entities) {
                val existing = collected[entity.name]
                if (existing == null || entity.isDirectory) {
                    collected[entity.name] = entity
                }
            }
            continuationToken = page.nextContinuationToken
        } while (continuationToken != null)

        val list = collected.values.toList()
        cache.replaceChildren(PROVIDER_KEY, accountUuid, parentPath, list)
        return list
    }

    @Throws(IOException::class)
    fun openInputStream(segments: List<String>): InputStream {
        val acc = account()
        val key = segments.joinToString("/")
        val url = objectUrl(acc, key)
        val headers = S3SigV4Signer.signHeaders(
            method = "GET",
            urlString = url,
            region = acc.region.ifBlank { "us-east-1" },
            accessKeyId = acc.clientId,
            secretAccessKey = acc.clientSecret
        )
        return CloudHttpClient.openStream(url, "GET", headers).second
    }

    @Throws(IOException::class)
    fun downloadRange(segments: List<String>, start: Long, endInclusive: Long): ByteArray {
        val acc = account()
        val key = segments.joinToString("/")
        val url = objectUrl(acc, key)
        val resp = signedExecute(
            acc = acc,
            method = "GET",
            url = url,
            extraHeaders = mapOf("Range" to "bytes=$start-$endInclusive")
        )
        if (!resp.isSuccessful && resp.code != 206) {
            throw IOException("S3 range read failed (${resp.code})")
        }
        return resp.bodyBytes
    }

    @Throws(IOException::class)
    fun uploadFile(segments: List<String>, tempFile: File, totalBytes: Long) {
        val acc = account()
        val key = segments.joinToString("/")
        if (totalBytes < MULTIPART_THRESHOLD_BYTES) {
            val url = objectUrl(acc, key)
            val resp = signedExecute(
                acc = acc,
                method = "PUT",
                url = url,
                contentType = "application/octet-stream",
                contentLength = totalBytes,
                streamWriter = { out ->
                    tempFile.inputStream().use { it.copyTo(out) }
                }
            )
            if (!resp.isSuccessful) {
                throw IOException("S3 PutObject failed (${resp.code}): ${resp.bodyString}")
            }
        } else {
            multipartUpload(acc, key, tempFile, totalBytes)
        }
        cache.upsert(
            CloudFileEntity(
                providerKey = PROVIDER_KEY,
                accountUuid = accountUuid,
                itemId = key,
                parentPath = segments.dropLast(1).joinToString("/"),
                name = segments.last(),
                isDirectory = false,
                size = totalBytes,
                modifiedTimeMillis = System.currentTimeMillis(),
                revisionOrEtag = null
            )
        )
    }

    private fun multipartUpload(acc: CloudAccountRecord, key: String, file: File, totalBytes: Long) {
        val initUrl = objectUrl(acc, key, "uploads=")
        val initResp = signedExecute(acc, "POST", initUrl, contentType = "application/octet-stream")
        if (!initResp.isSuccessful) {
            throw IOException("S3 CreateMultipartUpload failed (${initResp.code}): ${initResp.bodyString}")
        }
        val uploadId = parseTagText(initResp.bodyString, "UploadId")
            ?: throw IOException("Missing UploadId in S3 multipart response")

        val partEtags = mutableListOf<Pair<Int, String>>()
        try {
            RandomAccessFile(file, "r").use { raf ->
                var offset = 0L
                var partNumber = 1
                while (offset < totalBytes) {
                    val partSize = minOf(MULTIPART_PART_BYTES, totalBytes - offset)
                    val partBytes = ByteArray(partSize.toInt())
                    raf.seek(offset)
                    raf.readFully(partBytes)
                    val partUrl = objectUrl(
                        acc,
                        key,
                        "partNumber=$partNumber&uploadId=${S3SigV4Signer.uriEncode(uploadId)}"
                    )
                    val partResp = signedExecute(
                        acc = acc,
                        method = "PUT",
                        url = partUrl,
                        bodyBytes = partBytes,
                        contentType = "application/octet-stream"
                    )
                    if (!partResp.isSuccessful) {
                        throw IOException("S3 UploadPart #$partNumber failed (${partResp.code})")
                    }
                    val etag = partResp.header("ETag")
                        ?: throw IOException("Missing ETag on S3 UploadPart #$partNumber")
                    partEtags += partNumber to etag
                    offset += partSize
                    partNumber++
                }
            }
            val completeXml = buildString {
                append("<CompleteMultipartUpload>")
                for ((num, etag) in partEtags) {
                    append("<Part><PartNumber>").append(num).append("</PartNumber>")
                    append("<ETag>").append(etag).append("</ETag></Part>")
                }
                append("</CompleteMultipartUpload>")
            }.toByteArray(StandardCharsets.UTF_8)
            val completeUrl = objectUrl(acc, key, "uploadId=${S3SigV4Signer.uriEncode(uploadId)}")
            val completeResp = signedExecute(
                acc = acc,
                method = "POST",
                url = completeUrl,
                bodyBytes = completeXml,
                contentType = "application/xml"
            )
            if (!completeResp.isSuccessful) {
                throw IOException("S3 CompleteMultipartUpload failed (${completeResp.code}): ${completeResp.bodyString}")
            }
        } catch (e: Exception) {
            runCatching {
                val abortUrl = objectUrl(acc, key, "uploadId=${S3SigV4Signer.uriEncode(uploadId)}")
                signedExecute(acc, "DELETE", abortUrl)
            }
            throw e
        }
    }

    @Throws(IOException::class)
    fun createFolder(segments: List<String>) {
        val acc = account()
        val key = "${segments.joinToString("/")}/"
        val url = objectUrl(acc, key)
        val resp = signedExecute(acc, "PUT", url, bodyBytes = ByteArray(0), contentType = "application/x-directory")
        if (!resp.isSuccessful) {
            throw IOException("S3 create folder failed (${resp.code}): ${resp.bodyString}")
        }
        cache.upsert(
            CloudFileEntity(
                providerKey = PROVIDER_KEY,
                accountUuid = accountUuid,
                itemId = key,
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
    fun copyObjectOrPrefix(sourceSegments: List<String>, targetSegments: List<String>, isDirectory: Boolean) {
        val acc = account()
        if (!isDirectory) {
            copySingleKey(acc, sourceSegments.joinToString("/"), targetSegments.joinToString("/"))
        } else {
            createFolder(targetSegments)
            val children = listChildren(sourceSegments, forceRefresh = true)
            for (child in children) {
                copyObjectOrPrefix(sourceSegments + child.name, targetSegments + child.name, child.isDirectory)
            }
        }
    }

    private fun copySingleKey(acc: CloudAccountRecord, srcKey: String, dstKey: String) {
        val bucketEncoded = S3SigV4Signer.uriEncode(acc.bucket.trim('/'))
        val srcHeader = "/$bucketEncoded/${S3SigV4Signer.encodePathPreserveSlashes(srcKey)}"
        val dstUrl = objectUrl(acc, dstKey)
        val resp = signedExecute(
            acc = acc,
            method = "PUT",
            url = dstUrl,
            extraHeaders = mapOf("x-amz-copy-source" to srcHeader),
            bodyBytes = ByteArray(0)
        )
        if (!resp.isSuccessful) {
            throw IOException("S3 copy failed (${resp.code}): ${resp.bodyString}")
        }
    }

    @Throws(IOException::class)
    fun deleteObjectOrPrefix(segments: List<String>, isDirectory: Boolean) {
        val acc = account()
        if (isDirectory) {
            val children = listChildren(segments, forceRefresh = true)
            for (child in children) {
                deleteObjectOrPrefix(segments + child.name, child.isDirectory)
            }
            val markerUrl = objectUrl(acc, "${segments.joinToString("/")}/")
            signedExecute(acc, "DELETE", markerUrl)
        } else {
            val url = objectUrl(acc, segments.joinToString("/"))
            val resp = signedExecute(acc, "DELETE", url)
            if (!resp.isSuccessful && resp.code != 404) {
                throw IOException("S3 delete failed (${resp.code})")
            }
        }
        cache.deleteItem(
            PROVIDER_KEY,
            accountUuid,
            segments.dropLast(1).joinToString("/"),
            segments.last()
        )
    }

    private data class ListPageResult(
        val entities: List<CloudFileEntity>,
        val nextContinuationToken: String?
    )

    private fun parseListObjectsV2(
        xml: String,
        parentPath: String,
        prefix: String
    ): ListPageResult {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        val entities = mutableListOf<CloudFileEntity>()
        var nextToken: String? = null

        var inContents = false
        var inCommonPrefixes = false
        var currentTag = ""
        var key = ""
        var size = 0L
        var modifiedMs = 0L
        var etag: String? = null
        var commonPrefix = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name
                    when (currentTag) {
                        "Contents" -> {
                            inContents = true
                            key = ""
                            size = 0L
                            modifiedMs = 0L
                            etag = null
                        }
                        "CommonPrefixes" -> {
                            inCommonPrefixes = true
                            commonPrefix = ""
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text ?: ""
                    when {
                        inContents -> when (currentTag) {
                            "Key" -> key += text
                            "Size" -> size = text.trim().toLongOrNull() ?: 0L
                            "LastModified" -> modifiedMs = parseIsoDate(text.trim())
                            "ETag" -> etag = text.trim()
                        }
                        inCommonPrefixes && currentTag == "Prefix" -> commonPrefix += text
                        currentTag == "NextContinuationToken" -> nextToken = (nextToken ?: "") + text
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "Contents" -> {
                            inContents = false
                            val rel = key.removePrefix(prefix).trimEnd('/')
                            if (rel.isNotEmpty() && !rel.contains('/')) {
                                val isDirMarker = key.endsWith('/') && size == 0L
                                entities += CloudFileEntity(
                                    providerKey = PROVIDER_KEY,
                                    accountUuid = accountUuid,
                                    itemId = key,
                                    parentPath = parentPath,
                                    name = rel,
                                    isDirectory = isDirMarker,
                                    size = size,
                                    modifiedTimeMillis = modifiedMs,
                                    revisionOrEtag = etag
                                )
                            }
                        }
                        "CommonPrefixes" -> {
                            inCommonPrefixes = false
                            val rel = commonPrefix.removePrefix(prefix).trimEnd('/')
                            if (rel.isNotEmpty() && !rel.contains('/')) {
                                entities += CloudFileEntity(
                                    providerKey = PROVIDER_KEY,
                                    accountUuid = accountUuid,
                                    itemId = commonPrefix,
                                    parentPath = parentPath,
                                    name = rel,
                                    isDirectory = true,
                                    size = 0L,
                                    modifiedTimeMillis = 0L,
                                    revisionOrEtag = null
                                )
                            }
                        }
                    }
                    currentTag = ""
                }
            }
            event = parser.next()
        }
        return ListPageResult(entities, nextToken?.takeIf { it.isNotBlank() })
    }

    private fun parseTagText(xml: String, tagName: String): String? {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        var inTag = false
        val sb = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> if (parser.name == tagName) inTag = true
                XmlPullParser.TEXT -> if (inTag) sb.append(parser.text)
                XmlPullParser.END_TAG -> if (parser.name == tagName) return sb.toString().trim()
            }
            event = parser.next()
        }
        return null
    }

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
        const val PROVIDER_KEY = "s3"
        private const val MULTIPART_THRESHOLD_BYTES = 5L * 1024L * 1024L
        private const val MULTIPART_PART_BYTES = 5L * 1024L * 1024L
    }
}
