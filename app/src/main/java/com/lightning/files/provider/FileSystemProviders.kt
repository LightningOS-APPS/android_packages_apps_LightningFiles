/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.provider

import java8.nio.file.Files
import java8.nio.file.ProviderNotFoundException
import java8.nio.file.spi.FileSystemProvider
import com.lightning.files.provider.archive.ArchiveFileSystemProvider
import com.lightning.files.provider.common.AndroidFileTypeDetector
import com.lightning.files.provider.content.ContentFileSystemProvider
import com.lightning.files.provider.document.DocumentFileSystemProvider
import com.lightning.files.provider.dropbox.DropboxFileSystemProvider
import com.lightning.files.provider.ftp.FtpFileSystemProvider
import com.lightning.files.provider.ftp.FtpesFileSystemProvider
import com.lightning.files.provider.ftp.FtpsFileSystemProvider
import com.lightning.files.provider.gdrive.DriveFileSystemProvider
import com.lightning.files.provider.linux.LinuxFileSystemProvider
import com.lightning.files.provider.onedrive.OneDriveFileSystemProvider
import com.lightning.files.provider.root.isRunningAsRoot
import com.lightning.files.provider.s3.S3FileSystemProvider
import com.lightning.files.provider.sftp.SftpFileSystemProvider
import com.lightning.files.provider.smb.SmbFileSystemProvider
import com.lightning.files.provider.telegram.TelegramFileSystemProvider
import com.lightning.files.provider.webdav.WebDavFileSystemProvider
import com.lightning.files.provider.webdav.WebDavsFileSystemProvider

object FileSystemProviders {
    /**
     * If set, WatchService implementations will skip processing any event data and simply send an
     * overflow event to all the registered keys upon successful read from the inotify fd. This can
     * help reducing the JNI and GC overhead when large amount of inotify events are generated.
     * Simply sending an overflow event to all the keys is okay because we use only one key per
     * service for WatchServicePathObservable.
     */
    @Volatile
    var overflowWatchEvents = false

    fun install() {
        FileSystemProvider.installDefaultProvider(LinuxFileSystemProvider)
        FileSystemProvider.installProvider(ArchiveFileSystemProvider)
        if (!isRunningAsRoot) {
            FileSystemProvider.installProvider(ContentFileSystemProvider)
            FileSystemProvider.installProvider(DocumentFileSystemProvider)
            FileSystemProvider.installProvider(FtpFileSystemProvider)
            FileSystemProvider.installProvider(FtpsFileSystemProvider)
            FileSystemProvider.installProvider(FtpesFileSystemProvider)
            FileSystemProvider.installProvider(SftpFileSystemProvider)
            FileSystemProvider.installProvider(SmbFileSystemProvider)
            FileSystemProvider.installProvider(WebDavFileSystemProvider)
            FileSystemProvider.installProvider(WebDavsFileSystemProvider)
            FileSystemProvider.installProvider(DriveFileSystemProvider)
            FileSystemProvider.installProvider(S3FileSystemProvider)
            FileSystemProvider.installProvider(DropboxFileSystemProvider)
            FileSystemProvider.installProvider(OneDriveFileSystemProvider)
            FileSystemProvider.installProvider(TelegramFileSystemProvider)
        }
        Files.installFileTypeDetector(AndroidFileTypeDetector)
    }

    operator fun get(scheme: String): FileSystemProvider {
        for (provider in FileSystemProvider.installedProviders()) {
            if (provider.scheme.equals(scheme, ignoreCase = true)) {
                return provider
            }
        }
        throw ProviderNotFoundException(scheme)
    }
}
