/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.onedrive

import android.os.Parcel
import android.os.Parcelable
import com.lightning.files.provider.common.ByteString
import com.lightning.files.provider.common.ByteStringBuilder
import com.lightning.files.provider.common.LocalWatchService
import com.lightning.files.provider.common.toByteString
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.PathMatcher
import java8.nio.file.WatchService
import java8.nio.file.attribute.UserPrincipalLookupService
import java8.nio.file.spi.FileSystemProvider

internal class OneDriveFileSystem(
    private val provider: OneDriveFileSystemProvider,
    val accountUuid: String
) : FileSystem(), Parcelable {
    val rootDirectory = OneDrivePath(this, SEPARATOR_BYTE_STRING)

    val defaultDirectory: OneDrivePath
        get() = rootDirectory

    private val lock = Any()
    private var isOpen = true

    override fun provider(): FileSystemProvider = provider

    override fun close() {
        synchronized(lock) {
            if (!isOpen) return
            provider.removeFileSystem(this)
            isOpen = false
        }
    }

    override fun isOpen(): Boolean = synchronized(lock) { isOpen }

    override fun isReadOnly(): Boolean = false

    override fun getSeparator(): String = SEPARATOR_STRING

    override fun getRootDirectories(): Iterable<OneDrivePath> = listOf(rootDirectory)

    override fun getFileStores(): Iterable<FileStore> = emptyList()

    override fun supportedFileAttributeViews(): Set<String> = setOf("basic")

    override fun getPath(first: String, vararg more: String): OneDrivePath {
        val path = ByteStringBuilder(first.toByteString())
            .apply { more.forEach { append(SEPARATOR).append(it.toByteString()) } }
            .toByteString()
        return OneDrivePath(this, path)
    }

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher {
        throw UnsupportedOperationException()
    }

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService {
        throw UnsupportedOperationException()
    }

    override fun newWatchService(): WatchService = LocalWatchService()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as OneDriveFileSystem
        return accountUuid == other.accountUuid
    }

    override fun hashCode(): Int = accountUuid.hashCode()

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(accountUuid)
    }

    companion object {
        const val SEPARATOR = '/'.code.toByte()
        private const val SEPARATOR_STRING = "/"
        private val SEPARATOR_BYTE_STRING = byteArrayOf(SEPARATOR).toByteString()

        @JvmField
        val CREATOR = object : Parcelable.Creator<OneDriveFileSystem> {
            override fun createFromParcel(source: Parcel): OneDriveFileSystem =
                OneDriveFileSystemProvider.getOrNewFileSystem(source.readString()!!)

            override fun newArray(size: Int): Array<OneDriveFileSystem?> = arrayOfNulls(size)
        }
    }
}
