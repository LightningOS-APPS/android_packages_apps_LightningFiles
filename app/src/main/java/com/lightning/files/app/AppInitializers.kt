/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.app

import android.os.AsyncTask
import android.os.Build
import android.webkit.WebView
import androidx.core.content.edit
import jcifs.context.SingletonContext
import com.lightning.files.BuildConfig
import com.lightning.files.R
import com.lightning.files.coil.initializeCoil
import com.lightning.files.filejob.fileJobNotificationTemplate
import com.lightning.files.ftpserver.ftpServerServiceNotificationTemplate
import com.lightning.files.hiddenapi.HiddenApi
import com.lightning.files.provider.FileSystemProviders
import com.lightning.files.settings.Settings
import com.lightning.files.storage.FtpServerAuthenticator
import com.lightning.files.storage.SftpServerAuthenticator
import com.lightning.files.storage.SmbServerAuthenticator
import com.lightning.files.storage.StorageVolumeListLiveData
import com.lightning.files.storage.WebDavServerAuthenticator
import com.lightning.files.theme.ThemeMode
import com.lightning.files.theme.custom.CustomThemeHelper
import com.lightning.files.theme.night.NightMode
import com.lightning.files.theme.night.NightModeHelper
import java.util.Properties
import com.lightning.files.provider.ftp.client.Client as FtpClient
import com.lightning.files.provider.sftp.client.Client as SftpClient
import com.lightning.files.provider.smb.client.Client as SmbClient
import com.lightning.files.provider.webdav.client.Client as WebDavClient

val appInitializers = listOf(
    ::disableHiddenApiChecks,
    ::initializeWebViewDebugging,
    ::initializeCoil,
    ::initializeFileSystemProviders,
    ::upgradeApp,
    ::migrateLegacyThemeMode,
    ::initializeLiveDataObjects,
    ::initializeCustomTheme,
    ::initializeNightMode,
    ::createNotificationChannels,
    ::purgeExpiredRecycleBin
)

private fun disableHiddenApiChecks() {
    HiddenApi.disableHiddenApiChecks()
}

private fun initializeWebViewDebugging() {
    if (BuildConfig.DEBUG) {
        WebView.setWebContentsDebuggingEnabled(true)
    }
}

private fun initializeFileSystemProviders() {
    FileSystemProviders.install()
    FileSystemProviders.overflowWatchEvents = true
    // SingletonContext.init() calls NameServiceClientImpl.initCache() which connects to network.
    AsyncTask.THREAD_POOL_EXECUTOR.execute {
        SingletonContext.init(
            Properties().apply {
                setProperty("jcifs.netbios.cachePolicy", "0")
                setProperty("jcifs.smb.client.maxVersion", "SMB1")
            }
        )
    }
    FtpClient.authenticator = FtpServerAuthenticator
    SftpClient.authenticator = SftpServerAuthenticator
    SmbClient.authenticator = SmbServerAuthenticator
    WebDavClient.authenticator = WebDavServerAuthenticator
}

private fun migrateLegacyThemeMode() {
    val themeModeKey = application.getString(R.string.pref_key_theme_mode)
    if (defaultSharedPreferences.contains(themeModeKey)) {
        return
    }
    val nightModeKey = application.getString(R.string.pref_key_night_mode)
    val blackNightModeKey = application.getString(R.string.pref_key_black_night_mode)
    if (!defaultSharedPreferences.contains(nightModeKey)
        && !defaultSharedPreferences.contains(blackNightModeKey)) {
        return
    }
    val legacyNightMode = defaultSharedPreferences.getString(nightModeKey, null)?.toIntOrNull()
    val legacyBlackNightMode = defaultSharedPreferences.getBoolean(blackNightModeKey, false)
    val themeMode = when {
        legacyNightMode == NightMode.OFF.ordinal -> ThemeMode.LIGHT
        legacyNightMode == NightMode.ON.ordinal && legacyBlackNightMode -> ThemeMode.AMOLED
        legacyNightMode == NightMode.ON.ordinal -> ThemeMode.DARK
        else -> ThemeMode.SYSTEM
    }
    defaultSharedPreferences.edit {
        putString(themeModeKey, themeMode.ordinal.toString())
    }
}

private fun initializeLiveDataObjects() {
    // Force initialization of LiveData objects so that it won't happen on a background thread.
    StorageVolumeListLiveData.value
    Settings.FILE_LIST_DEFAULT_DIRECTORY.value
    Settings.THEME_MODE.value
}

private fun initializeCustomTheme() {
    CustomThemeHelper.initialize(application)
}

private fun initializeNightMode() {
    NightModeHelper.initialize(application)
}

private fun createNotificationChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        notificationManager.createNotificationChannels(
            listOf(
                backgroundActivityStartNotificationTemplate.channelTemplate,
                fileJobNotificationTemplate.channelTemplate,
                ftpServerServiceNotificationTemplate.channelTemplate
            ).map { it.create(application) }
        )
    }
}

private fun purgeExpiredRecycleBin() {
    AsyncTask.THREAD_POOL_EXECUTOR.execute {
        runCatching {
            com.lightning.files.recyclebin.RecycleBinManager.purgeExpired(application)
        }
    }
}
