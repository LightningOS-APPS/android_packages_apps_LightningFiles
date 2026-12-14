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
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import com.lightning.files.databinding.AddTelegramDialogBinding
import com.lightning.files.provider.cloud.core.CloudAccountRecord
import com.lightning.files.provider.cloud.core.CloudCacheDatabase
import com.lightning.files.provider.cloud.core.CloudCredentialVault
import com.lightning.files.provider.cloud.core.CloudLoopbackOAuthHelper
import com.lightning.files.provider.cloud.core.CloudProviderType
import com.lightning.files.provider.telegram.TelegramClient
import com.lightning.files.provider.telegram.TelegramFileSystemProvider
import com.lightning.files.provider.telegram.TelegramTdSession
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.finish
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.parcelize.Parcelize
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.UUID

class AddTelegramDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private lateinit var binding: AddTelegramDialogBinding

    private enum class Step { PHONE, CODE, PASSWORD }

    private var currentStep = Step.PHONE
    private var accountUuid: String = ""
    private var activeSession: TelegramTdSession? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        binding = AddTelegramDialogBinding.inflate(requireContext().layoutInflater)
        val existing = args.storage
        accountUuid = existing?.accountUuid ?: UUID.randomUUID().toString()

        binding.telegramGuideToggleButton.setOnClickListener {
            binding.telegramGuideCard.isVisible = !binding.telegramGuideCard.isVisible
        }
        binding.openMyTelegramButton.setOnClickListener {
            CloudLoopbackOAuthHelper.launchBrowser(requireContext(), "https://my.telegram.org")
        }

        val watcher = { _: Any? -> updateButtonState() }
        binding.apiIdEdit.doAfterTextChanged(watcher)
        binding.apiHashEdit.doAfterTextChanged(watcher)
        binding.phoneEdit.doAfterTextChanged(watcher)
        binding.codeEdit.doAfterTextChanged(watcher)
        binding.passwordEdit.doAfterTextChanged(watcher)

        if (existing != null) {
            lifecycleScope.launch {
                val rec = withContext(Dispatchers.IO) {
                    CloudCredentialVault.getInstance(requireContext()).getAccount(existing.accountUuid)
                }
                if (rec != null && isAdded) {
                    binding.apiIdEdit.setText(rec.clientId)
                    binding.apiHashEdit.setText(rec.clientSecret)
                    binding.phoneEdit.setText(rec.email)
                    updateButtonState()
                }
            }
        }

        val builder = MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.storage_add_storage_telegram)
            .setView(binding.root)
            .setPositiveButton(R.string.telegram_send_code, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }

        if (existing != null) {
            builder.setNeutralButton(R.string.remove) { _, _ -> removeAccount(existing) }
        }

        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            updateButtonState()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { onPrimaryClick() }
        }
        return dialog
    }

    private fun updateButtonState() {
        val alertDialog = dialog as? AlertDialog ?: return
        val positive = alertDialog.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
        val enabled = when (currentStep) {
            Step.PHONE -> {
                val apiId = binding.apiIdEdit.text?.toString()?.trim()?.toIntOrNull()
                val apiHash = binding.apiHashEdit.text?.toString()?.trim().orEmpty()
                val phone = binding.phoneEdit.text?.toString()?.trim().orEmpty()
                apiId != null && apiId > 0 && apiHash.length >= 16 && phone.length >= 6
            }
            Step.CODE -> binding.codeEdit.text?.toString()?.trim().orEmpty().length >= 3
            Step.PASSWORD -> binding.passwordEdit.text?.toString().orEmpty().isNotEmpty()
        }
        positive.isEnabled = enabled
    }

    private fun onPrimaryClick() {
        val alertDialog = dialog as? AlertDialog
        alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        binding.statusErrorText.isVisible = false
        binding.progress.isVisible = true

        val appContext = requireContext().applicationContext
        val apiId = binding.apiIdEdit.text?.toString()?.trim()?.toIntOrNull() ?: 0
        val apiHash = binding.apiHashEdit.text?.toString()?.trim().orEmpty()
        val phone = binding.phoneEdit.text?.toString()?.trim().orEmpty()

        lifecycleScope.launch {
            try {
                val session = withContext(Dispatchers.IO) {
                    TelegramTdSession.getOrCreate(appContext, accountUuid, apiId, apiHash)
                }
                activeSession = session

                when (currentStep) {
                    Step.PHONE -> {
                        val state = withContext(Dispatchers.IO) {
                            withTimeout(30_000L) {
                                session.authState.first {
                                    it is TdApi.AuthorizationStateWaitPhoneNumber ||
                                        it is TdApi.AuthorizationStateWaitCode ||
                                        it is TdApi.AuthorizationStateWaitPassword ||
                                        it is TdApi.AuthorizationStateReady
                                }
                            }
                        }
                        if (state is TdApi.AuthorizationStateWaitPhoneNumber) {
                            withContext(Dispatchers.IO) {
                                session.send(
                                    TdApi.SetAuthenticationPhoneNumber(
                                        phone,
                                        TdApi.PhoneNumberAuthenticationSettings(
                                            false, false, false, false, false, null, emptyArray()
                                        )
                                    )
                                )
                            }
                        }
                    }
                    Step.CODE -> {
                        val code = binding.codeEdit.text?.toString()?.trim().orEmpty()
                        withContext(Dispatchers.IO) {
                            session.send(TdApi.CheckAuthenticationCode(code))
                        }
                    }
                    Step.PASSWORD -> {
                        val password = binding.passwordEdit.text?.toString().orEmpty()
                        withContext(Dispatchers.IO) {
                            session.send(TdApi.CheckAuthenticationPassword(password))
                        }
                    }
                }

                val nextState = withContext(Dispatchers.IO) {
                    withTimeout(30_000L) {
                        session.authState.first {
                            it is TdApi.AuthorizationStateWaitCode ||
                                it is TdApi.AuthorizationStateWaitPassword ||
                                it is TdApi.AuthorizationStateReady
                        }
                    }
                }

                if (!isAdded) return@launch
                when (nextState) {
                    is TdApi.AuthorizationStateWaitCode -> {
                        currentStep = Step.CODE
                        binding.progress.isVisible = false
                        binding.apiIdLayout.isEnabled = false
                        binding.apiHashLayout.isEnabled = false
                        binding.phoneLayout.isEnabled = false
                        binding.codeLayout.isVisible = true
                        binding.codeEdit.requestFocus()
                        alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)
                            ?.setText(R.string.telegram_verify_code)
                        updateButtonState()
                    }
                    is TdApi.AuthorizationStateWaitPassword -> {
                        currentStep = Step.PASSWORD
                        binding.progress.isVisible = false
                        binding.codeLayout.isEnabled = false
                        binding.passwordLayout.isVisible = true
                        binding.passwordEdit.requestFocus()
                        alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)
                            ?.setText(R.string.telegram_verify_password)
                        updateButtonState()
                    }
                    is TdApi.AuthorizationStateReady -> {
                        finishLogin(appContext, session, apiId, apiHash, phone)
                    }
                }
            } catch (e: Exception) {
                if (isAdded) {
                    binding.progress.isVisible = false
                    updateButtonState()
                    val msg = e.localizedMessage ?: getString(R.string.telegram_sign_in_error)
                    binding.statusErrorText.text = msg
                    binding.statusErrorText.isVisible = true
                    showToast(msg)
                }
            }
        }
    }

    private suspend fun finishLogin(
        appContext: android.content.Context,
        session: TelegramTdSession,
        apiId: Int,
        apiHash: String,
        phoneInput: String
    ) {
        val existing = args.storage
        val (label, chatId) = withContext(Dispatchers.IO) {
            val me = session.send(TdApi.GetMe())
            val username = me.usernames?.activeUsernames?.firstOrNull()?.let { "@$it" }
            val fullName = listOf(me.firstName, me.lastName)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            val accountLabel = username ?: fullName.ifBlank { phoneInput }
            val draftRecord = CloudAccountRecord(
                accountUuid = accountUuid,
                providerType = CloudProviderType.TELEGRAM,
                displayName = accountLabel,
                email = me.phoneNumber.ifBlank { phoneInput },
                clientId = apiId.toString(),
                clientSecret = apiHash
            )
            CloudCredentialVault.getInstance(appContext).saveAccount(draftRecord)
            val resolvedChatId = TelegramClient(appContext, accountUuid)
                .resolveOrCreateDriveChat(session, draftRecord)
            accountLabel to resolvedChatId
        }
        val storage = TelegramStorage(
            id = existing?.id,
            customName = existing?.customName,
            accountUuid = accountUuid,
            accountLabel = label
        )
        Storages.addOrReplace(storage)
        if (isAdded) {
            showToast(R.string.telegram_sign_in_success)
            dismissAllowingStateLoss()
            finish()
        }
    }

    private fun removeAccount(storage: TelegramStorage) {
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                TelegramTdSession.closeSession(storage.accountUuid)
                TelegramFileSystemProvider.removeClient(storage.accountUuid)
                CloudCredentialVault.getInstance(appContext).removeAccount(storage.accountUuid)
                CloudCacheDatabase.getInstance(appContext)
                    .deleteAccount(TelegramClient.PROVIDER_KEY, storage.accountUuid)
                File(appContext.filesDir, "tdlib/${storage.accountUuid}").deleteRecursively()
            }
            Storages.remove(storage)
            finish()
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        if (args.storage == null && activeSession != null) {
            TelegramTdSession.closeSession(accountUuid)
        }
        finish()
    }

    @Parcelize
    class Args(val storage: TelegramStorage? = null) : ParcelableArgs
}
