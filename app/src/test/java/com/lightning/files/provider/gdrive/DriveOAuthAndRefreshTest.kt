/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.gdrive

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class DriveOAuthAndRefreshTest {

    @Test
    fun parseCredentialsJson_validInstalledBlock() {
        val json = """
            {
              "installed": {
                "client_id": "123456-abc.apps.googleusercontent.com",
                "project_id": "my-project",
                "auth_uri": "https://accounts.google.com/o/oauth2/auth",
                "token_uri": "https://oauth2.googleapis.com/token",
                "client_secret": "GOCSPX-secret12345"
              }
            }
        """.trimIndent()
        val creds = DriveOAuthCredentialsParser.parse(json)
        assertEquals("123456-abc.apps.googleusercontent.com", creds.clientId)
        assertEquals("GOCSPX-secret12345", creds.clientSecret)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseCredentialsJson_missingInstalledBlock_throws() {
        DriveOAuthCredentialsParser.parse("""{"web":{"client_id":"a.apps.googleusercontent.com","client_secret":"secret1234"}}""")
    }

    @Test
    fun pkceS256_matchesRfc7636VectorAndVerifierLength() {
        // RFC 7636 Appendix B test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val challenge = PkceHelper.deriveCodeChallengeS256(verifier)
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", challenge)

        val generated = PkceHelper.generateCodeVerifier()
        assertTrue(generated.length in 43..128)
        assertFalse(generated.contains('='))
        assertFalse(generated.contains('+'))
        assertFalse(generated.contains('/'))
    }

    @Test
    fun loopbackQueryParser_validAndInvalidCases() {
        val parsed = LoopbackOAuthHelper.parseCallbackRequestLine(
            "GET /?state=st123&code=auth_code_xyz&scope=drive HTTP/1.1",
            expectedState = "st123"
        )
        assertEquals("auth_code_xyz", parsed.code)
        assertEquals("st123", parsed.state)

        var securityThrown = false
        try {
            LoopbackOAuthHelper.parseCallbackRequestLine(
                "GET /?state=wrong&code=auth_code_xyz HTTP/1.1",
                expectedState = "st123"
            )
        } catch (_: SecurityException) {
            securityThrown = true
        }
        assertTrue(securityThrown)

        var errorThrown = false
        try {
            LoopbackOAuthHelper.parseCallbackRequestLine(
                "GET /?state=st123&error=access_denied HTTP/1.1",
                expectedState = "st123"
            )
        } catch (_: IOException) {
            errorThrown = true
        }
        assertTrue(errorThrown)
    }

    @Test
    fun concurrent401_triggersSingleTokenRefresh() = runBlocking {
        val refreshCount = AtomicInteger(0)
        val server = startTestServer { exchange ->
            when (exchange.requestURI.path) {
                "/token" -> {
                    refreshCount.incrementAndGet()
                    respondJson(exchange, 200, """{"access_token":"fresh_token","expires_in":3600}""")
                }
                "/drive/files" -> {
                    if (exchange.requestHeaders.getFirst("Authorization") == "Bearer fresh_token") {
                        respondJson(exchange, 200, """{"files":[]}""")
                    } else {
                        respondJson(exchange, 401, """{"error":"unauthorized"}""")
                    }
                }
                else -> respondJson(exchange, 404, """{}""")
            }
        }
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        try {
            val store = InMemoryDriveStore(
                DriveAccountRecord(
                    accountUuid = "acc-1",
                    displayName = "Test",
                    email = "test@example.com",
                    clientId = "id.apps.googleusercontent.com",
                    clientSecret = "secret1234",
                    accessToken = "stale_token",
                    refreshToken = "refresh_123",
                    expiresAtMillis = 0L
                )
            )
            val authenticator = DriveTokenAuthenticator(
                accountUuid = "acc-1",
                store = store,
                tokenEndpoint = "$baseUrl/token"
            )
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val token = runBlocking { store.getAccount("acc-1")!!.accessToken }
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("Authorization", "Bearer $token")
                            .build()
                    )
                }
                .authenticator(authenticator)
                .build()

            val results = (1..4).map {
                async(Dispatchers.IO) {
                    client.newCall(Request.Builder().url("$baseUrl/drive/files").build())
                        .execute()
                        .use { it.code }
                }
            }.awaitAll()

            assertEquals(listOf(200, 200, 200, 200), results)
            assertEquals(1, refreshCount.get())
            assertEquals("fresh_token", store.getAccount("acc-1")?.accessToken)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun invalidGrant_marksReauthRequiredAndClearsTokens() = runBlocking {
        val server = startTestServer { exchange ->
            when (exchange.requestURI.path) {
                "/token" -> respondJson(exchange, 400, """{"error":"invalid_grant"}""")
                "/drive/files" -> respondJson(exchange, 401, """{"error":"unauthorized"}""")
                else -> respondJson(exchange, 404, """{}""")
            }
        }
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        try {
            val store = InMemoryDriveStore(
                DriveAccountRecord(
                    accountUuid = "acc-2",
                    displayName = "Test",
                    email = "test@example.com",
                    clientId = "id.apps.googleusercontent.com",
                    clientSecret = "secret1234",
                    accessToken = "stale_token",
                    refreshToken = "revoked_refresh",
                    expiresAtMillis = 0L
                )
            )
            val authenticator = DriveTokenAuthenticator(
                accountUuid = "acc-2",
                store = store,
                tokenEndpoint = "$baseUrl/token"
            )
            val client = OkHttpClient.Builder()
                .authenticator(authenticator)
                .build()

            val code = client.newCall(
                Request.Builder()
                    .url("$baseUrl/drive/files")
                    .header("Authorization", "Bearer stale_token")
                    .build()
            ).execute().use { it.code }

            assertEquals(401, code)
            val updated = store.getAccount("acc-2")
            assertNotNull(updated)
            assertTrue(updated!!.reauthRequired)
            assertEquals("", updated.accessToken)
            assertEquals("", updated.refreshToken)
        } finally {
            server.stop(0)
        }
    }

    private fun startTestServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            handler(exchange)
        }
        server.start()
        return server
    }

    private fun respondJson(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private class InMemoryDriveStore(initial: DriveAccountRecord) : DriveAccountStore {
        private val map = linkedMapOf(initial.accountUuid to initial)

        override suspend fun getAccount(accountUuid: String): DriveAccountRecord? = map[accountUuid]

        override suspend fun saveAccount(record: DriveAccountRecord) {
            map[record.accountUuid] = record
        }

        override suspend fun removeAccount(accountUuid: String) {
            map.remove(accountUuid)
        }

        override suspend fun markReauthRequired(accountUuid: String) {
            val existing = map[accountUuid] ?: return
            map[accountUuid] = existing.copy(
                accessToken = "",
                refreshToken = "",
                expiresAtMillis = 0L,
                reauthRequired = true
            )
        }

        override suspend fun listAccounts(): List<DriveAccountRecord> = map.values.toList()
    }
}
