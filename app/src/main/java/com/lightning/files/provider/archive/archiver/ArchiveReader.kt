/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.provider.archive.archiver

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.preference.PreferenceManager
import com.lightning.files.R
import com.lightning.files.provider.common.DelegateForceableSeekableByteChannel
import com.lightning.files.provider.common.DelegateInputStream
import com.lightning.files.provider.common.DelegateNonForceableSeekableByteChannel
import com.lightning.files.provider.common.ForceableChannel
import com.lightning.files.provider.common.PosixFileMode
import com.lightning.files.provider.common.PosixFileType
import com.lightning.files.provider.common.newByteChannel
import com.lightning.files.provider.common.newInputStream
import com.lightning.files.provider.root.isRunningAsRoot
import com.lightning.files.provider.root.rootContext
import com.lightning.files.settings.Settings
import com.lightning.files.util.valueCompat
import java8.nio.channels.SeekableByteChannel
import java8.nio.charset.StandardCharsets
import java8.nio.file.Path
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.libarchive.ArchiveException
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.inputstream.ZipInputStream
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.tukaani.xz.CorruptedInputException
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset

class NeedArchivePasswordException(message: String?) : IOException(message)

object ArchiveReader {
    @Throws(IOException::class)
    fun readEntries(
        file: Path,
        passwords: List<String>,
        rootPath: Path
    ): Pair<Map<Path, ReadArchive.Entry>, Map<Path, List<Path>>> {
        val entries = mutableMapOf<Path, ReadArchive.Entry>()
        val rawEntries = readEntries(file, passwords)
        for (entry in rawEntries) {
            var path = rootPath.resolve(entry.name)
            // Normalize an absolute path to prevent path traversal attack.
            if (!path.isAbsolute) {
                // TODO: Will this actually happen?
                throw AssertionError("Path must be absolute: $path")
            }
            if (path.nameCount > 0) {
                path = path.normalize()
                if (path.nameCount == 0) {
                    // Don't allow a path to become the root path only after normalization.
                    continue
                }
            } else {
                if (!entry.isDirectory) {
                    // Ignore a root path that's not a directory
                    continue
                }
            }
            entries.getOrPut(path) { entry }
        }
        entries.getOrPut(rootPath) { createDirectoryEntry("") }
        val tree = mutableMapOf<Path, MutableList<Path>>()
        tree[rootPath] = mutableListOf()
        val paths = entries.keys.toList()
        for (path in paths) {
            var path = path
            while (true) {
                val parentPath = path.parent ?: break
                val entry = entries[path]!!
                if (entry.isDirectory) {
                    tree.getOrPut(path) { mutableListOf() }
                }
                tree.getOrPut(parentPath) { mutableListOf() }.add(path)
                if (entries.containsKey(parentPath)) {
                    break
                }
                entries[parentPath] = createDirectoryEntry(parentPath.toString())
                path = parentPath
            }
        }
        return entries to tree
    }

    private fun createDirectoryEntry(name: String): ReadArchive.Entry {
        require(!name.endsWith("/")) { "name $name should not end with a slash" }
        return ReadArchive.Entry(
            name, false, null, null, null, PosixFileType.DIRECTORY, 0, null, null,
            PosixFileMode.DIRECTORY_DEFAULT, null
        )
    }

    private fun isSevenZFile(file: Path): Boolean =
        file.toString().endsWith(".7z", ignoreCase = true) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

    private fun isZipFile(file: Path): Boolean =
        file.toString().endsWith(".zip", ignoreCase = true)

    @Throws(IOException::class)
    private fun readEntries(file: Path, passwords: List<String>): List<ReadArchive.Entry> {
        if (isSevenZFile(file)) {
            return readSevenZEntries(file, passwords)
        }
        val charset = archiveFileNameCharset
        val (archive, closeable) = openArchive(file, passwords)
        return closeable.use {
            buildList {
                while (true) {
                    this += archive.readEntry(charset) ?: break
                }
            }
        }
    }

    @Throws(IOException::class)
    fun newInputStream(file: Path, passwords: List<String>, entry: ReadArchive.Entry): InputStream? {
        if (isSevenZFile(file)) {
            return openSevenZEntryInputStream(file, passwords, entry)
        }
        val charset = archiveFileNameCharset
        val (archive, closeable) = try {
            openArchive(file, passwords)
        } catch (e: ArchiveException) {
            if (isZipFile(file) && isEncryptionError(e)) {
                return openZip4jEntryInputStream(file, passwords, entry)
            }
            throw e
        }
        var successful = false
        return try {
            while (true) {
                val currentEntry = try {
                    archive.readEntry(charset)
                } catch (e: ArchiveException) {
                    if (isZipFile(file) && isEncryptionError(e)) {
                        closeable.close()
                        return openZip4jEntryInputStream(file, passwords, entry)
                    }
                    throw e
                } ?: break
                if (currentEntry.name != entry.name) {
                    continue
                }
                if (currentEntry.isEncrypted && isZipFile(file)) {
                    if (passwords.isEmpty()) {
                        throw NeedArchivePasswordException("Passphrase required for this entry")
                    }
                    closeable.close()
                    return openZip4jEntryInputStream(file, passwords, entry)
                }
                successful = true
                break
            }
            if (successful) {
                val libArchiveStream = try {
                    archive.newDataInputStream()
                } catch (e: ArchiveException) {
                    if (isZipFile(file) && isEncryptionError(e)) {
                        closeable.close()
                        return openZip4jEntryInputStream(file, passwords, entry)
                    }
                    throw e
                }
                CloseableInputStream(libArchiveStream, closeable)
            } else {
                null
            }
        } finally {
            if (!successful) {
                closeable.close()
            }
        }
    }

    private fun isEncryptionError(e: ArchiveException): Boolean {
        val msg = e.message ?: return false
        return msg.contains("encrypted", ignoreCase = true) ||
            msg.contains("passphrase", ignoreCase = true)
    }

    @RequiresApi(Build.VERSION_CODES.N)
    @Throws(IOException::class)
    private fun readSevenZEntries(file: Path, passwords: List<String>): List<ReadArchive.Entry> {
        val channel = CacheSizeSeekableByteChannel(file.newByteChannel())
        val passwordChars = passwords.lastOrNull()?.toCharArray()
        val sevenZ = try {
            SevenZFile.builder()
                .setSeekableByteChannel(Java8ToJavaSeekableByteChannel(channel))
                .apply {
                    if (passwordChars != null) {
                        setPassword(passwordChars)
                    }
                }
                .get()
        } catch (e: PasswordRequiredException) {
            channel.close()
            throw NeedArchivePasswordException("Passphrase required for this archive").apply {
                initCause(e)
            }
        } catch (e: IOException) {
            channel.close()
            if (e.message?.contains("password", ignoreCase = true) == true ||
                e.message?.contains("encrypted", ignoreCase = true) == true
            ) {
                throw NeedArchivePasswordException(e.message).apply { initCause(e) }
            }
            throw e
        }
        return sevenZ.use {
            buildList {
                for (entry in sevenZ.entries) {
                    val isEncrypted = entry.contentMethods?.any {
                        it.method == SevenZMethod.AES256SHA256
                    } == true
                    val lastModifiedTime = if (entry.hasLastModifiedDate) {
                        FileTime.fromMillis(entry.lastModifiedTime.toMillis())
                    } else {
                        null
                    }
                    val lastAccessTime = if (entry.hasAccessDate) {
                        FileTime.fromMillis(entry.accessTime.toMillis())
                    } else {
                        null
                    }
                    val creationTime = if (entry.hasCreationDate) {
                        FileTime.fromMillis(entry.creationTime.toMillis())
                    } else {
                        null
                    }
                    val type = if (entry.isDirectory) {
                        PosixFileType.DIRECTORY
                    } else {
                        PosixFileType.REGULAR_FILE
                    }
                    val mode = if (entry.isDirectory) {
                        PosixFileMode.DIRECTORY_DEFAULT
                    } else {
                        PosixFileMode.FILE_DEFAULT
                    }
                    this += ReadArchive.Entry(
                        entry.name, isEncrypted, lastModifiedTime, lastAccessTime, creationTime,
                        type, entry.size, null, null, mode, null
                    )
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    @Throws(IOException::class)
    private fun openSevenZEntryInputStream(
        file: Path,
        passwords: List<String>,
        entry: ReadArchive.Entry
    ): InputStream? {
        val channel = CacheSizeSeekableByteChannel(file.newByteChannel())
        val passwordChars = passwords.lastOrNull()?.toCharArray()
        val sevenZ = try {
            SevenZFile.builder()
                .setSeekableByteChannel(Java8ToJavaSeekableByteChannel(channel))
                .apply {
                    if (passwordChars != null) {
                        setPassword(passwordChars)
                    }
                }
                .get()
        } catch (e: PasswordRequiredException) {
            channel.close()
            throw NeedArchivePasswordException("Passphrase required for this entry").apply {
                initCause(e)
            }
        } catch (e: IOException) {
            channel.close()
            throw e
        }
        var successful = false
        return try {
            var matchedEntry: org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry? = null
            while (true) {
                val current = sevenZ.nextEntry ?: break
                if (current.name == entry.name) {
                    matchedEntry = current
                    break
                }
            }
            if (matchedEntry == null) {
                return null
            }
            val isEncrypted = matchedEntry.contentMethods?.any {
                it.method == SevenZMethod.AES256SHA256
            } == true
            if (isEncrypted && passwords.isEmpty()) {
                throw NeedArchivePasswordException("Passphrase required for this entry")
            }
            val stream = sevenZ.getInputStream(matchedEntry)
            successful = true
            SevenZEntryInputStream(stream, sevenZ)
        } catch (e: PasswordRequiredException) {
            throw NeedArchivePasswordException("Passphrase required for this entry").apply {
                initCause(e)
            }
        } finally {
            if (!successful) {
                sevenZ.close()
            }
        }
    }

    @Throws(IOException::class)
    private fun openZip4jEntryInputStream(
        file: Path,
        passwords: List<String>,
        entry: ReadArchive.Entry
    ): InputStream? {
        if (passwords.isEmpty()) {
            throw NeedArchivePasswordException("Passphrase required for this entry")
        }
        val rawStream = file.newInputStream()
        val zipStream = ZipInputStream(rawStream, passwords.last().toCharArray())
        var successful = false
        return try {
            var found = false
            while (true) {
                val header = zipStream.nextEntry ?: break
                if (header.fileName == entry.name || header.fileName.trimEnd('/') == entry.name) {
                    found = true
                    break
                }
            }
            if (!found) {
                return null
            }
            successful = true
            Zip4jEntryInputStream(zipStream)
        } catch (e: ZipException) {
            if (e.type == ZipException.Type.WRONG_PASSWORD ||
                e.message?.contains("password", ignoreCase = true) == true
            ) {
                throw NeedArchivePasswordException("Incorrect passphrase").apply { initCause(e) }
            }
            throw e
        } finally {
            if (!successful) {
                zipStream.close()
            }
        }
    }

    @Throws(IOException::class)
    private fun openArchive(
        file: Path,
        passwords: List<String>
    ): Pair<ReadArchive, ArchiveCloseable> {
        val channel = try {
            CacheSizeSeekableByteChannel(file.newByteChannel())
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
        if (channel != null) {
            var successful = false
            try {
                val archive = ReadArchive(channel, passwords)
                successful = true
                return archive to ArchiveCloseable(archive, channel)
            } finally {
                if (!successful) {
                    channel.close()
                }
            }
        }
        val inputStream = file.newInputStream()
        var successful = false
        try {
            val archive = ReadArchive(inputStream, passwords)
            successful = true
            return archive to ArchiveCloseable(archive, inputStream)
        } finally {
            if (!successful) {
                inputStream.close()
            }
        }
    }

    // size() may be called repeatedly for ZIP and 7Z, so make it cached to improve performance.
    private fun CacheSizeSeekableByteChannel(channel: SeekableByteChannel): SeekableByteChannel =
        if (channel is ForceableChannel) {
            CacheSizeForceableSeekableByteChannel(channel)
        } else {
            CacheSizeNonForceableSeekableByteChannel(channel)
        }

    private class CacheSizeNonForceableSeekableByteChannel(
        channel: SeekableByteChannel
    ) : DelegateNonForceableSeekableByteChannel(channel) {
        private val size: Long by lazy { super.size() }

        override fun size(): Long = size
    }

    private class CacheSizeForceableSeekableByteChannel(
        channel: SeekableByteChannel
    ) : DelegateForceableSeekableByteChannel(channel) {
        private val size: Long by lazy { super.size() }

        override fun size(): Long = size
    }

    private val archiveFileNameCharset: Charset
        get() =
            if (isRunningAsRoot) {
                try {
                    val sharedPreferences =
                        PreferenceManager.getDefaultSharedPreferences(rootContext)
                    val key = rootContext.getString(R.string.pref_key_archive_file_name_encoding)
                    val defaultValue = rootContext.getString(
                        R.string.pref_default_value_archive_file_name_encoding
                    )
                    Charset.forName(sharedPreferences.getString(key, defaultValue)!!)
                } catch (e: Exception) {
                    e.printStackTrace()
                    StandardCharsets.UTF_8
                }
            } else {
                Charset.forName(Settings.ARCHIVE_FILE_NAME_ENCODING.valueCompat)
            }

    private class ArchiveCloseable(
        private val archive: ReadArchive,
        private val closeable: Closeable
    ) : Closeable {
        override fun close() {
            @Suppress("ConvertTryFinallyToUseCall")
            try {
                archive.close()
            } finally {
                closeable.close()
            }
        }
    }

    private class CloseableInputStream(
        inputStream: InputStream,
        private val closeable: Closeable
    ) : DelegateInputStream(inputStream) {
        @Throws(IOException::class)
        override fun close() {
            super.close()

            closeable.close()
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private class SevenZEntryInputStream(
        inputStream: InputStream,
        private val sevenZ: SevenZFile
    ) : DelegateInputStream(inputStream) {
        override fun read(): Int =
            try {
                super.read()
            } catch (e: IOException) {
                throw mapSevenZReadException(e)
            }

        override fun read(b: ByteArray): Int =
            try {
                super.read(b)
            } catch (e: IOException) {
                throw mapSevenZReadException(e)
            }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            try {
                super.read(b, off, len)
            } catch (e: IOException) {
                throw mapSevenZReadException(e)
            }

        private fun mapSevenZReadException(e: IOException): IOException =
            if (e is PasswordRequiredException ||
                e is CorruptedInputException ||
                e.message?.contains("password", ignoreCase = true) == true ||
                e.message?.contains("encrypted", ignoreCase = true) == true ||
                e.message?.contains("CRC", ignoreCase = true) == true ||
                e.message?.contains("corrupt", ignoreCase = true) == true
            ) {
                NeedArchivePasswordException("Incorrect passphrase").apply { initCause(e) }
            } else {
                e
            }

        @Throws(IOException::class)
        override fun close() {
            try {
                try {
                    super.close()
                } catch (e: IOException) {
                    throw mapSevenZReadException(e)
                }
            } finally {
                sevenZ.close()
            }
        }
    }

    private class Zip4jEntryInputStream(
        inputStream: InputStream
    ) : DelegateInputStream(inputStream) {
        override fun read(): Int =
            try {
                super.read()
            } catch (e: IOException) {
                throw mapZipException(e)
            }

        override fun read(b: ByteArray): Int =
            try {
                super.read(b)
            } catch (e: IOException) {
                throw mapZipException(e)
            }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            try {
                super.read(b, off, len)
            } catch (e: IOException) {
                throw mapZipException(e)
            }

        @Throws(IOException::class)
        override fun close() {
            try {
                super.close()
            } catch (e: IOException) {
                throw mapZipException(e)
            }
        }

        private fun mapZipException(e: IOException): IOException =
            if (e is ZipException && (
                    e.type == ZipException.Type.WRONG_PASSWORD ||
                        e.type == ZipException.Type.CHECKSUM_MISMATCH ||
                        e.message?.contains("password", ignoreCase = true) == true ||
                        e.message?.contains("mac", ignoreCase = true) == true ||
                        e.message?.contains("checksum", ignoreCase = true) == true
                    ) ||
                e.message?.contains("Wrong Password", ignoreCase = true) == true
            ) {
                NeedArchivePasswordException("Incorrect passphrase").apply { initCause(e) }
            } else {
                e
            }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private class Java8ToJavaSeekableByteChannel(
        private val delegate: SeekableByteChannel
    ) : java.nio.channels.SeekableByteChannel {
        override fun read(dst: ByteBuffer): Int = delegate.read(dst)
        override fun write(src: ByteBuffer): Int = delegate.write(src)
        override fun position(): Long = delegate.position()
        override fun position(newPosition: Long): java.nio.channels.SeekableByteChannel {
            delegate.position(newPosition)
            return this
        }

        override fun size(): Long = delegate.size()
        override fun truncate(size: Long): java.nio.channels.SeekableByteChannel {
            delegate.truncate(size)
            return this
        }

        override fun isOpen(): Boolean = delegate.isOpen
        override fun close() = delegate.close()
    }
}
