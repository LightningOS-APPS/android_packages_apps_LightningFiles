/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.filejob

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.IntentCompat
import com.lightning.files.R
import com.lightning.files.util.showToast
import java8.nio.file.Files
import java8.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.zip.ZipInputStream

object SplitApkInstaller {
    private val BUNDLE_EXTENSIONS = setOf("apks", "xapk", "apkm")
    private val installScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isSplitApkBundle(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in BUNDLE_EXTENSIONS

    fun install(path: Path, context: Context) {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            return
        }

        appContext.showToast(R.string.file_install_apk_bundle_preparing)

        installScope.launch {
            val packageInstaller = appContext.packageManager.packageInstaller
            var session: PackageInstaller.Session? = null
            try {
                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL
                )
                val sessionId = packageInstaller.createSession(params)
                session = packageInstaller.openSession(sessionId)

                var apkCount = 0
                ZipInputStream(Files.newInputStream(path).buffered()).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val name = entry.name
                        if (!entry.isDirectory &&
                            !name.startsWith("__MACOSX/") &&
                            name.endsWith(".apk", ignoreCase = true)
                        ) {
                            val splitName = "${apkCount}_${name.substringAfterLast('/')}"
                            session.openWrite(splitName, 0, entry.size).use { out ->
                                zip.copyTo(out)
                                session.fsync(out)
                            }
                            apkCount++
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }

                if (apkCount == 0) {
                    session.abandon()
                    withContext(Dispatchers.Main) {
                        appContext.showToast(R.string.file_install_apk_bundle_no_apks)
                    }
                    return@launch
                }

                val callbackIntent = Intent(appContext, SplitApkInstallReceiver::class.java)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_MUTABLE
                    } else {
                        0
                    }
                val pendingIntent = PendingIntent.getBroadcast(
                    appContext, sessionId, callbackIntent, flags
                )
                session.commit(pendingIntent.intentSender)
                session.close()
            } catch (e: Exception) {
                e.printStackTrace()
                runCatching { session?.abandon() }
                withContext(Dispatchers.Main) {
                    appContext.showToast(
                        e.localizedMessage ?: appContext.getString(R.string.file_install_apk_bundle_failed)
                    )
                }
            }
        }
    }
}

class SplitApkInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = IntentCompat.getParcelableExtra(
                    intent, Intent.EXTRA_INTENT, Intent::class.java
                )
                confirmIntent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let {
                    context.startActivity(it)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                context.showToast(R.string.file_install_apk_bundle_success)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                if (!message.isNullOrBlank()) {
                    context.showToast(message)
                } else {
                    context.showToast(R.string.file_install_apk_bundle_failed)
                }
            }
        }
    }
}
