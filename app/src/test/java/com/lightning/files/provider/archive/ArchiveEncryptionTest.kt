/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.archive

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream

class ArchiveEncryptionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun createAndReadEncryptedZipWithCustomCompressionLevel() {
        val zipFile = tempFolder.newFile("secret.zip")
        val payload = "Hello encrypted zip payload!".repeat(20).toByteArray()
        val password = "StrongZipPassword!123".toCharArray()

        ZipOutputStream(FileOutputStream(zipFile), password).use { zipOut ->
            val params = ZipParameters().apply {
                fileNameInZip = "note.txt"
                compressionMethod = CompressionMethod.DEFLATE
                compressionLevel = CompressionLevel.MAXIMUM
                isEncryptFiles = true
                encryptionMethod = EncryptionMethod.AES
                aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                entrySize = payload.size.toLong()
            }
            zipOut.putNextEntry(params)
            zipOut.write(payload)
            zipOut.closeEntry()
        }

        val reader = ZipFile(zipFile, password)
        assertTrue(reader.isEncrypted)
        val header = reader.getFileHeader("note.txt")
        assertTrue(header.isEncrypted)
        val readBack = reader.getInputStream(header).use { it.readBytes() }
        assertArrayEquals(payload, readBack)
    }

    @Test
    fun createAndReadEncryptedSevenZWithCustomCompressionLevel() {
        val sevenZFile = tempFolder.newFile("secret.7z")
        val payload = "Hello encrypted 7z payload!".repeat(20).toByteArray()
        val password = "Strong7zPassword!456".toCharArray()

        SevenZOutputFile(sevenZFile, password).use { out ->
            out.setContentMethods(
                listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(7)))
            )
            val entry = SevenZArchiveEntry().apply {
                name = "secret.txt"
                size = payload.size.toLong()
            }
            out.putArchiveEntry(entry)
            out.write(payload)
            out.closeArchiveEntry()
            out.finish()
        }

        SevenZFile.builder()
            .setFile(sevenZFile)
            .setPassword(password)
            .get()
            .use { reader ->
                val entry = reader.nextEntry
                assertEquals("secret.txt", entry.name)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(1024)
                while (true) {
                    val read = reader.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
                assertArrayEquals(payload, out.toByteArray())
            }
    }
}
