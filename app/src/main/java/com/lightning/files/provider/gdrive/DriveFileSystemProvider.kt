/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.gdrive

import com.lightning.files.app.application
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
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileAttribute
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.spi.FileSystemProvider
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

object DriveFileSystemProvider : FileSystemProvider(), PathObservableProvider, Searchable {
    const val SCHEME = "gdrive"

    private val fileSystems = ConcurrentHashMap<String, DriveFileSystem>()
    private val clients = ConcurrentHashMap<String, DriveRestClient>()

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
        return DrivePath(fs, rawPath.toByteString())
    }

    internal fun getOrNewFileSystem(accountUuid: String): DriveFileSystem =
        fileSystems.getOrPut(accountUuid) { DriveFileSystem(this, accountUuid) }

    internal fun removeFileSystem(fileSystem: DriveFileSystem) {
        fileSystems.remove(fileSystem.accountUuid)
    }

    internal fun getClient(accountUuid: String): DriveRestClient =
        clients.getOrPut(accountUuid) { DriveRestClient(application, accountUuid) }

    private fun checkUri(uri: URI) {
        require(uri.scheme.equals(SCHEME, ignoreCase = true)) { "Invalid scheme: ${uri.scheme}" }
    }

    @Throws(IOException::class)
    override fun newInputStream(file: Path, vararg options: OpenOption): InputStream {
        file as? DrivePath ?: throw ProviderMismatchException(file.toString())
        val client = getClient(file.accountUuid)
        val entity = client.resolveSegments(file.pathSegments)
            ?: throw NoSuchFileException(file.toString())
        return client.openMediaInputStream(entity)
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

    @Throws(IOException::class)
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
        file as? DrivePath ?: throw ProviderMismatchException(file.toString())
        val client = getClient(file.accountUuid)
        val isWrite = StandardOpenOption.WRITE in options || StandardOpenOption.APPEND in options
        val existing = client.resolveSegments(file.pathSegments)
        if (!isWrite) {
            val entity = existing ?: throw NoSuchFileException(file.toString())
            return DriveReadSeekableByteChannel(client, entity)
        }
        val parentSegments = file.pathSegments.dropLast(1)
        val parentEntity = client.resolveSegments(parentSegments)
            ?: throw NoSuchFileException(file.parent?.toString() ?: "/")
        val fileName = file.fileName?.toString() ?: throw IOException("Missing file name")
        return DriveWriteSeekableByteChannel(
            context = application,
            accountUuid = file.accountUuid,
            existingFileId = existing?.fileId,
            expectedMd5 = existing?.md5Checksum,
            parentId = parentEntity.fileId,
            fileName = fileName,
            mimeType = "application/octet-stream",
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
        dir as? DrivePath ?: throw ProviderMismatchException(dir.toString())
        val client = getClient(dir.accountUuid)
        val dirEntity = client.resolveSegments(dir.pathSegments)
            ?: throw NoSuchFileException(dir.toString())
        val children = client.listChildren(dirEntity.fileId, forceRefresh = true)
        val paths = children.mapNotNull { entity ->
            val childPath = dir.resolve(entity.name)
            if (filter.accept(childPath)) childPath else null
        }
        return PathListDirectoryStream(paths, filter)
    }

    @Throws(IOException::class)
    override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) {
        dir as? DrivePath ?: throw ProviderMismatchException(dir.toString())
        val client = getClient(dir.accountUuid)
        if (client.resolveSegments(dir.pathSegments) != null) {
            throw FileAlreadyExistsException(dir.toString())
        }
        val parent = client.resolveSegments(dir.pathSegments.dropLast(1))
            ?: throw NoSuchFileException(dir.parent?.toString() ?: "/")
        val name = dir.fileName?.toString() ?: throw IOException("Missing folder name")
        client.createFolder(parent.fileId, name)
        LocalWatchService.onEntryCreated(dir)
    }

    @Throws(IOException::class)
    override fun delete(path: Path) {
        path as? DrivePath ?: throw ProviderMismatchException(path.toString())
        val client = getClient(path.accountUuid)
        val entity = client.resolveSegments(path.pathSegments)
            ?: throw NoSuchFileException(path.toString())
        client.deleteFile(entity.fileId)
        LocalWatchService.onEntryDeleted(path)
    }

    @Throws(IOException::class)
    override fun copy(source: Path, target: Path, vararg options: CopyOption) {
        source as? DrivePath ?: throw ProviderMismatchException(source.toString())
        target as? DrivePath ?: throw ProviderMismatchException(target.toString())
        if (source.accountUuid != target.accountUuid) {
            throw UnsupportedOperationException("Cross-account Drive copy uses stream fallback")
        }
        val client = getClient(source.accountUuid)
        val srcEntity = client.resolveSegments(source.pathSegments)
            ?: throw NoSuchFileException(source.toString())
        val targetParent = client.resolveSegments(target.pathSegments.dropLast(1))
            ?: throw NoSuchFileException(target.parent?.toString() ?: "/")
        val targetName = target.fileName?.toString() ?: srcEntity.name
        val existingTarget = client.resolveSegments(target.pathSegments)
        if (existingTarget != null) {
            if (StandardCopyOption.REPLACE_EXISTING in options) {
                client.deleteFile(existingTarget.fileId)
            } else {
                throw FileAlreadyExistsException(target.toString())
            }
        }
        copyRecursive(client, srcEntity, targetParent.fileId, targetName)
        LocalWatchService.onEntryCreated(target)
    }

    private fun copyRecursive(
        client: DriveRestClient,
        entity: DriveFileEntity,
        targetParentId: String,
        targetName: String
    ) {
        if (!entity.isFolder) {
            client.copyFile(entity.fileId, targetParentId, targetName)
            return
        }
        val newFolder = client.createFolder(targetParentId, targetName)
        val children = client.listChildren(entity.fileId, forceRefresh = true)
        for (child in children) {
            copyRecursive(client, child, newFolder.fileId, child.name)
        }
    }

    @Throws(IOException::class)
    override fun move(source: Path, target: Path, vararg options: CopyOption) {
        source as? DrivePath ?: throw ProviderMismatchException(source.toString())
        target as? DrivePath ?: throw ProviderMismatchException(target.toString())
        if (source.accountUuid != target.accountUuid) {
            throw UnsupportedOperationException("Cross-account Drive move uses stream fallback")
        }
        val client = getClient(source.accountUuid)
        val srcEntity = client.resolveSegments(source.pathSegments)
            ?: throw NoSuchFileException(source.toString())
        val targetParent = client.resolveSegments(target.pathSegments.dropLast(1))
            ?: throw NoSuchFileException(target.parent?.toString() ?: "/")
        val targetName = target.fileName?.toString() ?: srcEntity.name
        val existingTarget = client.resolveSegments(target.pathSegments)
        if (existingTarget != null) {
            if (StandardCopyOption.REPLACE_EXISTING in options) {
                client.deleteFile(existingTarget.fileId)
            } else {
                throw FileAlreadyExistsException(target.toString())
            }
        }
        client.moveFile(srcEntity.fileId, srcEntity.parentId, targetParent.fileId, targetName)
        LocalWatchService.onEntryDeleted(source)
        LocalWatchService.onEntryCreated(target)
    }

    override fun isSameFile(path: Path, path2: Path): Boolean = path == path2

    override fun isHidden(path: Path): Boolean = false

    @Throws(IOException::class)
    override fun getFileStore(path: Path): FileStore {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun checkAccess(path: Path, vararg modes: AccessMode) {
        path as? DrivePath ?: throw ProviderMismatchException(path.toString())
        val client = getClient(path.accountUuid)
        client.resolveSegments(path.pathSegments) ?: throw NoSuchFileException(path.toString())
    }

    override fun <V : FileAttributeView?> getFileAttributeView(
        path: Path,
        type: Class<V>,
        vararg options: LinkOption
    ): V? {
        path as? DrivePath ?: throw ProviderMismatchException(path.toString())
        if (!type.isAssignableFrom(DriveFileAttributeView::class.java)) return null
        @Suppress("UNCHECKED_CAST")
        return DriveFileAttributeView(path, getClient(path.accountUuid)) as V
    }

    @Throws(IOException::class)
    override fun <A : BasicFileAttributes> readAttributes(
        path: Path,
        type: Class<A>,
        vararg options: LinkOption
    ): A {
        path as? DrivePath ?: throw ProviderMismatchException(path.toString())
        if (!type.isAssignableFrom(DriveFileAttributes::class.java)) {
            throw UnsupportedOperationException(type.toString())
        }
        @Suppress("UNCHECKED_CAST")
        return DriveFileAttributeView(path, getClient(path.accountUuid)).readAttributes() as A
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

    @Throws(IOException::class)
    override fun observe(path: Path, intervalMillis: Long): PathObservable {
        path as? DrivePath ?: throw ProviderMismatchException(path.toString())
        return WatchServicePathObservable(path, intervalMillis)
    }

    @Throws(IOException::class)
    override fun search(
        directory: Path,
        query: String,
        intervalMillis: Long,
        listener: (List<Path>) -> Unit
    ) {
        directory as? DrivePath ?: throw ProviderMismatchException(directory.toString())
        val client = getClient(directory.accountUuid)
        val dirEntity = client.resolveSegments(directory.pathSegments) ?: return
        val children = client.listChildren(dirEntity.fileId, forceRefresh = false)
        val matches = children.filter { it.name.contains(query, ignoreCase = true) }
            .map { directory.resolve(it.name) }
        listener(matches)
    }
}
