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
import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import com.lightning.files.databinding.AddDropboxDialogBinding
import com.lightning.files.provider.cloud.core.CloudAccountRecord
import com.lightning.files.provider.cloud.core.CloudCacheDatabase
import com.lightning.files.provider.cloud.core.CloudCredentialVault
import com.lightning.files.provider.cloud.core.CloudLoopbackOAuthHelper
import com.lightning.files.provider.cloud.core.CloudProviderType
import com.lightning.files.provider.dropbox.DropboxClient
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
import java.net.URLEncoder
import java.util.UUID

class AddDropboxDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private lateinit var binding: AddDropboxDialogBinding

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        binding = AddDropboxDialogBinding.inflate(requireContext().layoutInflater)

        binding.dropboxGuideToggleButton.setOnClickListener {
            binding.dropboxGuideCard.isVisible = !binding.dropboxGuideCard.isVisible
        }
        binding.openDropboxConsoleButton.setOnClickListener {
            CloudLoopbackOAuthHelper.launchBrowser(requireContext(), "https://www.dropbox.com/developers/apps")
        }
        binding.appKeyEdit.doAfterTextChanged { updateSignInEnabled() }
        binding.accessTokenEdit.doAfterTextChanged { updateSignInEnabled() }

        val existing = args.storage
        if (existing != null) {
            lifecycleScope.launch {
                val rec = withContext(Dispatchers.IO) {
                    CloudCredentialVault.getInstance(requireContext()).getAccount(existing.accountUuid)
                }
                if (rec != null && isAdded) {
                    binding.appKeyEdit.setText(rec.clientId)
                    updateSignInEnabled()
                }
            }
        }

        val builder = MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.storage_add_storage_dropbox)
            .setView(binding.root)
            .setPositiveButton(R.string.dropbox_sign_in_button, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }

        if (existing != null) {
            builder.setNeutralButton(R.string.remove) { _, _ -> removeAccount(existing) }
        }

        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            updateSignInEnabled()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { startSignIn() }
        }
        return dialog
    }

    private fun updateSignInEnabled() {
        val key = binding.appKeyEdit.text?.toString().orEmpty().trim()
        val token = binding.accessTokenEdit.text?.toString().orEmpty().trim()
        val btn = (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)
        btn?.isEnabled = (key.length >= 6 && !key.contains(' ')) || token.length >= 16
        btn?.setText(
            if (token.length >= 16) R.string.dropbox_connect_button else R.string.dropbox_sign_in_button
        )
    }

    private fun startSignIn() {
        val appKey = binding.appKeyEdit.text?.toString().orEmpty().trim()
        val manualToken = binding.accessTokenEdit.text?.toString().orEmpty().trim()
        val alertDialog = dialog as? AlertDialog
        alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        binding.statusErrorText.isVisible = false
        binding.progress.isVisible = true
        val appContext = requireContext().applicationContext

        lifecycleScope.launch {
            try {
                val accessToken: String
                val refreshToken: String
                val expiresAtMillis: Long
                if (manualToken.length >= 16) {
                    accessToken = manualToken
                    refreshToken = ""
                    expiresAtMillis = System.currentTimeMillis() + 4 * 3600_000L
                } else {
                    val session = CloudLoopbackOAuthHelper.awaitLoopbackCallback(
                        context = requireContext(),
                        preferredPort = 53682
                    ) { redirectUri, challenge, state ->
                        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
                        "${DropboxClient.AUTH_ENDPOINT}?" +
                            "client_id=${enc(appKey)}" +
                            "&redirect_uri=${enc(redirectUri)}" +
                            "&response_type=code" +
                            "&token_access_type=offline" +
                            "&code_challenge=${enc(challenge)}" +
                            "&code_challenge_method=S256" +
                            "&state=${enc(state)}"
                    }
                    lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                    val tokens = CloudLoopbackOAuthHelper.exchangeCodeForTokens(
                        tokenEndpoint = DropboxClient.TOKEN_ENDPOINT,
                        clientId = appKey,
                        session = session
                    )
                    accessToken = tokens.accessToken
                    refreshToken = tokens.refreshToken
                    expiresAtMillis = tokens.expiresAtMillis
                }
                val (email, displayName) = withContext(Dispatchers.IO) {
                    DropboxClient.fetchAccountEmail(accessToken)
                }
                val existing = args.storage
                val accountUuid = existing?.accountUuid ?: UUID.randomUUID().toString()
                val record = CloudAccountRecord(
                    accountUuid = accountUuid,
                    providerType = CloudProviderType.DROPBOX,
                    displayName = displayName,
                    email = email,
                    clientId = appKey,
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    expiresAtMillis = expiresAtMillis
                )
                withContext(Dispatchers.IO) {
                    CloudCredentialVault.getInstance(appContext).saveAccount(record)
                }
                val storage = DropboxStorage(
                    id = existing?.id,
                    customName = existing?.customName ?: email,
                    accountUuid = accountUuid,
                    email = email
                )
                Storages.addOrReplace(storage)
                if (isAdded) {
                    showToast(R.string.dropbox_sign_in_success)
                    dismissAllowingStateLoss()
                    finish()
                }
            } catch (e: Exception) {
                if (isAdded) {
                    binding.progress.isVisible = false
                    alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    val msg = e.localizedMessage ?: getString(R.string.dropbox_sign_in_error)
                    binding.statusErrorText.text = msg
                    binding.statusErrorText.isVisible = true
                    showToast(msg)
                }
            }
        }
    }

    private fun removeAccount(storage: DropboxStorage) {
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                CloudCredentialVault.getInstance(appContext).removeAccount(storage.accountUuid)
                CloudCacheDatabase.getInstance(appContext).deleteAccount(DropboxClient.PROVIDER_KEY, storage.accountUuid)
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
    class Args(val storage: DropboxStorage? = null) : ParcelableArgs
}
