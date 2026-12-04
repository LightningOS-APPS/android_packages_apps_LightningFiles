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
import com.lightning.files.databinding.AddS3DialogBinding
import com.lightning.files.provider.cloud.core.CloudAccountRecord
import com.lightning.files.provider.cloud.core.CloudCacheDatabase
import com.lightning.files.provider.cloud.core.CloudCredentialVault
import com.lightning.files.provider.cloud.core.CloudProviderType
import com.lightning.files.provider.s3.S3Client
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.finish
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import java.util.UUID

class AddS3DialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private lateinit var binding: AddS3DialogBinding
    private var savedSecretKey: String? = null
    private var currentPresetLabel: String = "Cloudflare R2"

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        binding = AddS3DialogBinding.inflate(requireContext().layoutInflater)

        binding.s3GuideToggleButton.setOnClickListener {
            binding.s3GuideCard.isVisible = !binding.s3GuideCard.isVisible
        }
        binding.s3PresetChips.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.s3R2Chip -> applyPreset(
                    label = getString(R.string.s3_preset_r2),
                    endpoint = "https://<account_id>.r2.cloudflarestorage.com",
                    region = "auto",
                    guideRes = R.string.s3_guide_r2
                )
                R.id.s3B2Chip -> applyPreset(
                    label = getString(R.string.s3_preset_b2),
                    endpoint = "https://s3.us-west-004.backblazeb2.com",
                    region = "us-west-004",
                    guideRes = R.string.s3_guide_b2
                )
                R.id.s3AwsChip -> applyPreset(
                    label = getString(R.string.s3_preset_aws),
                    endpoint = "https://s3.us-east-1.amazonaws.com",
                    region = "us-east-1",
                    guideRes = R.string.s3_guide_aws
                )
                R.id.s3WasabiChip -> applyPreset(
                    label = getString(R.string.s3_preset_wasabi),
                    endpoint = "https://s3.us-east-1.wasabisys.com",
                    region = "us-east-1",
                    guideRes = R.string.s3_guide_wasabi
                )
                R.id.s3DoChip -> applyPreset(
                    label = getString(R.string.s3_preset_do),
                    endpoint = "https://nyc3.digitaloceanspaces.com",
                    region = "nyc3",
                    guideRes = R.string.s3_guide_do
                )
                R.id.s3MinioChip -> applyPreset(
                    label = getString(R.string.s3_preset_minio),
                    endpoint = "https://minio.example.com",
                    region = "us-east-1",
                    guideRes = R.string.s3_guide_minio
                )
            }
        }

        val existing = args.storage
        if (existing != null) {
            lifecycleScope.launch {
                val rec = withContext(Dispatchers.IO) {
                    CloudCredentialVault.getInstance(requireContext()).getAccount(existing.accountUuid)
                }
                if (rec != null && isAdded) {
                    currentPresetLabel = existing.providerLabel
                    binding.endpointEdit.setText(rec.endpointUrl)
                    binding.regionEdit.setText(rec.region)
                    binding.bucketEdit.setText(rec.bucket)
                    binding.accessKeyEdit.setText(rec.clientId)
                    savedSecretKey = rec.clientSecret.takeIf { it.isNotBlank() }
                    if (savedSecretKey != null) {
                        binding.secretKeyLayout.helperText =
                            getString(R.string.gdrive_client_secret_saved_helper)
                    }
                    updateConnectEnabled()
                }
            }
        } else {
            applyPreset(
                label = getString(R.string.s3_preset_r2),
                endpoint = "https://<account_id>.r2.cloudflarestorage.com",
                region = "auto",
                guideRes = R.string.s3_guide_r2
            )
        }

        listOf(
            binding.endpointEdit,
            binding.regionEdit,
            binding.bucketEdit,
            binding.accessKeyEdit,
            binding.secretKeyEdit
        ).forEach { edit ->
            edit.doAfterTextChanged { updateConnectEnabled() }
        }

        val builder = MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.storage_add_storage_s3)
            .setView(binding.root)
            .setPositiveButton(R.string.s3_connect_button, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }

        if (existing != null) {
            builder.setNeutralButton(R.string.remove) { _, _ -> removeAccount(existing) }
        }

        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            updateConnectEnabled()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { connect() }
        }
        return dialog
    }

    private fun applyPreset(label: String, endpoint: String, region: String, guideRes: Int) {
        currentPresetLabel = label
        binding.endpointEdit.setText(endpoint)
        binding.regionEdit.setText(region)
        binding.s3GuideText.setText(guideRes)
    }

    private fun updateConnectEnabled() {
        val endpoint = binding.endpointEdit.text?.toString().orEmpty().trim()
        val bucket = binding.bucketEdit.text?.toString().orEmpty().trim()
        val accessKey = binding.accessKeyEdit.text?.toString().orEmpty().trim()
        val enteredSecret = binding.secretKeyEdit.text?.toString().orEmpty().trim()
        val effectiveSecret = enteredSecret.ifEmpty { savedSecretKey.orEmpty() }
        val valid = endpoint.startsWith("https://") &&
            !endpoint.contains("<account_id>") &&
            bucket.isNotEmpty() &&
            accessKey.isNotEmpty() &&
            effectiveSecret.isNotEmpty()
        (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = valid
    }

    private fun connect() {
        val endpoint = binding.endpointEdit.text?.toString().orEmpty().trim().trimEnd('/')
        val region = binding.regionEdit.text?.toString().orEmpty().trim().ifEmpty { "us-east-1" }
        val bucket = binding.bucketEdit.text?.toString().orEmpty().trim()
        val accessKey = binding.accessKeyEdit.text?.toString().orEmpty().trim()
        val secretKey = binding.secretKeyEdit.text?.toString().orEmpty().trim()
            .ifEmpty { savedSecretKey.orEmpty() }

        val alertDialog = dialog as? AlertDialog
        alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        binding.statusErrorText.isVisible = false
        binding.progress.isVisible = true
        val appContext = requireContext().applicationContext

        lifecycleScope.launch {
            try {
                val existing = args.storage
                val accountUuid = existing?.accountUuid ?: UUID.randomUUID().toString()
                val record = CloudAccountRecord(
                    accountUuid = accountUuid,
                    providerType = CloudProviderType.S3,
                    displayName = "$currentPresetLabel ($bucket)",
                    clientId = accessKey,
                    clientSecret = secretKey,
                    endpointUrl = endpoint,
                    region = region,
                    bucket = bucket
                )
                withContext(Dispatchers.IO) {
                    val vault = CloudCredentialVault.getInstance(appContext)
                    vault.saveAccount(record)
                    S3Client(appContext, accountUuid, vault).listChildren(emptyList(), forceRefresh = true)
                }
                val storage = S3Storage(
                    id = existing?.id,
                    customName = existing?.customName ?: "$currentPresetLabel ($bucket)",
                    accountUuid = accountUuid,
                    bucket = bucket,
                    providerLabel = currentPresetLabel
                )
                Storages.addOrReplace(storage)
                if (isAdded) {
                    showToast(R.string.s3_connected)
                    dismissAllowingStateLoss()
                    finish()
                }
            } catch (e: Exception) {
                if (isAdded) {
                    binding.progress.isVisible = false
                    alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    val msg = e.localizedMessage ?: getString(R.string.s3_connect_failed)
                    binding.statusErrorText.text = msg
                    binding.statusErrorText.isVisible = true
                    showToast(msg)
                }
            }
        }
    }

    private fun removeAccount(storage: S3Storage) {
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                CloudCredentialVault.getInstance(appContext).removeAccount(storage.accountUuid)
                CloudCacheDatabase.getInstance(appContext).deleteAccount(S3Client.PROVIDER_KEY, storage.accountUuid)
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
    class Args(val storage: S3Storage? = null) : ParcelableArgs
}
