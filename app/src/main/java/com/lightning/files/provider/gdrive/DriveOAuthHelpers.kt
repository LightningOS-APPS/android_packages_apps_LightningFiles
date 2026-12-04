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
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

data class DriveOAuthCredentials(
    val clientId: String,
    val clientSecret: String
)

object DriveOAuthCredentialsParser {
    fun parse(jsonText: String): DriveOAuthCredentials {
        val root = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid JSON file", e)
        }
        val installed = root.optJSONObject("installed")
            ?: throw IllegalArgumentException(
                "Missing 'installed' block. Create a Desktop app OAuth client in Google Cloud Console."
            )
        val clientId = installed.optString("client_id", "").trim()
        val clientSecret = installed.optString("client_secret", "").trim()
        require(isValidClientId(clientId)) { "Invalid or missing client_id in credentials.json" }
        require(isValidClientSecret(clientSecret)) {
            "Invalid or missing client_secret in credentials.json"
        }
        return DriveOAuthCredentials(clientId, clientSecret)
    }

    fun isValidClientId(clientId: String): Boolean {
        val trimmed = clientId.trim()
        return trimmed.isNotEmpty() &&
            !trimmed.contains(' ') &&
            trimmed.endsWith(".apps.googleusercontent.com")
    }

    fun isValidClientSecret(clientSecret: String): Boolean {
        val trimmed = clientSecret.trim()
        return trimmed.length >= 8 && !trimmed.contains(' ')
    }
}

object PkceHelper {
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
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

data class LoopbackCallbackParams(
    val code: String?,
    val state: String?,
    val error: String?
)

data class LoopbackAuthSession(
    val code: String,
    val codeVerifier: String,
    val redirectUri: String
)

data class DriveAuthResult(
    val email: String,
    val displayName: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long
)

object LoopbackOAuthHelper {
    const val GOOGLE_AUTH_PLATFORM_URL =
        "https://console.cloud.google.com/auth/overview/personal?clientType=desktop"
    const val GOOGLE_DRIVE_API_URL = "https://console.cloud.google.com/apis/library/drive.googleapis.com"
    private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val ABOUT_ENDPOINT =
        "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName)"
    private const val SCOPE_DRIVE = "https://www.googleapis.com/auth/drive"
    private const val TIMEOUT_MS = 120_000L

    fun buildAuthorizationUrl(
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String
    ): String {
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
        return "$AUTH_ENDPOINT?" +
            "client_id=${enc(clientId)}" +
            "&redirect_uri=${enc(redirectUri)}" +
            "&response_type=code" +
            "&scope=${enc(SCOPE_DRIVE)}" +
            "&access_type=offline" +
            "&prompt=consent" +
            "&code_challenge=${enc(codeChallenge)}" +
            "&code_challenge_method=S256" +
            "&state=${enc(state)}"
    }

    fun parseCallbackRequestLine(requestLine: String, expectedState: String): LoopbackCallbackParams {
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
        val error = params["error"]
        val code = params["code"]
        val stateMatches = state != null && MessageDigest.isEqual(
            state.toByteArray(StandardCharsets.UTF_8),
            expectedState.toByteArray(StandardCharsets.UTF_8)
        )
        if (!stateMatches) {
            throw SecurityException("OAuth state mismatch")
        }
        if (!error.isNullOrBlank()) {
            throw IOException("Google Sign-In failed: $error")
        }
        if (code.isNullOrBlank()) {
            throw IOException("Missing authorization code in callback")
        }
        return LoopbackCallbackParams(code = code, state = state, error = null)
    }

    suspend fun awaitLoopbackCallback(
        context: Context,
        clientId: String
    ): LoopbackAuthSession = withContext(Dispatchers.IO) {
        val codeVerifier = PkceHelper.generateCodeVerifier()
        val codeChallenge = PkceHelper.deriveCodeChallengeS256(codeVerifier)
        val expectedState = PkceHelper.generateState()

        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        try {
            val port = serverSocket.localPort
            val redirectUri = "http://127.0.0.1:$port"
            val authUrl = buildAuthorizationUrl(clientId, redirectUri, codeChallenge, expectedState)

            withContext(Dispatchers.Main) {
                launchBrowser(context, authUrl)
            }

            val callback = withTimeout(TIMEOUT_MS) {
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
                            writeHttpResponse(client, 404, "Not Found")
                            continue
                        }
                        val parsed = try {
                            parseCallbackRequestLine(requestLine, expectedState)
                        } catch (e: Exception) {
                            writeHttpResponse(
                                client,
                                400,
                                "<html><body style='font-family:sans-serif;text-align:center;padding:40px;'>" +
                                    "<h3>Authentication failed</h3>" +
                                    "<p>You can close this tab and return to Lightning Files.</p>" +
                                    "</body></html>"
                            )
                            throw e
                        }
                        writeHttpResponse(
                            client,
                            200,
                            "<html><body style='font-family:sans-serif;text-align:center;padding:40px;'>" +
                                "<h2>Signed in to Google Drive</h2>" +
                                "<p>You can close this tab and return to Lightning Files.</p>" +
                                "<script>setTimeout(function(){window.close();},300);</script>" +
                                "</body></html>"
                        )
                        return@withTimeout parsed
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("Unreachable")
            }

            LoopbackAuthSession(
                code = callback.code!!,
                codeVerifier = codeVerifier,
                redirectUri = redirectUri
            )
        } finally {
            runCatching { serverSocket.close() }
        }
    }

    suspend fun completeTokenExchange(
        session: LoopbackAuthSession,
        clientId: String,
        clientSecret: String,
        httpClient: OkHttpClient = defaultHttpClient()
    ): DriveAuthResult = withContext(Dispatchers.IO) {
        val tokenResponse = exchangeCodeForTokens(
            httpClient = httpClient,
            clientId = clientId,
            clientSecret = clientSecret,
            code = session.code,
            codeVerifier = session.codeVerifier,
            redirectUri = session.redirectUri
        )
        val (email, displayName) = fetchUserAbout(httpClient, tokenResponse.accessToken)
        DriveAuthResult(
            email = email,
            displayName = displayName,
            accessToken = tokenResponse.accessToken,
            refreshToken = tokenResponse.refreshToken,
            expiresAtMillis = tokenResponse.expiresAtMillis
        )
    }

    suspend fun authorize(
        context: Context,
        clientId: String,
        clientSecret: String,
        httpClient: OkHttpClient = defaultHttpClient()
    ): DriveAuthResult {
        val session = awaitLoopbackCallback(context, clientId)
        return completeTokenExchange(session, clientId, clientSecret, httpClient)
    }

    private fun writeHttpResponse(socket: java.net.Socket, statusCode: Int, htmlBody: String) {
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

    data class TokenResponse(
        val accessToken: String,
        val refreshToken: String,
        val expiresAtMillis: Long
    )

    private fun exchangeCodeForTokens(
        httpClient: OkHttpClient,
        clientId: String,
        clientSecret: String,
        code: String,
        codeVerifier: String,
        redirectUri: String
    ): TokenResponse {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("client_secret", clientSecret)
            .add("code", code)
            .add("code_verifier", codeVerifier)
            .add("redirect_uri", redirectUri)
            .add("grant_type", "authorization_code")
            .build()
        val request = Request.Builder().url(TOKEN_ENDPOINT).post(form).build()
        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Token exchange failed (${response.code}): $body")
            }
            val json = JSONObject(body)
            val accessToken = json.getString("access_token")
            val refreshToken = json.optString("refresh_token", "")
            val expiresInSec = json.optLong("expires_in", 3600L)
            return TokenResponse(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresAtMillis = System.currentTimeMillis() + expiresInSec * 1000L
            )
        }
    }

    private fun fetchUserAbout(httpClient: OkHttpClient, accessToken: String): Pair<String, String> {
        val request = Request.Builder()
            .url(ABOUT_ENDPOINT)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                return "Google Drive" to "Google Drive"
            }
            val user = JSONObject(body).optJSONObject("user")
            val email = user?.optString("emailAddress", "").orEmpty().ifBlank { "Google Drive" }
            val displayName = user?.optString("displayName", "").orEmpty().ifBlank { email }
            return email to displayName
        }
    }

    private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
}
