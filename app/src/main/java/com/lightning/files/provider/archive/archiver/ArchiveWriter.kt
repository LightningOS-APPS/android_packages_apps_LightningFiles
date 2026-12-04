/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.provider.archive.archiver

import android.os.Build
import androidx.annotation.RequiresApi
import com.lightning.files.provider.common.PosixFileAttributes
import com.lightning.files.provider.common.PosixFileMode
import com.lightning.files.provider.common.PosixFileType
import com.lightning.files.provider.common.copyTo
import com.lightning.files.provider.common.getLastModifiedTime
import com.lightning.files.provider.common.newInputStream
import com.lightning.files.provider.common.readAttributes
import com.lightning.files.provider.common.readSymbolicLinkByteString
import com.lightning.files.provider.common.size
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.libarchive.Archive
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.tukaani.xz.LZMA2Options
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.attribute.FileTime as JavaFileTime

class ArchiveWriter @Throws(IOException::class) constructor(
    channel: SeekableByteChannel,
    private val format: Int,
    filter: Int,
    private val password: String?,
    private val compressionLevel: Int = 5
) : Closeable {
    private val zipOutputStream: ZipOutputStream?
    private val sevenZOutputFile: SevenZOutputFile?
    private val libArchive: WriteArchive?

    init {
        when {
            format == Archive.FORMAT_ZIP -> {
                zipOutputStream = ZipOutputStream(
                    SeekableChannelOutputStream(channel),
                    password?.takeIf { it.isNotEmpty() }?.toCharArray()
                )
                sevenZOutputFile = null
                libArchive = null
            }
            format == Archive.FORMAT_7ZIP && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N -> {
                zipOutputStream = null
                sevenZOutputFile = createSevenZOutputFile(channel, password, compressionLevel)
                libArchive = null
            }
            else -> {
                zipOutputStream = null
                sevenZOutputFile = null
                libArchive = WriteArchive(channel, format, filter, password, compressionLevel)
            }
        }
    }

    @Throws(IOException::class)
    fun write(file: Path, entryName: Path, intervalMillis: Long, listener: ((Long) -> Unit)?) {
        val name = entryName.toString()
        val lastModifiedTime = file.getLastModifiedTime(LinkOption.NOFOLLOW_LINKS)
        val attributes = file.readAttributes(
            BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        val type = when {
            attributes is PosixFileAttributes -> attributes.type()
            attributes.isDirectory -> PosixFileType.DIRECTORY
            attributes.isSymbolicLink -> PosixFileType.SYMBOLIC_LINK
            else -> PosixFileType.REGULAR_FILE
        }
        val size = file.size(LinkOption.NOFOLLOW_LINKS)

        when {
            zipOutputStream != null -> writeZipEntry(
                zipOutputStream, file, name, lastModifiedTime.toMillis(), type, size,
                intervalMillis, listener
            )
            sevenZOutputFile != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ->
                writeSevenZEntry(
                    sevenZOutputFile, file, name, lastModifiedTime.toMillis(), type, size,
                    intervalMillis, listener
                )
            libArchive != null -> writeLibArchiveEntry(
                libArchive, file, name, lastModifiedTime, attributes, type, size,
                intervalMillis, listener
            )
        }
    }

    @Throws(IOException::class)
    private fun writeZipEntry(
        zipOut: ZipOutputStream,
        file: Path,
        name: String,
        lastModifiedMillis: Long,
        type: PosixFileType,
        size: Long,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ) {
        val isDirectory = type == PosixFileType.DIRECTORY
        val parameters = ZipParameters().apply {
            fileNameInZip = if (isDirectory && !name.endsWith("/")) "$name/" else name
            lastModifiedFileTime = lastModifiedMillis
            if (isDirectory || this@ArchiveWriter.compressionLevel <= 0) {
                compressionMethod = CompressionMethod.STORE
                compressionLevel = CompressionLevel.NO_COMPRESSION
            } else {
                compressionMethod = CompressionMethod.DEFLATE
                compressionLevel = when (this@ArchiveWriter.compressionLevel) {
                    1 -> CompressionLevel.FASTEST
                    5 -> CompressionLevel.NORMAL
                    7 -> CompressionLevel.MAXIMUM
                    else -> CompressionLevel.ULTRA
                }
            }
            if (!isDirectory && !password.isNullOrEmpty()) {
                isEncryptFiles = true
                encryptionMethod = EncryptionMethod.AES
                aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
            }
            if (!isDirectory) {
                entrySize = size
            }
        }
        zipOut.putNextEntry(parameters)
        if (type == PosixFileType.REGULAR_FILE) {
            file.newInputStream(LinkOption.NOFOLLOW_LINKS).use { inputStream ->
                inputStream.copyTo(zipOut, intervalMillis, listener)
            }
        } else {
            listener?.invoke(size)
        }
        zipOut.closeEntry()
    }

    @RequiresApi(Build.VERSION_CODES.N)
    @Throws(IOException::class)
    private fun writeSevenZEntry(
        sevenZ: SevenZOutputFile,
        file: Path,
        name: String,
        lastModifiedMillis: Long,
        type: PosixFileType,
        size: Long,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ) {
        val isDirectory = type == PosixFileType.DIRECTORY
        val entry = SevenZArchiveEntry().apply {
            this.name = name
            this.isDirectory = isDirectory
            setLastModifiedTime(JavaFileTime.fromMillis(lastModifiedMillis))
            if (!isDirectory) {
                this.size = size
            }
        }
        sevenZ.putArchiveEntry(entry)
        if (type == PosixFileType.REGULAR_FILE) {
            val entryOut = object : OutputStream() {
                override fun write(b: Int) {
                    sevenZ.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    sevenZ.write(b, off, len)
                }
            }
            file.newInputStream(LinkOption.NOFOLLOW_LINKS).use { inputStream ->
                inputStream.copyTo(entryOut, intervalMillis, listener)
            }
        } else {
            listener?.invoke(size)
        }
        sevenZ.closeArchiveEntry()
    }

    @Throws(IOException::class)
    private fun writeLibArchiveEntry(
        archive: WriteArchive,
        file: Path,
        name: String,
        lastModifiedTime: java8.nio.file.attribute.FileTime,
        attributes: BasicFileAttributes,
        type: PosixFileType,
        size: Long,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ) {
        val posixAttributes = attributes as? PosixFileAttributes
        val owner = posixAttributes?.owner()
        val group = posixAttributes?.group()
        val mode = posixAttributes?.mode() ?: when {
            attributes.isDirectory -> PosixFileMode.DIRECTORY_DEFAULT
            attributes.isSymbolicLink -> PosixFileMode.SYMBOLIC_LINK_DEFAULT
            else -> PosixFileMode.FILE_DEFAULT
        }
        val symbolicLinkTarget = if (attributes.isSymbolicLink) {
            file.readSymbolicLinkByteString().toString()
        } else {
            null
        }
        archive.Entry(
            name, lastModifiedTime, null, null, type, size, owner, group, mode,
            symbolicLinkTarget
        ).use { archive.writeEntry(it) }
        if (type == PosixFileType.REGULAR_FILE) {
            file.newInputStream(LinkOption.NOFOLLOW_LINKS).use { inputStream ->
                inputStream.copyTo(archive.newDataOutputStream(), intervalMillis, listener)
            }
        } else {
            listener?.invoke(attributes.size())
        }
    }

    @Throws(IOException::class)
    override fun close() {
        var firstException: IOException? = null
        try {
            zipOutputStream?.close()
        } catch (e: IOException) {
            firstException = e
        }
        try {
            sevenZOutputFile?.let {
                it.finish()
                it.close()
            }
        } catch (e: IOException) {
            if (firstException == null) firstException = e
        }
        try {
            libArchive?.close()
        } catch (e: IOException) {
            if (firstException == null) firstException = e
        }
        firstException?.let { throw it }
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

    private class SeekableChannelOutputStream(
        private val channel: SeekableByteChannel
    ) : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val buffer = ByteBuffer.wrap(b, off, len)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
        }

        override fun close() {
            channel.close()
        }
    }

    companion object {
        @RequiresApi(Build.VERSION_CODES.N)
        @Throws(IOException::class)
        private fun createSevenZOutputFile(
            channel: SeekableByteChannel,
            password: String?,
            compressionLevel: Int
        ): SevenZOutputFile {
            val passwordChars = password?.takeIf { it.isNotEmpty() }?.toCharArray()
            val sevenZ = SevenZOutputFile(Java8ToJavaSeekableByteChannel(channel), passwordChars)
            if (compressionLevel <= 0) {
                sevenZ.setContentCompression(SevenZMethod.COPY)
            } else {
                // Keep LZMA2 dictionary size within mobile heap limits (level 7+ allocates 16-64MB+ dict).
                val preset = when (compressionLevel) {
                    1 -> 1
                    5 -> 4
                    7 -> 5
                    else -> 6
                }
                sevenZ.setContentMethods(
                    listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(preset)))
                )
            }
            return sevenZ
        }
    }
}
