/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.cloud.core

import com.lightning.files.provider.dropbox.DropboxClient
import com.lightning.files.provider.s3.S3SigV4Signer
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException

class CloudProvidersUnitTest {

    @Test
    fun s3SigV4_generatesValidAuthorizationAndUnsignedPayload() {
        val headers = S3SigV4Signer.signHeaders(
            method = "GET",
            urlString = "https://abc123.r2.cloudflarestorage.com/my-bucket?list-type=2&delimiter=%2F",
            region = "auto",
            accessKeyId = "AKIAIOSFODNN7EXAMPLE",
            secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            now = Date(1700000000000L)
        )
        assertEquals(S3SigV4Signer.UNSIGNED_PAYLOAD, headers["x-amz-content-sha256"])
        assertEquals("20231114T221320Z", headers["x-amz-date"])
        val auth = headers["Authorization"].orEmpty()
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20231114/auto/s3/aws4_request,"))
        assertTrue(auth.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date"))
        assertTrue(auth.contains("Signature="))
    }

    @Test
    fun cloudHttpClient_stripsAuthorizationOnCrossHostRedirect() {
        val receivedAuthOnTarget = AtomicReference<String?>("UNSET")
        val targetServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/target") { ex ->
                receivedAuthOnTarget.set(ex.requestHeaders.getFirst("Authorization"))
                val body = "ok".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val redirectServer = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/start") { ex ->
                ex.responseHeaders.add("Location", "http://127.0.0.1:${targetServer.address.port}/target")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }
        try {
            val resp = CloudHttpClient.execute(
                urlString = "http://localhost:${redirectServer.address.port}/start",
                method = "GET",
                headers = mapOf("Authorization" to "Bearer secret-token")
            )
            assertEquals(200, resp.code)
            assertEquals("ok", resp.bodyString)
            assertNull(receivedAuthOnTarget.get())
        } finally {
            redirectServer.stop(0)
            targetServer.stop(0)
        }
    }

    @Test
    fun dropboxHeaderEscape_escapesNonAsciiAsUnicode() {
        val escaped = DropboxClient.escapeNonAsciiForHeader("""{"path":"/தமிழ்/file.txt"}""")
        assertFalse(escaped.any { it.code > 0x7F })
        assertTrue(escaped.contains("""\u0ba4\u0bae\u0bbf\u0bb4\u0bcd"""))
    }

    @Test
    fun cloudBackupCrypto_roundTripAndOptInTokens() {
        val records = listOf(
            CloudAccountRecord(
                accountUuid = "u1",
                providerType = CloudProviderType.GDRIVE,
                displayName = "Drive",
                email = "user@gmail.com",
                clientId = "id.apps.googleusercontent.com",
                clientSecret = "secret123",
                refreshToken = "refresh_secret"
            ),
            CloudAccountRecord(
                accountUuid = "u2",
                providerType = CloudProviderType.S3,
                displayName = "R2",
                clientId = "ak",
                clientSecret = "sk",
                endpointUrl = "https://abc.r2.cloudflarestorage.com",
                region = "auto",
                bucket = "files"
            )
        )

        val defaultBackup = CloudBackupCrypto.encryptAccounts(records, "passphrase123", includeRefreshTokens = false)
        assertFalse(defaultBackup.contains("refresh_secret"))
        val decryptedDefault = CloudBackupCrypto.decryptAccounts(defaultBackup, "passphrase123")
        assertEquals(2, decryptedDefault.size)
        assertEquals("", decryptedDefault[0].refreshToken)
        assertTrue(decryptedDefault[0].reauthRequired)
        assertEquals("sk", decryptedDefault[1].clientSecret)

        val withTokensBackup = CloudBackupCrypto.encryptAccounts(records, "passphrase123", includeRefreshTokens = true)
        val decryptedWithTokens = CloudBackupCrypto.decryptAccounts(withTokensBackup, "passphrase123")
        assertEquals("refresh_secret", decryptedWithTokens[0].refreshToken)
        assertFalse(decryptedWithTokens[0].reauthRequired)

        var badPassThrew = false
        try {
            CloudBackupCrypto.decryptAccounts(withTokensBackup, "wrongpass")
        } catch (_: AEADBadTagException) {
            badPassThrew = true
        }
        assertTrue(badPassThrew)
    }
}
