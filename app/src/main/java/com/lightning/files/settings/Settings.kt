/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.settings

import android.os.Environment
import android.text.TextUtils
import java8.nio.file.Path
import java8.nio.file.Paths
import com.lightning.files.R
import com.lightning.files.app.application
import com.lightning.files.compat.EnvironmentCompat2
import com.lightning.files.filelist.FileSortOptions
import com.lightning.files.filelist.FileViewType
import com.lightning.files.filelist.OpenApkDefaultAction
import com.lightning.files.navigation.BookmarkDirectory
import com.lightning.files.navigation.getExternalStorageDirectory
import com.lightning.files.navigation.StandardDirectorySettings
import com.lightning.files.provider.root.RootStrategy
import com.lightning.files.storage.FileSystemRoot
import com.lightning.files.storage.PrimaryStorageVolume
import com.lightning.files.storage.Storage
import com.lightning.files.theme.ThemeMode
import com.lightning.files.theme.custom.ThemeColor
import com.lightning.files.theme.night.NightMode
import java.io.File

object Settings {
    val STORAGES: SettingLiveData<List<Storage>> =
        ParcelValueSettingLiveData(
            R.string.pref_key_storages,
            listOf(FileSystemRoot(null, true), PrimaryStorageVolume(null, true))
        )

    val FILE_LIST_DEFAULT_DIRECTORY: SettingLiveData<Path> =
        ParcelValueSettingLiveData(
            R.string.pref_key_file_list_default_directory,
            @Suppress("DEPRECATION")
            Paths.get(Environment.getExternalStorageDirectory().absolutePath)
        )

    val FILE_LIST_PERSISTENT_DRAWER_OPEN: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_persistent_drawer_open,
            R.bool.pref_default_value_file_list_persistent_drawer_open
        )

    val FILE_LIST_SHOW_HIDDEN_FILES: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_file_list_show_hidden_files,
            R.bool.pref_default_value_file_list_show_hidden_files
        )

    val FILE_LIST_VIEW_TYPE: SettingLiveData<FileViewType> =
        EnumSettingLiveData(
            R.string.pref_key_file_list_view_type, R.string.pref_default_value_file_list_view_type,
            FileViewType::class.java
        )

    val FILE_LIST_SORT_OPTIONS: SettingLiveData<FileSortOptions> =
        ParcelValueSettingLiveData(
            R.string.pref_key_file_list_sort_options,
            FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true)
        )

    val CREATE_ARCHIVE_TYPE: SettingLiveData<Int> =
        ResourceIdSettingLiveData(R.string.pref_key_create_archive_type, R.id.zipRadio)

    val FTP_SERVER_ANONYMOUS_LOGIN: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_ftp_server_anonymous_login,
            R.bool.pref_default_value_ftp_server_anonymous_login
        )

    val FTP_SERVER_USERNAME: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_ftp_server_username, R.string.pref_default_value_ftp_server_username
        )

    val FTP_SERVER_PASSWORD: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_ftp_server_password, R.string.pref_default_value_empty
        )

    val FTP_SERVER_PORT: SettingLiveData<Int> =
        IntegerSettingLiveData(
            R.string.pref_key_ftp_server_port, R.integer.pref_default_value_ftp_server_port
        )

    val FTP_SERVER_HOME_DIRECTORY: SettingLiveData<Path> =
        ParcelValueSettingLiveData(
            R.string.pref_key_ftp_server_home_directory,
            @Suppress("DEPRECATION")
            Paths.get(Environment.getExternalStorageDirectory().absolutePath)
        )

    val FTP_SERVER_WRITABLE: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_ftp_server_writable, R.bool.pref_default_value_ftp_server_writable
        )

    val THEME_MODE: SettingLiveData<ThemeMode> =
        EnumSettingLiveData(
            R.string.pref_key_theme_mode, R.string.pref_default_value_theme_mode,
            ThemeMode::class.java
        )

    val THEME_COLOR: SettingLiveData<ThemeColor> =
        EnumSettingLiveData(
            R.string.pref_key_theme_color, R.string.pref_default_value_theme_color,
            ThemeColor::class.java
        )

    val NIGHT_MODE: SettingLiveData<NightMode> =
        EnumSettingLiveData(
            R.string.pref_key_night_mode, R.string.pref_default_value_night_mode,
            NightMode::class.java
        )

    val BLACK_NIGHT_MODE: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_black_night_mode, R.bool.pref_default_value_black_night_mode
        )

    val FILE_NAME_ELLIPSIZE: SettingLiveData<TextUtils.TruncateAt> =
        EnumSettingLiveData(
            R.string.pref_key_file_name_ellipsize, R.string.pref_default_value_file_name_ellipsize,
            TextUtils.TruncateAt::class.java
        )

    val STANDARD_DIRECTORY_SETTINGS: SettingLiveData<List<StandardDirectorySettings>> =
        ParcelValueSettingLiveData(R.string.pref_key_standard_directory_settings, emptyList())

    val BOOKMARK_DIRECTORIES: SettingLiveData<List<BookmarkDirectory>> =
        ParcelValueSettingLiveData(
            R.string.pref_key_bookmark_directories, listOf(
                BookmarkDirectory(
                    application.getString(R.string.settings_bookmark_directory_screenshots),
                    Paths.get(
                        File(
                            @Suppress("DEPRECATION")
                            Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES
                            ), EnvironmentCompat2.DIRECTORY_SCREENSHOTS
                        ).absolutePath
                    )
                )
            )
        )

    val PINNED_DIRECTORIES: SettingLiveData<List<BookmarkDirectory>> =
        ParcelValueSettingLiveData(
            R.string.pref_key_pinned_directories,
            listOf(
                BookmarkDirectory(
                    application.getString(R.string.navigation_standard_directory_downloads),
                    Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_DOWNLOADS))
                ),
                BookmarkDirectory(
                    application.getString(R.string.navigation_standard_directory_dcim),
                    Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_DCIM))
                ),
                BookmarkDirectory(
                    application.getString(R.string.navigation_standard_directory_pictures),
                    Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_PICTURES))
                ),
                BookmarkDirectory(
                    application.getString(R.string.navigation_standard_directory_music),
                    Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_MUSIC))
                ),
                BookmarkDirectory(
                    application.getString(R.string.navigation_standard_directory_documents),
                    Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_DOCUMENTS))
                )
            )
        )

    val HOME_SHOW_RECENT_FILES: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_home_show_recent_files,
            R.bool.pref_default_value_home_show_recent_files
        )

    val PRIVATE_FOLDER_HIDDEN: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_private_folder_hidden,
            R.bool.pref_default_value_private_folder_hidden
        )

    val BOTTOM_PILL_FROSTED_GLASS: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_bottom_pill_frosted_glass,
            R.bool.pref_default_value_bottom_pill_frosted_glass
        )

    val ROOT_STRATEGY: SettingLiveData<RootStrategy> =
        EnumSettingLiveData(
            R.string.pref_key_root_strategy, R.string.pref_default_value_root_strategy,
            RootStrategy::class.java
        )

    val MOUNT_ROOT_READ_WRITE: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_mount_root_read_write,
            R.bool.pref_default_value_mount_root_read_write
        )

    val ARCHIVE_FILE_NAME_ENCODING: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_archive_file_name_encoding,
            R.string.pref_default_value_archive_file_name_encoding
        )

    val OPEN_APK_DEFAULT_ACTION: SettingLiveData<OpenApkDefaultAction> =
        EnumSettingLiveData(
            R.string.pref_key_open_apk_default_action,
            R.string.pref_default_value_open_apk_default_action,
            OpenApkDefaultAction::class.java
        )

    val SHOW_PDF_THUMBNAIL_PRE_28: SettingLiveData<Boolean> = BooleanSettingLiveData(
        R.string.pref_key_show_pdf_thumbnail_pre_28,
        R.bool.pref_default_value_show_pdf_thumbnail_pre_28
    )

    val READ_REMOTE_FILES_FOR_THUMBNAIL: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_read_remote_files_for_thumbnail,
            R.bool.pref_default_value_read_remote_files_for_thumbnail
        )

    val DELETE_ACTION: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_delete_action,
            R.string.pref_default_value_delete_action
        )

    val RECYCLE_BIN_RETENTION_HOURS: SettingLiveData<String> =
        StringSettingLiveData(
            R.string.pref_key_recycle_bin_retention_hours,
            R.string.pref_default_value_recycle_bin_retention_hours
        )

    val TEXT_EDITOR_LINE_NUMBERS: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_text_editor_line_numbers,
            R.bool.pref_default_value_text_editor_line_numbers
        )

    val TEXT_EDITOR_WORD_WRAP: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_text_editor_word_wrap,
            R.bool.pref_default_value_text_editor_word_wrap
        )

    val TEXT_EDITOR_MONOSPACE: SettingLiveData<Boolean> =
        BooleanSettingLiveData(
            R.string.pref_key_text_editor_monospace,
            R.bool.pref_default_value_text_editor_monospace
        )

    val TEXT_EDITOR_FONT_SIZE: SettingLiveData<Int> =
        IntegerSettingLiveData(
            R.string.pref_key_text_editor_font_size,
            R.integer.pref_default_value_text_editor_font_size
        )
}
