/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.s3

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

internal class S3Path : ByteStringListPath<S3Path> {
    private val fileSystem: S3FileSystem

    constructor(fileSystem: S3FileSystem, path: ByteString) : super(S3FileSystem.SEPARATOR, path) {
        this.fileSystem = fileSystem
    }

    private constructor(
        fileSystem: S3FileSystem,
        absolute: Boolean,
        segments: List<ByteString>
    ) : super(S3FileSystem.SEPARATOR, absolute, segments) {
        this.fileSystem = fileSystem
    }

    override fun isPathAbsolute(path: ByteString): Boolean =
        path.isNotEmpty() && path[0] == S3FileSystem.SEPARATOR

    override fun createPath(path: ByteString): S3Path = S3Path(fileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): S3Path =
        S3Path(fileSystem, absolute, segments)

    override val uriScheme: String
        get() = S3FileSystemProvider.SCHEME

    override val uriAuthority: UriAuthority
        get() = UriAuthority(null, fileSystem.accountUuid, null)

    override val defaultDirectory: S3Path
        get() = fileSystem.defaultDirectory

    override fun getFileSystem(): FileSystem = fileSystem

    override fun getRoot(): S3Path? = if (isAbsolute) fileSystem.rootDirectory else null

    override fun toRealPath(vararg options: LinkOption): S3Path {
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
        fileSystem = source.readParcelable(S3FileSystem::class.java.classLoader)!!
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        super.writeToParcel(dest, flags)
        dest.writeParcelable(fileSystem, flags)
    }

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<S3Path> {
            override fun createFromParcel(source: Parcel): S3Path = S3Path(source)
            override fun newArray(size: Int): Array<S3Path?> = arrayOfNulls(size)
        }
    }
}

fun createS3RootPath(accountUuid: String): Path =
    S3FileSystemProvider.getOrNewFileSystem(accountUuid).rootDirectory
