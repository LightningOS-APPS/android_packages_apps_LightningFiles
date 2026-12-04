/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import java8.nio.file.Path
import java8.nio.file.Paths
import java.io.File

object PrivateFolderManager {
    private const val DIRECTORY_NAME = "private_folder"

    fun getOrCreateDirectory(context: Context): Path {
        val dir = File(context.applicationContext.filesDir, DIRECTORY_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val noMedia = File(dir, ".nomedia")
        if (!noMedia.exists()) {
            runCatching { noMedia.createNewFile() }
        }
        return Paths.get(dir.absolutePath)
    }

    fun isPrivateFolder(context: Context, path: Path?): Boolean {
        val privateDir = File(context.applicationContext.filesDir, DIRECTORY_NAME).absolutePath
        val target = path?.toString() ?: return false
        return target == privateDir || target.startsWith("$privateDir/")
    }
}

class PrivateFolderAuthHelper(
    private val fragment: Fragment,
    private val onAuthenticated: (Path) -> Unit
) {
    private val deviceCredentialLauncher = fragment.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val context = fragment.context ?: return@registerForActivityResult
            onAuthenticated(PrivateFolderManager.getOrCreateDirectory(context))
        }
    }

    fun authenticateAndOpen() {
        val context = fragment.context ?: return
        val biometricManager = BiometricManager.from(context)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
            if (biometricManager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS) {
                showBiometricPrompt(context, authenticators)
            } else {
                launchDeviceCredentialOrShowSetupDialog(context)
            }
        } else {
            val canUseBiometric = biometricManager.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_WEAK
            ) == BiometricManager.BIOMETRIC_SUCCESS
            if (canUseBiometric) {
                val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
                showBiometricPrompt(context, authenticators)
            } else {
                launchDeviceCredentialOrShowSetupDialog(context)
            }
        }
    }

    private fun showBiometricPrompt(context: Context, allowedAuthenticators: Int) {
        val executor = ContextCompat.getMainExecutor(context)
        val prompt = BiometricPrompt(
            fragment,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val currentContext = fragment.context ?: return
                    onAuthenticated(PrivateFolderManager.getOrCreateDirectory(currentContext))
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode == BiometricPrompt.ERROR_NO_BIOMETRICS ||
                        errorCode == BiometricPrompt.ERROR_HW_UNAVAILABLE ||
                        errorCode == BiometricPrompt.ERROR_HW_NOT_PRESENT ||
                        errorCode == BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL
                    ) {
                        val currentContext = fragment.context ?: return
                        launchDeviceCredentialOrShowSetupDialog(currentContext)
                    }
                }
            }
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(context.getString(R.string.private_folder_auth_title))
            .setSubtitle(context.getString(R.string.private_folder_auth_subtitle))
            .setAllowedAuthenticators(allowedAuthenticators)
            .build()

        prompt.authenticate(promptInfo)
    }

    @Suppress("DEPRECATION")
    private fun launchDeviceCredentialOrShowSetupDialog(context: Context) {
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguardManager?.isDeviceSecure == true) {
            val intent = keyguardManager.createConfirmDeviceCredentialIntent(
                context.getString(R.string.private_folder_auth_title),
                context.getString(R.string.private_folder_auth_subtitle)
            )
            if (intent != null) {
                deviceCredentialLauncher.launch(intent)
                return
            }
        }
        showNoSecurityDialog(context)
    }

    private fun showNoSecurityDialog(context: Context) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.private_folder_no_security_title)
            .setMessage(R.string.private_folder_no_security_message)
            .setPositiveButton(R.string.private_folder_open_security_settings) { _, _ ->
                runCatching {
                    fragment.startActivity(Intent(AndroidSettings.ACTION_SECURITY_SETTINGS))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
