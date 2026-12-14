/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.storage

import android.app.Dialog
import android.content.DialogInterface
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import com.lightning.files.databinding.CloudBackupDialogBinding
import com.lightning.files.provider.cloud.core.CloudAccountRecord
import com.lightning.files.provider.cloud.core.CloudBackupCrypto
import com.lightning.files.provider.cloud.core.CloudCredentialVault
import com.lightning.files.provider.cloud.core.CloudProviderType
import com.lightning.files.provider.gdrive.DriveAccountRecord
import com.lightning.files.provider.gdrive.DriveCredentialVault
import com.lightning.files.util.finish
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets

class CloudBackupDialogFragment : AppCompatDialogFragment() {
    private lateinit var binding: CloudBackupDialogBinding

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        uri?.let { performExport(it) }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { performImport(it) }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        binding = CloudBackupDialogBinding.inflate(requireContext().layoutInflater)
        val dialog = MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.cloud_backup_menu_item)
            .setView(binding.root)
            .setPositiveButton(R.string.cloud_backup_export, null)
            .setNeutralButton(R.string.cloud_backup_import, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            dialog.getButton(Dialog.BUTTON_POSITIVE).setOnClickListener {
                if (binding.passphraseEdit.text?.toString().orEmpty().length < 6) {
                    binding.passphraseLayout.error = getString(R.string.cloud_backup_passphrase_hint)
                    return@setOnClickListener
                }
                binding.passphraseLayout.error = null
                exportLauncher.launch("lightning_cloud_backup.json")
            }
            dialog.getButton(Dialog.BUTTON_NEUTRAL).setOnClickListener {
                if (binding.passphraseEdit.text?.toString().orEmpty().length < 6) {
                    binding.passphraseLayout.error = getString(R.string.cloud_backup_passphrase_hint)
                    return@setOnClickListener
                }
                binding.passphraseLayout.error = null
                importLauncher.launch(arrayOf("application/json", "*/*"))
            }
        }
        return dialog
    }

    private fun performExport(uri: Uri) {
        val passphrase = binding.passphraseEdit.text?.toString().orEmpty()
        val includeTokens = binding.includeTokensCheckbox.isChecked
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    val cloudAccounts = CloudCredentialVault.getInstance(appContext).listAccounts()
                    val gdriveAccounts = DriveCredentialVault.getInstance(appContext).listAccounts().map {
                        CloudAccountRecord(
                            accountUuid = it.accountUuid,
                            providerType = CloudProviderType.GDRIVE,
                            displayName = it.displayName,
                            email = it.email,
                            clientId = it.clientId,
                            clientSecret = it.clientSecret,
                            accessToken = it.accessToken,
                            refreshToken = it.refreshToken,
                            expiresAtMillis = it.expiresAtMillis,
                            reauthRequired = it.reauthRequired
                        )
                    }
                    CloudBackupCrypto.encryptAccounts(
                        records = cloudAccounts + gdriveAccounts,
                        passphrase = passphrase,
                        includeRefreshTokens = includeTokens
                    )
                }
                withContext(Dispatchers.IO) {
                    appContext.contentResolver.openOutputStream(uri)?.use {
                        it.write(json.toByteArray(StandardCharsets.UTF_8))
                    }
                }
                if (isAdded) {
                    showToast(R.string.cloud_backup_export_success)
                    finish()
                }
            } catch (e: Exception) {
                if (isAdded) showToast(e.localizedMessage ?: "Export failed")
            }
        }
    }

    private fun performImport(uri: Uri) {
        val passphrase = binding.passphraseEdit.text?.toString().orEmpty()
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            try {
                val records = withContext(Dispatchers.IO) {
                    val text = appContext.contentResolver.openInputStream(uri)?.bufferedReader()
                        ?.use { it.readText() }
                        ?: throw IllegalStateException("Unable to read backup file")
                    val decrypted = CloudBackupCrypto.decryptAccounts(text, passphrase)
                    val cloudVault = CloudCredentialVault.getInstance(appContext)
                    val gdriveVault = DriveCredentialVault.getInstance(appContext)
                    for (rec in decrypted) {
                        if (rec.providerType == CloudProviderType.GDRIVE) {
                            gdriveVault.saveAccount(
                                DriveAccountRecord(
                                    accountUuid = rec.accountUuid,
                                    displayName = rec.displayName,
                                    email = rec.email,
                                    clientId = rec.clientId,
                                    clientSecret = rec.clientSecret,
                                    accessToken = rec.accessToken,
                                    refreshToken = rec.refreshToken,
                                    expiresAtMillis = rec.expiresAtMillis,
                                    reauthRequired = rec.reauthRequired
                                )
                            )
                        } else {
                            cloudVault.saveAccount(rec)
                        }
                    }
                    decrypted
                }
                for (rec in records) {
                    val storage: Storage? = when (rec.providerType) {
                        CloudProviderType.GDRIVE -> GoogleDriveStorage(
                            null, rec.email.ifBlank { rec.displayName }, rec.accountUuid, rec.email
                        )
                        CloudProviderType.S3 -> S3Storage(
                            null, rec.displayName.ifBlank { rec.bucket }, rec.accountUuid, rec.bucket, "S3"
                        )
                        CloudProviderType.DROPBOX -> DropboxStorage(
                            null, rec.email.ifBlank { rec.displayName }, rec.accountUuid, rec.email
                        )
                        CloudProviderType.ONEDRIVE -> OneDriveStorage(
                            null, rec.email.ifBlank { rec.displayName }, rec.accountUuid, rec.email
                        )
                        CloudProviderType.TELEGRAM -> TelegramStorage(
                            null, rec.displayName, rec.accountUuid, rec.displayName.ifBlank { rec.email }
                        )
                        CloudProviderType.WEBDAV_PRESET -> null
                    }
                    if (storage != null) Storages.addOrReplace(storage)
                }
                if (isAdded) {
                    showToast(R.string.cloud_backup_import_success)
                    finish()
                }
            } catch (e: Exception) {
                if (isAdded) showToast(e.localizedMessage ?: "Import failed")
            }
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        finish()
    }
}
