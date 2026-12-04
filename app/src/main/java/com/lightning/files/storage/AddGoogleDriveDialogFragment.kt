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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import com.lightning.files.databinding.AddGoogleDriveDialogBinding
import com.lightning.files.provider.gdrive.DriveAccountRecord
import com.lightning.files.provider.gdrive.DriveCacheDatabase
import com.lightning.files.provider.gdrive.DriveCredentialVault
import com.lightning.files.provider.gdrive.DriveOAuthCredentialsParser
import com.lightning.files.provider.gdrive.LoopbackOAuthHelper
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.finish
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import java.util.UUID

class AddGoogleDriveDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private lateinit var binding: AddGoogleDriveDialogBinding
    private var savedClientSecret: String? = null

    private val openJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { importCredentialsJson(it) }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        binding = AddGoogleDriveDialogBinding.inflate(requireContext().layoutInflater)

        binding.importJsonButton.setOnClickListener {
            openJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }
        binding.quickStepsToggleButton.setOnClickListener {
            binding.quickStepsCard.isVisible = !binding.quickStepsCard.isVisible
        }
        binding.openAuthPlatformButton.setOnClickListener {
            LoopbackOAuthHelper.launchBrowser(
                requireContext(),
                LoopbackOAuthHelper.GOOGLE_AUTH_PLATFORM_URL
            )
        }
        binding.enableDriveApiButton.setOnClickListener {
            LoopbackOAuthHelper.launchBrowser(
                requireContext(),
                LoopbackOAuthHelper.GOOGLE_DRIVE_API_URL
            )
        }

        binding.clientIdEdit.doAfterTextChanged { updateSignInEnabled() }
        binding.clientSecretEdit.doAfterTextChanged { updateSignInEnabled() }

        val existing = args.storage
        if (existing != null) {
            lifecycleScope.launch {
                val record = withContext(Dispatchers.IO) {
                    DriveCredentialVault.getInstance(requireContext())
                        .getAccount(existing.accountUuid)
                }
                if (record != null && isAdded) {
                    binding.clientIdEdit.setText(record.clientId)
                    savedClientSecret = record.clientSecret.takeIf { it.isNotBlank() }
                    if (savedClientSecret != null) {
                        binding.clientSecretLayout.helperText =
                            getString(R.string.gdrive_client_secret_saved_helper)
                    }
                    updateSignInEnabled()
                }
            }
        }

        val builder = MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(
                if (existing != null) {
                    R.string.gdrive_edit_title
                } else {
                    R.string.storage_add_storage_google_drive
                }
            )
            .setView(binding.root)
            .setPositiveButton(R.string.gdrive_sign_in_button, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }

        if (existing != null) {
            builder.setNeutralButton(R.string.remove) { _, _ ->
                removeAccount(existing)
            }
        }

        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            updateSignInEnabled()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                startSignIn()
            }
        }
        return dialog
    }

    private fun importCredentialsJson(uri: Uri) {
        lifecycleScope.launch {
            try {
                val jsonText = withContext(Dispatchers.IO) {
                    requireContext().contentResolver.openInputStream(uri)
                        ?.bufferedReader()
                        ?.use { it.readText() }
                        ?: throw IllegalStateException("Unable to read selected file")
                }
                val creds = DriveOAuthCredentialsParser.parse(jsonText)
                binding.clientIdEdit.setText(creds.clientId)
                binding.clientSecretEdit.setText(creds.clientSecret)
                binding.clientIdLayout.error = null
                binding.clientSecretLayout.error = null
                updateSignInEnabled()
                showToast(R.string.gdrive_import_credentials_success)
            } catch (e: Exception) {
                showToast(e.localizedMessage ?: getString(R.string.gdrive_import_credentials_error))
            }
        }
    }

    private fun updateSignInEnabled() {
        val clientId = binding.clientIdEdit.text?.toString().orEmpty().trim()
        val enteredSecret = binding.clientSecretEdit.text?.toString().orEmpty().trim()
        val effectiveSecret = enteredSecret.ifEmpty { savedClientSecret.orEmpty() }
        val idValid = DriveOAuthCredentialsParser.isValidClientId(clientId)
        val secretValid = DriveOAuthCredentialsParser.isValidClientSecret(effectiveSecret)
        binding.clientIdLayout.error = if (clientId.isNotEmpty() && !idValid) {
            getString(R.string.gdrive_client_id_error)
        } else {
            null
        }
        binding.clientSecretLayout.error = if (enteredSecret.isNotEmpty() &&
            !DriveOAuthCredentialsParser.isValidClientSecret(enteredSecret)
        ) {
            getString(R.string.gdrive_client_secret_error)
        } else {
            null
        }
        (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
            idValid && secretValid
    }

    private fun startSignIn() {
        val clientId = binding.clientIdEdit.text?.toString().orEmpty().trim()
        val enteredSecret = binding.clientSecretEdit.text?.toString().orEmpty().trim()
        val clientSecret = enteredSecret.ifEmpty { savedClientSecret.orEmpty() }
        if (!DriveOAuthCredentialsParser.isValidClientId(clientId) ||
            !DriveOAuthCredentialsParser.isValidClientSecret(clientSecret)
        ) {
            updateSignInEnabled()
            return
        }

        val alertDialog = dialog as? AlertDialog
        alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        binding.statusErrorText.isVisible = false
        binding.statusErrorText.text = null
        binding.progress.isVisible = true
        val appContext = requireContext().applicationContext
        val hostActivity = activity

        lifecycleScope.launch {
            try {
                val session = LoopbackOAuthHelper.awaitLoopbackCallback(
                    context = requireContext(),
                    clientId = clientId
                )
                // Android blocks network access for backgrounded apps (APP_BACKGROUND);
                // wait until Lightning Files returns to foreground before exchanging the code.
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                val authResult = LoopbackOAuthHelper.completeTokenExchange(
                    session = session,
                    clientId = clientId,
                    clientSecret = clientSecret
                )
                val existing = args.storage
                val accountUuid = existing?.accountUuid ?: UUID.randomUUID().toString()
                val record = DriveAccountRecord(
                    accountUuid = accountUuid,
                    displayName = authResult.displayName,
                    email = authResult.email,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    accessToken = authResult.accessToken,
                    refreshToken = authResult.refreshToken,
                    expiresAtMillis = authResult.expiresAtMillis,
                    reauthRequired = false
                )
                withContext(Dispatchers.IO) {
                    DriveCredentialVault.getInstance(appContext).saveAccount(record)
                }
                val storage = GoogleDriveStorage(
                    id = existing?.id,
                    customName = existing?.customName ?: authResult.email,
                    accountUuid = accountUuid,
                    email = authResult.email
                )
                Storages.addOrReplace(storage)
                if (isAdded) {
                    showToast(R.string.gdrive_sign_in_success)
                    dismissAllowingStateLoss()
                    finish()
                } else {
                    hostActivity?.finish()
                }
            } catch (e: Exception) {
                if (isAdded) {
                    binding.progress.isVisible = false
                    alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    val message = e.localizedMessage ?: getString(R.string.gdrive_sign_in_error)
                    binding.statusErrorText.text = message
                    binding.statusErrorText.isVisible = true
                    showToast(message)
                }
            }
        }
    }

    private fun removeAccount(storage: GoogleDriveStorage) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DriveCredentialVault.getInstance(requireContext())
                    .removeAccount(storage.accountUuid)
                val dao = DriveCacheDatabase.getInstance(requireContext()).driveFileDao()
                dao.deleteAccountFiles(storage.accountUuid)
                dao.deleteAccountState(storage.accountUuid)
            }
            Storages.remove(storage)
            finish()
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        finish()
    }

    @Parcelize
    class Args(val storage: GoogleDriveStorage? = null) : ParcelableArgs
}
