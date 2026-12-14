/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.cloud.core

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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class CloudProviderType {
    GDRIVE,
    S3,
    DROPBOX,
    ONEDRIVE,
    WEBDAV_PRESET,
    TELEGRAM
}

data class CloudAccountRecord(
    val accountUuid: String,
    val providerType: CloudProviderType,
    val displayName: String,
    val email: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtMillis: Long = 0L,
    val endpointUrl: String = "",
    val region: String = "",
    val bucket: String = "",
    val extraJson: String = "",
    val reauthRequired: Boolean = false
)

data class CloudVaultState(
    val accounts: Map<String, CloudAccountRecord> = emptyMap()
)

interface CloudAccountStore {
    suspend fun getAccount(accountUuid: String): CloudAccountRecord?
    suspend fun saveAccount(record: CloudAccountRecord)
    suspend fun removeAccount(accountUuid: String)
    suspend fun markReauthRequired(accountUuid: String)
    suspend fun listAccounts(providerType: CloudProviderType? = null): List<CloudAccountRecord>
}

class CloudCredentialVault private constructor(
    private val dataStore: DataStore<CloudVaultState>,
    private val vaultFile: File
) : CloudAccountStore {

    override suspend fun getAccount(accountUuid: String): CloudAccountRecord? =
        readStateSafe().accounts[accountUuid]

    override suspend fun saveAccount(record: CloudAccountRecord) {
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

    override suspend fun listAccounts(providerType: CloudProviderType?): List<CloudAccountRecord> {
        val all = readStateSafe().accounts.values
        return if (providerType == null) all.toList() else all.filter { it.providerType == providerType }
    }

    private suspend fun readStateSafe(): CloudVaultState =
        try {
            dataStore.data.first()
        } catch (_: GeneralSecurityException) {
            runCatching { vaultFile.delete() }
            CloudVaultState()
        } catch (_: CorruptionException) {
            runCatching { vaultFile.delete() }
            CloudVaultState()
        }

    private suspend fun updateStateSafe(transform: (CloudVaultState) -> CloudVaultState) {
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

    private class TinkCloudVaultSerializer(
        private val streamingAead: StreamingAead
    ) : Serializer<CloudVaultState> {
        override val defaultValue: CloudVaultState = CloudVaultState()

        override suspend fun readFrom(input: InputStream): CloudVaultState {
            val bytes = input.readBytes()
            if (bytes.isEmpty()) return defaultValue
            return try {
                val decrypted = streamingAead.newDecryptingStream(
                    bytes.inputStream(), ASSOCIATED_DATA
                ).use { it.readBytes() }
                decodeState(String(decrypted, StandardCharsets.UTF_8))
            } catch (e: GeneralSecurityException) {
                throw CorruptionException("Failed to decrypt cloud credential vault", e)
            } catch (e: Exception) {
                throw CorruptionException("Failed to decode cloud credential vault", e)
            }
        }

        override suspend fun writeTo(t: CloudVaultState, output: OutputStream) {
            val plainBytes = encodeState(t).toByteArray(StandardCharsets.UTF_8)
            streamingAead.newEncryptingStream(output, ASSOCIATED_DATA).use { encOut ->
                encOut.write(plainBytes)
            }
        }

        private fun encodeState(state: CloudVaultState): String {
            val array = JSONArray()
            for (record in state.accounts.values) {
                array.put(record.toJson(includeTokens = true))
            }
            return JSONObject().put("accounts", array).toString()
        }

        private fun decodeState(jsonText: String): CloudVaultState {
            val root = JSONObject(jsonText)
            val array = root.optJSONArray("accounts") ?: return CloudVaultState()
            val map = linkedMapOf<String, CloudAccountRecord>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val record = obj.toCloudAccountRecord() ?: continue
                map[record.accountUuid] = record
            }
            return CloudVaultState(map)
        }
    }

    companion object {
        private const val KEYSET_NAME = "cloud_master_keyset"
        private const val KEYSET_PREFS = "cloud_tink_keyset_prefs"
        private const val MASTER_KEY_URI = "android-keystore://cloud_master_key"
        private const val VAULT_FILE_NAME = "datastore/cloud_vault.pb"
        private val ASSOCIATED_DATA = "lightning_files_cloud_vault_v1".toByteArray(StandardCharsets.UTF_8)

        @Volatile
        private var instance: CloudCredentialVault? = null

        fun getInstance(context: Context): CloudCredentialVault {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
        }

        private fun create(appContext: Context): CloudCredentialVault {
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
                serializer = TinkCloudVaultSerializer(streamingAead),
                produceFile = { vaultFile }
            )
            return CloudCredentialVault(dataStore, vaultFile)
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

class CloudTokenRefresher(
    private val accountUuid: String,
    private val store: CloudAccountStore,
    private val tokenEndpoint: String,
    private val includeClientSecret: Boolean = false
) {
    private val mutex = Mutex()

    fun refreshAfterUnauthorized(failedAccessToken: String): String? = runBlocking {
        mutex.withLock {
            val account = store.getAccount(accountUuid) ?: return@withLock null
            if (account.reauthRequired || account.refreshToken.isBlank()) {
                return@withLock null
            }
            if (account.accessToken.isNotBlank() && account.accessToken != failedAccessToken) {
                return@withLock account.accessToken
            }
            refreshLocked(account)
        }
    }

    private suspend fun refreshLocked(account: CloudAccountRecord): String? {
        return try {
            val params = buildList {
                add("client_id" to account.clientId)
                if (includeClientSecret && account.clientSecret.isNotBlank()) {
                    add("client_secret" to account.clientSecret)
                }
                add("refresh_token" to account.refreshToken)
                add("grant_type" to "refresh_token")
            }
            val formBody = params.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }.toByteArray(StandardCharsets.UTF_8)
            val resp = CloudHttpClient.execute(
                urlString = tokenEndpoint,
                method = "POST",
                bodyBytes = formBody,
                contentType = "application/x-www-form-urlencoded"
            )
            val body = resp.bodyString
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
        } catch (_: Exception) {
            null
        }
    }
}

internal fun CloudAccountRecord.toJson(includeTokens: Boolean): JSONObject = JSONObject().apply {
    put("accountUuid", accountUuid)
    put("providerType", providerType.name)
    put("displayName", displayName)
    put("email", email)
    put("clientId", clientId)
    put("clientSecret", clientSecret)
    put("endpointUrl", endpointUrl)
    put("region", region)
    put("bucket", bucket)
    put("extraJson", extraJson)
    if (includeTokens) {
        put("accessToken", accessToken)
        put("refreshToken", refreshToken)
        put("expiresAtMillis", expiresAtMillis)
        put("reauthRequired", reauthRequired)
    }
}

internal fun JSONObject.toCloudAccountRecord(): CloudAccountRecord? {
    val uuid = optString("accountUuid", "")
    if (uuid.isEmpty()) return null
    val providerName = optString("providerType", CloudProviderType.GDRIVE.name)
    val provider = runCatching { CloudProviderType.valueOf(providerName) }
        .getOrDefault(CloudProviderType.GDRIVE)
    return CloudAccountRecord(
        accountUuid = uuid,
        providerType = provider,
        displayName = optString("displayName", ""),
        email = optString("email", ""),
        clientId = optString("clientId", ""),
        clientSecret = optString("clientSecret", ""),
        accessToken = optString("accessToken", ""),
        refreshToken = optString("refreshToken", ""),
        expiresAtMillis = optLong("expiresAtMillis", 0L),
        endpointUrl = optString("endpointUrl", ""),
        region = optString("region", ""),
        bucket = optString("bucket", ""),
        extraJson = optString("extraJson", ""),
        reauthRequired = optBoolean("reauthRequired", false)
    )
}

/**
 * Passphrase-encrypted cloud account export/import (PBKDF2-HMAC-SHA256 + AES-256-GCM)
 * for clean ROM flashes. OAuth refresh_token export is opt-in (false by default).
 */
object CloudBackupCrypto {
    private const val PBKDF2_ITERATIONS = 120_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private val random = SecureRandom()

    fun encryptAccounts(
        records: List<CloudAccountRecord>,
        passphrase: String,
        includeRefreshTokens: Boolean = false
    ): String {
        require(passphrase.length >= 6) { "Passphrase must be at least 6 characters" }
        val payload = JSONObject().apply {
            put("version", 1)
            put("includeRefreshTokens", includeRefreshTokens)
            val arr = JSONArray()
            for (r in records) {
                val obj = r.toJson(includeTokens = false)
                if (includeRefreshTokens && r.refreshToken.isNotBlank()) {
                    obj.put("refreshToken", r.refreshToken)
                }
                arr.put(obj)
            }
            put("accounts", arr)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        val cipherBytes = cipher.doFinal(payload)
        val b64 = Base64.getEncoder()
        return JSONObject().apply {
            put("format", "lightning_cloud_backup_v1")
            put("kdf", "PBKDF2WithHmacSHA256")
            put("iterations", PBKDF2_ITERATIONS)
            put("salt", b64.encodeToString(salt))
            put("iv", b64.encodeToString(iv))
            put("ciphertext", b64.encodeToString(cipherBytes))
        }.toString(2)
    }

    fun decryptAccounts(backupJson: String, passphrase: String): List<CloudAccountRecord> {
        val root = JSONObject(backupJson)
        require(root.optString("format") == "lightning_cloud_backup_v1") {
            "Unsupported backup format"
        }
        val b64 = Base64.getDecoder()
        val salt = b64.decode(root.getString("salt"))
        val iv = b64.decode(root.getString("iv"))
        val ciphertext = b64.decode(root.getString("ciphertext"))
        val iterations = root.optInt("iterations", PBKDF2_ITERATIONS)
        val key = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        val plainBytes = cipher.doFinal(ciphertext)
        val payload = JSONObject(String(plainBytes, StandardCharsets.UTF_8))
        val arr = payload.optJSONArray("accounts") ?: return emptyList()
        val result = mutableListOf<CloudAccountRecord>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rec = obj.toCloudAccountRecord() ?: continue
            result += rec.copy(
                reauthRequired = rec.providerType in setOf(
                    CloudProviderType.GDRIVE,
                    CloudProviderType.DROPBOX,
                    CloudProviderType.ONEDRIVE
                ) && rec.refreshToken.isBlank()
            )
        }
        return result
    }

    private fun deriveKey(
        passphrase: String,
        salt: ByteArray,
        iterations: Int = PBKDF2_ITERATIONS
    ): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val encoded = factory.generateSecret(spec).encoded
        return SecretKeySpec(encoded, "AES")
    }
}
