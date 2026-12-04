/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.terminal

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.lightning.files.R
import com.lightning.files.app.clipboardManager
import com.lightning.files.app.packageManager
import com.lightning.files.util.copyText
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe

object Terminal {
    private const val TERMUX_PACKAGE = "com.termux"
    private const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
    private const val TERMUX_RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
    private const val TERMUX_PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
    private const val EXTRA_RUN_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_RUN_COMMAND_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_RUN_COMMAND_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_RUN_COMMAND_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_RUN_COMMAND_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    private const val TERMUX_BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"

    fun open(path: String, context: Context) {
        if (isPackageInstalled(TERMUX_PACKAGE)) {
            if (openTermux(path, context)) {
                return
            }
        }
        val termHereComponent = findTermHereComponent()
        if (termHereComponent != null) {
            val intent = Intent()
                .setComponent(termHereComponent)
                .setAction(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_STREAM, Uri.parse(path))
            context.startActivitySafe(intent)
            return
        }
        if (isPackageInstalled(TERMUX_PACKAGE)) {
            val launchIntent = packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE)
            if (launchIntent != null) {
                val escaped = path.replace("'", "'\"'\"'")
                clipboardManager.copyText("cd '$escaped'", context)
                context.showToast(R.string.terminal_termux_cd_copied)
                context.startActivitySafe(launchIntent)
                return
            }
        }
        val fallbackIntent = Intent()
            .setComponent(ComponentName("jackpal.androidterm", "jackpal.androidterm.TermHere"))
            .setAction(Intent.ACTION_SEND)
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(path))
        context.startActivitySafe(fallbackIntent)
    }

    private fun openTermux(path: String, context: Context): Boolean {
        val hasPermission = ContextCompat.checkSelfPermission(
            context, TERMUX_PERMISSION_RUN_COMMAND
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            if (context is Activity) {
                ActivityCompat.requestPermissions(
                    context, arrayOf(TERMUX_PERMISSION_RUN_COMMAND), 0
                )
            }
            return false
        }
        val intent = Intent(TERMUX_RUN_COMMAND_ACTION).apply {
            setClassName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
            putExtra(EXTRA_RUN_COMMAND_PATH, TERMUX_BASH_PATH)
            putExtra(EXTRA_RUN_COMMAND_ARGUMENTS, arrayOf("-l"))
            putExtra(EXTRA_RUN_COMMAND_WORKDIR, path)
            putExtra(EXTRA_RUN_COMMAND_BACKGROUND, false)
            putExtra(EXTRA_RUN_COMMAND_SESSION_ACTION, "0")
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        } catch (_: Exception) {
            try {
                context.startService(intent)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun findTermHereComponent(): ComponentName? =
        packageManager.queryIntentActivities(Intent(Intent.ACTION_SEND).setType("*/*"), 0)
            .firstOrNull { it.activityInfo.name.endsWith(".TermHere") }
            ?.activityInfo
            ?.let { ComponentName(it.packageName, it.name) }

    private fun isPackageInstalled(packageName: String): Boolean =
        try {
            packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
}
