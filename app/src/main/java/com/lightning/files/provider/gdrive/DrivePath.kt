/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.gdrive

import android.os.Parcel
import android.os.Parcelable
import com.lightning.files.provider.common.ByteString
import com.lightning.files.provider.common.ByteStringListPath
import com.lightning.files.provider.common.LocalWatchService
import com.lightning.files.provider.common.UriAuthority
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.ProviderMismatchException
import java8.nio.file.WatchEvent
import java8.nio.file.WatchKey
import java8.nio.file.WatchService
import java.io.File
import java.io.IOException

internal class DrivePath : ByteStringListPath<DrivePath> {
    private val fileSystem: DriveFileSystem

    constructor(
        fileSystem: DriveFileSystem,
        path: ByteString
    ) : super(DriveFileSystem.SEPARATOR, path) {
        this.fileSystem = fileSystem
    }

    private constructor(
        fileSystem: DriveFileSystem,
        absolute: Boolean,
        segments: List<ByteString>
    ) : super(DriveFileSystem.SEPARATOR, absolute, segments) {
        this.fileSystem = fileSystem
    }

    override fun isPathAbsolute(path: ByteString): Boolean =
        path.isNotEmpty() && path[0] == DriveFileSystem.SEPARATOR

    override fun createPath(path: ByteString): DrivePath = DrivePath(fileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): DrivePath =
        DrivePath(fileSystem, absolute, segments)

    override val uriScheme: String
        get() = DriveFileSystemProvider.SCHEME

    override val uriAuthority: UriAuthority
        get() = UriAuthority(null, fileSystem.accountUuid, null)

    override val defaultDirectory: DrivePath
        get() = fileSystem.defaultDirectory

    override fun getFileSystem(): FileSystem = fileSystem

    override fun getRoot(): DrivePath? = if (isAbsolute) fileSystem.rootDirectory else null

    @Throws(IOException::class)
    override fun toRealPath(vararg options: LinkOption): DrivePath {
        throw UnsupportedOperationException()
    }

    override fun toFile(): File {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun register(
        watcher: WatchService,
        events: Array<WatchEvent.Kind<*>>,
        vararg modifiers: WatchEvent.Modifier
    ): WatchKey {
        if (watcher !is LocalWatchService) {
            throw ProviderMismatchException(watcher.toString())
        }
        return watcher.register(this, events, *modifiers)
    }

    val accountUuid: String
        get() = fileSystem.accountUuid

    val pathSegments: List<String>
        get() = (0 until nameCount).map { getName(it).toString() }

    private constructor(source: Parcel) : super(source) {
        fileSystem = source.readParcelable(DriveFileSystem::class.java.classLoader)!!
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        super.writeToParcel(dest, flags)
        dest.writeParcelable(fileSystem, flags)
    }

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<DrivePath> {
            override fun createFromParcel(source: Parcel): DrivePath = DrivePath(source)
            override fun newArray(size: Int): Array<DrivePath?> = arrayOfNulls(size)
        }
    }
}

fun createDriveRootPath(accountUuid: String): Path =
    DriveFileSystemProvider.getOrNewFileSystem(accountUuid).rootDirectory
