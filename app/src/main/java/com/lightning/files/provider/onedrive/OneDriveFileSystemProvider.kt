/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.onedrive

import com.lightning.files.app.application
import com.lightning.files.provider.cloud.core.CloudFileAttributes
import com.lightning.files.provider.cloud.core.CloudRangeSeekableByteChannel
import com.lightning.files.provider.cloud.core.CloudWriteSeekableByteChannel
import com.lightning.files.provider.common.LocalWatchService
import com.lightning.files.provider.common.PathListDirectoryStream
import com.lightning.files.provider.common.PathObservable
import com.lightning.files.provider.common.PathObservableProvider
import com.lightning.files.provider.common.Searchable
import com.lightning.files.provider.common.WatchServicePathObservable
import com.lightning.files.provider.common.toByteString
import java8.nio.channels.FileChannel
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.AccessMode
import java8.nio.file.CopyOption
import java8.nio.file.DirectoryStream
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.ProviderMismatchException
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributeView
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileAttribute
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.attribute.FileTime
import java8.nio.file.spi.FileSystemProvider
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

object OneDriveFileSystemProvider : FileSystemProvider(), PathObservableProvider, Searchable {
    const val SCHEME = "onedrive"

    private val fileSystems = ConcurrentHashMap<String, OneDriveFileSystem>()
    private val clients = ConcurrentHashMap<String, OneDriveClient>()

    override fun getScheme(): String = SCHEME

    override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem {
        checkUri(uri)
        val accountUuid = uri.authority ?: throw IllegalArgumentException("Missing accountUuid in $uri")
        return getOrNewFileSystem(accountUuid)
    }

    override fun getFileSystem(uri: URI): FileSystem {
        checkUri(uri)
        val accountUuid = uri.authority ?: throw IllegalArgumentException("Missing accountUuid in $uri")
        return getOrNewFileSystem(accountUuid)
    }

    override fun getPath(uri: URI): Path {
        checkUri(uri)
        val accountUuid = uri.authority ?: throw IllegalArgumentException("Missing accountUuid in $uri")
        val fs = getOrNewFileSystem(accountUuid)
        val rawPath = uri.path?.takeIf { it.isNotEmpty() } ?: "/"
        return OneDrivePath(fs, rawPath.toByteString())
    }

    internal fun getOrNewFileSystem(accountUuid: String): OneDriveFileSystem =
        fileSystems.getOrPut(accountUuid) { OneDriveFileSystem(this, accountUuid) }

    internal fun removeFileSystem(fileSystem: OneDriveFileSystem) {
        fileSystems.remove(fileSystem.accountUuid)
    }

    internal fun getClient(accountUuid: String): OneDriveClient =
        clients.getOrPut(accountUuid) { OneDriveClient(application, accountUuid) }

    private fun checkUri(uri: URI) {
        require(uri.scheme.equals(SCHEME, ignoreCase = true)) { "Invalid scheme: ${uri.scheme}" }
    }

    @Throws(IOException::class)
    override fun newInputStream(file: Path, vararg options: OpenOption): InputStream {
        file as? OneDrivePath ?: throw ProviderMismatchException(file.toString())
        val client = getClient(file.accountUuid)
        val entity = client.resolveSegments(file.pathSegments) ?: throw NoSuchFileException(file.toString())
        return client.openInputStream(entity.itemId)
    }

    @Throws(IOException::class)
    override fun newOutputStream(file: Path, vararg options: OpenOption): OutputStream {
        val channel = newByteChannel(
            file,
            setOf(
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
            )
        )
        return object : OutputStream() {
            override fun write(b: Int) {
                channel.write(java.nio.ByteBuffer.wrap(byteArrayOf(b.toByte())))
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                channel.write(java.nio.ByteBuffer.wrap(b, off, len))
            }

            override fun close() {
                channel.close()
            }
        }
    }

    override fun newFileChannel(
        file: Path,
        options: Set<OpenOption>,
        vararg attrs: FileAttribute<*>
    ): FileChannel {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun newByteChannel(
        file: Path,
        options: Set<OpenOption>,
        vararg attrs: FileAttribute<*>
    ): SeekableByteChannel {
        file as? OneDrivePath ?: throw ProviderMismatchException(file.toString())
        val client = getClient(file.accountUuid)
        val isWrite = StandardOpenOption.WRITE in options || StandardOpenOption.APPEND in options
        val existing = client.resolveSegments(file.pathSegments)
        if (!isWrite) {
            val entity = existing ?: throw NoSuchFileException(file.toString())
            return CloudRangeSeekableByteChannel(entity.size) { start, end ->
                client.downloadRange(entity.itemId, start, end)
            }
        }
        return CloudWriteSeekableByteChannel(
            context = application,
            uploader = { tempFile, size ->
                client.uploadFile(file.pathSegments, tempFile, size)
            },
            onCompleted = {
                if (existing == null) {
                    LocalWatchService.onEntryCreated(file)
                } else {
                    LocalWatchService.onEntryModified(file)
                }
            }
        )
    }

    @Throws(IOException::class)
    override fun newDirectoryStream(
        dir: Path,
        filter: DirectoryStream.Filter<in Path>
    ): DirectoryStream<Path> {
        dir as? OneDrivePath ?: throw ProviderMismatchException(dir.toString())
        val children = getClient(dir.accountUuid).listChildren(dir.pathSegments, forceRefresh = true)
        val paths = children.mapNotNull { entity ->
            val childPath = dir.resolve(entity.name)
            if (filter.accept(childPath)) childPath else null
        }
        return PathListDirectoryStream(paths, filter)
    }

    @Throws(IOException::class)
    override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) {
        dir as? OneDrivePath ?: throw ProviderMismatchException(dir.toString())
        val client = getClient(dir.accountUuid)
        if (client.resolveSegments(dir.pathSegments) != null) {
            throw FileAlreadyExistsException(dir.toString())
        }
        val name = dir.fileName?.toString() ?: throw IOException("Missing folder name")
        client.createFolder(dir.pathSegments.dropLast(1), name)
        LocalWatchService.onEntryCreated(dir)
    }

    @Throws(IOException::class)
    override fun delete(path: Path) {
        path as? OneDrivePath ?: throw ProviderMismatchException(path.toString())
        val client = getClient(path.accountUuid)
        val entity = client.resolveSegments(path.pathSegments) ?: throw NoSuchFileException(path.toString())
        client.deleteItem(entity.itemId, path.pathSegments)
        LocalWatchService.onEntryDeleted(path)
    }

    @Throws(IOException::class)
    override fun copy(source: Path, target: Path, vararg options: CopyOption) {
        source as? OneDrivePath ?: throw ProviderMismatchException(source.toString())
        target as? OneDrivePath ?: throw ProviderMismatchException(target.toString())
        if (source.accountUuid != target.accountUuid) {
            throw UnsupportedOperationException("Cross-account OneDrive copy uses stream fallback")
        }
        val client = getClient(source.accountUuid)
        val srcEntity = client.resolveSegments(source.pathSegments) ?: throw NoSuchFileException(source.toString())
        val existingTarget = client.resolveSegments(target.pathSegments)
        if (existingTarget != null) {
            if (StandardCopyOption.REPLACE_EXISTING in options) {
                client.deleteItem(existingTarget.itemId, target.pathSegments)
            } else {
                throw FileAlreadyExistsException(target.toString())
            }
        }
        val targetName = target.fileName?.toString() ?: srcEntity.name
        client.copyItem(srcEntity.itemId, target.pathSegments.dropLast(1), targetName)
        LocalWatchService.onEntryCreated(target)
    }

    @Throws(IOException::class)
    override fun move(source: Path, target: Path, vararg options: CopyOption) {
        source as? OneDrivePath ?: throw ProviderMismatchException(source.toString())
        target as? OneDrivePath ?: throw ProviderMismatchException(target.toString())
        if (source.accountUuid != target.accountUuid) {
            throw UnsupportedOperationException("Cross-account OneDrive move uses stream fallback")
        }
        val client = getClient(source.accountUuid)
        val srcEntity = client.resolveSegments(source.pathSegments) ?: throw NoSuchFileException(source.toString())
        val existingTarget = client.resolveSegments(target.pathSegments)
        if (existingTarget != null) {
            if (StandardCopyOption.REPLACE_EXISTING in options) {
                client.deleteItem(existingTarget.itemId, target.pathSegments)
            } else {
                throw FileAlreadyExistsException(target.toString())
            }
        }
        val targetName = target.fileName?.toString() ?: srcEntity.name
        client.moveItem(srcEntity.itemId, source.pathSegments, target.pathSegments.dropLast(1), targetName)
        LocalWatchService.onEntryDeleted(source)
        LocalWatchService.onEntryCreated(target)
    }

    override fun isSameFile(path: Path, path2: Path): Boolean = path == path2

    override fun isHidden(path: Path): Boolean = false

    override fun getFileStore(path: Path): FileStore {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun checkAccess(path: Path, vararg modes: AccessMode) {
        path as? OneDrivePath ?: throw ProviderMismatchException(path.toString())
        getClient(path.accountUuid).resolveSegments(path.pathSegments)
            ?: throw NoSuchFileException(path.toString())
    }

    override fun <V : FileAttributeView?> getFileAttributeView(
        path: Path,
        type: Class<V>,
        vararg options: LinkOption
    ): V? {
        path as? OneDrivePath ?: throw ProviderMismatchException(path.toString())
        if (!type.isAssignableFrom(BasicFileAttributeView::class.java)) return null
        val client = getClient(path.accountUuid)
        @Suppress("UNCHECKED_CAST")
        return object : BasicFileAttributeView {
            override fun name(): String = "basic"

            override fun readAttributes(): BasicFileAttributes {
                val entity = client.resolveSegments(path.pathSegments)
                    ?: throw NoSuchFileException(path.toString())
                return CloudFileAttributes.from(entity, path)
            }

            override fun setTimes(
                lastModifiedTime: FileTime?,
                lastAccessTime: FileTime?,
                createTime: FileTime?
            ) {
            }
        } as V
    }

    @Throws(IOException::class)
    override fun <A : BasicFileAttributes> readAttributes(
        path: Path,
        type: Class<A>,
        vararg options: LinkOption
    ): A {
        path as? OneDrivePath ?: throw ProviderMismatchException(path.toString())
        if (!type.isAssignableFrom(CloudFileAttributes::class.java)) {
            throw UnsupportedOperationException(type.toString())
        }
        val entity = getClient(path.accountUuid).resolveSegments(path.pathSegments)
            ?: throw NoSuchFileException(path.toString())
        @Suppress("UNCHECKED_CAST")
        return CloudFileAttributes.from(entity, path) as A
    }

    override fun readAttributes(
        path: Path,
        attributes: String,
        vararg options: LinkOption
    ): Map<String, Any> {
        throw UnsupportedOperationException()
    }

    override fun setAttribute(
        path: Path,
        attribute: String,
        value: Any?,
        vararg options: LinkOption
    ) {
        throw UnsupportedOperationException()
    }

    override fun observe(path: Path, intervalMillis: Long): PathObservable {
        path as? OneDrivePath ?: throw ProviderMismatchException(path.toString())
        return WatchServicePathObservable(path, intervalMillis)
    }

    override fun search(
        directory: Path,
        query: String,
        intervalMillis: Long,
        listener: (List<Path>) -> Unit
    ) {
        directory as? OneDrivePath ?: throw ProviderMismatchException(directory.toString())
        val children = getClient(directory.accountUuid).listChildren(directory.pathSegments, forceRefresh = false)
        listener(children.filter { it.name.contains(query, ignoreCase = true) }.map { directory.resolve(it.name) })
    }
}
