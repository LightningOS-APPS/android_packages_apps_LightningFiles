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
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingKeyManager
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Authenticator
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException

data class DriveAccountRecord(
    val accountUuid: String,
    val displayName: String,
    val email: String,
    val clientId: String,
    val clientSecret: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long,
    val reauthRequired: Boolean = false
)

data class DriveVaultState(
    val accounts: Map<String, DriveAccountRecord> = emptyMap()
)

interface DriveAccountStore {
    suspend fun getAccount(accountUuid: String): DriveAccountRecord?
    suspend fun saveAccount(record: DriveAccountRecord)
    suspend fun removeAccount(accountUuid: String)
    suspend fun markReauthRequired(accountUuid: String)
    suspend fun listAccounts(): List<DriveAccountRecord>
}

class DriveCredentialVault private constructor(
    private val dataStore: DataStore<DriveVaultState>,
    private val vaultFile: File
) : DriveAccountStore {

    override suspend fun getAccount(accountUuid: String): DriveAccountRecord? =
        readStateSafe().accounts[accountUuid]

    override suspend fun saveAccount(record: DriveAccountRecord) {
        updateStateSafe { state ->
            state.copy(accounts = state.accounts + (record.accountUuid to record))
        }
    }

    override suspend fun removeAccount(accountUuid: String) {
        updateStateSafe { state ->
            state.copy(accounts = state.accounts - accountUuid)
        }
    }

    override suspend fun markReauthRequired(accountUuid: String) {
        updateStateSafe { state ->
            val existing = state.accounts[accountUuid] ?: return@updateStateSafe state
            val updated = existing.copy(
                accessToken = "",
                refreshToken = "",
                expiresAtMillis = 0L,
                reauthRequired = true
            )
            state.copy(accounts = state.accounts + (accountUuid to updated))
        }
    }

    override suspend fun listAccounts(): List<DriveAccountRecord> =
        readStateSafe().accounts.values.toList()

    private suspend fun readStateSafe(): DriveVaultState =
        try {
            dataStore.data.first()
        } catch (_: GeneralSecurityException) {
            runCatching { vaultFile.delete() }
            DriveVaultState()
        } catch (_: CorruptionException) {
            runCatching { vaultFile.delete() }
            DriveVaultState()
        }

    private suspend fun updateStateSafe(
        transform: (DriveVaultState) -> DriveVaultState
    ) {
        try {
            dataStore.updateData(transform)
        } catch (_: GeneralSecurityException) {
            runCatching { vaultFile.delete() }
            dataStore.updateData(transform)
        } catch (_: CorruptionException) {
            runCatching { vaultFile.delete() }
            dataStore.updateData(transform)
        }
    }

    private class TinkVaultSerializer(
        private val streamingAead: StreamingAead
    ) : Serializer<DriveVaultState> {
        override val defaultValue: DriveVaultState = DriveVaultState()

        override suspend fun readFrom(input: InputStream): DriveVaultState {
            val bytes = input.readBytes()
            if (bytes.isEmpty()) return defaultValue
            return try {
                val decrypted = streamingAead.newDecryptingStream(
                    bytes.inputStream(), ASSOCIATED_DATA
                ).use { it.readBytes() }
                decodeState(String(decrypted, StandardCharsets.UTF_8))
            } catch (e: GeneralSecurityException) {
                throw CorruptionException("Failed to decrypt Drive credential vault", e)
            } catch (e: Exception) {
                throw CorruptionException("Failed to decode Drive credential vault", e)
            }
        }

        override suspend fun writeTo(t: DriveVaultState, output: OutputStream) {
            val plainBytes = encodeState(t).toByteArray(StandardCharsets.UTF_8)
            streamingAead.newEncryptingStream(output, ASSOCIATED_DATA).use { encOut ->
                encOut.write(plainBytes)
            }
        }

        private fun encodeState(state: DriveVaultState): String {
            val array = JSONArray()
            for (record in state.accounts.values) {
                array.put(
                    JSONObject().apply {
                        put("accountUuid", record.accountUuid)
                        put("displayName", record.displayName)
                        put("email", record.email)
                        put("clientId", record.clientId)
                        put("clientSecret", record.clientSecret)
                        put("accessToken", record.accessToken)
                        put("refreshToken", record.refreshToken)
                        put("expiresAtMillis", record.expiresAtMillis)
                        put("reauthRequired", record.reauthRequired)
                    }
                )
            }
            return JSONObject().put("accounts", array).toString()
        }

        private fun decodeState(jsonText: String): DriveVaultState {
            val root = JSONObject(jsonText)
            val array = root.optJSONArray("accounts") ?: return DriveVaultState()
            val map = linkedMapOf<String, DriveAccountRecord>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val uuid = obj.optString("accountUuid", "")
                if (uuid.isEmpty()) continue
                map[uuid] = DriveAccountRecord(
                    accountUuid = uuid,
                    displayName = obj.optString("displayName", ""),
                    email = obj.optString("email", ""),
                    clientId = obj.optString("clientId", ""),
                    clientSecret = obj.optString("clientSecret", ""),
                    accessToken = obj.optString("accessToken", ""),
                    refreshToken = obj.optString("refreshToken", ""),
                    expiresAtMillis = obj.optLong("expiresAtMillis", 0L),
                    reauthRequired = obj.optBoolean("reauthRequired", false)
                )
            }
            return DriveVaultState(map)
        }
    }

    companion object {
        private const val KEYSET_NAME = "gdrive_master_keyset"
        private const val KEYSET_PREFS = "gdrive_tink_keyset_prefs"
        private const val MASTER_KEY_URI = "android-keystore://gdrive_master_key"
        private const val VAULT_FILE_NAME = "datastore/gdrive_vault.pb"
        private val ASSOCIATED_DATA = "lightning_files_gdrive_vault_v1".toByteArray(StandardCharsets.UTF_8)

        @Volatile
        private var instance: DriveCredentialVault? = null

        fun getInstance(context: Context): DriveCredentialVault {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
        }

        private fun create(appContext: Context): DriveCredentialVault {
            StreamingAeadConfig.register()
            val keysetHandle = try {
                buildKeysetHandle(appContext)
            } catch (_: GeneralSecurityException) {
                appContext.getSharedPreferences(KEYSET_PREFS, Context.MODE_PRIVATE)
                    .edit().clear().apply()
                File(appContext.filesDir, VAULT_FILE_NAME).delete()
                buildKeysetHandle(appContext)
            }
            val streamingAead = keysetHandle.getPrimitive(StreamingAead::class.java)
            val vaultFile = File(appContext.filesDir, VAULT_FILE_NAME).apply {
                parentFile?.mkdirs()
            }
            val dataStore = DataStoreFactory.create(
                serializer = TinkVaultSerializer(streamingAead),
                produceFile = { vaultFile }
            )
            return DriveCredentialVault(dataStore, vaultFile)
        }

        private fun buildKeysetHandle(appContext: Context) =
            AndroidKeysetManager.Builder()
                .withSharedPref(appContext, KEYSET_NAME, KEYSET_PREFS)
                .withKeyTemplate(AesGcmHkdfStreamingKeyManager.aes256GcmHkdf4KBTemplate())
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
                .keysetHandle
    }
}

class DriveTokenAuthenticator(
    private val accountUuid: String,
    private val store: DriveAccountStore,
    private val refreshClient: OkHttpClient = OkHttpClient(),
    private val tokenEndpoint: String = "https://oauth2.googleapis.com/token"
) : Authenticator {
    private val refreshMutex = Mutex()

    override fun authenticate(route: Route?, response: Response): Request? {
        if (responseCount(response) >= 2) {
            return null
        }
        val failedAuthHeader = response.request.header("Authorization")
        val newToken = runBlocking {
            refreshMutex.withLock {
                val account = store.getAccount(accountUuid) ?: return@withLock null
                if (account.reauthRequired || account.refreshToken.isBlank()) {
                    return@withLock null
                }
                val currentBearer = "Bearer ${account.accessToken}"
                if (account.accessToken.isNotBlank() && failedAuthHeader != currentBearer) {
                    return@withLock account.accessToken
                }
                refreshAccessTokenLocked(account)
            }
        } ?: return null

        return response.request.newBuilder()
            .header("Authorization", "Bearer $newToken")
            .build()
    }

    fun refreshAfterUnauthorized(failedAccessToken: String): String? = runBlocking {
        refreshMutex.withLock {
            val account = store.getAccount(accountUuid) ?: return@withLock null
            if (account.reauthRequired || account.refreshToken.isBlank()) {
                return@withLock null
            }
            if (account.accessToken.isNotBlank() && account.accessToken != failedAccessToken) {
                return@withLock account.accessToken
            }
            refreshAccessTokenWithUrlConnection(account)
        }
    }

    private suspend fun refreshAccessTokenWithUrlConnection(account: DriveAccountRecord): String? {
        return try {
            val url = java.net.URL(tokenEndpoint)
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val bodyStr = listOf(
                "client_id" to account.clientId,
                "client_secret" to account.clientSecret,
                "refresh_token" to account.refreshToken,
                "grant_type" to "refresh_token"
            ).joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
            conn.outputStream.use { it.write(bodyStr.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respBody = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                if (code == 400 && respBody.contains("invalid_grant", ignoreCase = true)) {
                    store.markReauthRequired(accountUuid)
                }
                return null
            }
            val json = JSONObject(respBody)
            val accessToken = json.getString("access_token")
            val expiresIn = json.optLong("expires_in", 3600L)
            val newRefreshToken = json.optString("refresh_token", "").ifBlank {
                account.refreshToken
            }
            store.saveAccount(
                account.copy(
                    accessToken = accessToken,
                    refreshToken = newRefreshToken,
                    expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000L,
                    reauthRequired = false
                )
            )
            accessToken
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun refreshAccessTokenLocked(account: DriveAccountRecord): String? {
        val form = FormBody.Builder()
            .add("client_id", account.clientId)
            .add("client_secret", account.clientSecret)
            .add("refresh_token", account.refreshToken)
            .add("grant_type", "refresh_token")
            .build()
        val request = Request.Builder().url(tokenEndpoint).post(form).build()
        return try {
            refreshClient.newCall(request).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    if (resp.code == 400 && body.contains("invalid_grant", ignoreCase = true)) {
                        store.markReauthRequired(accountUuid)
                    }
                    return null
                }
                val json = JSONObject(body)
                val accessToken = json.getString("access_token")
                val expiresIn = json.optLong("expires_in", 3600L)
                val newRefreshToken = json.optString("refresh_token", "").ifBlank {
                    account.refreshToken
                }
                store.saveAccount(
                    account.copy(
                        accessToken = accessToken,
                        refreshToken = newRefreshToken,
                        expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000L,
                        reauthRequired = false
                    )
                )
                accessToken
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun responseCount(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }
}
