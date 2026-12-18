/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.viewer.document

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin Compound Binary File Format (OLE2 / CFBF) reader for legacy .xls and .doc files.
 */
internal class Ole2Reader(private val data: ByteArray) {
    private val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    private val sectorSize: Int
    private val miniSectorSize: Int
    private val miniCutoff: Int
    private val fat: IntArray
    private val miniFat: IntArray
    private val rootStream: ByteArray

    data class DirEntry(
        val name: String,
        val type: Int,
        val startSector: Int,
        val size: Long
    )

    private val entries = mutableListOf<DirEntry>()

    init {
        if (data.size < 512) throw IOException("File too small for OLE2 container")
        for (i in MAGIC.indices) {
            if (data[i] != MAGIC[i]) throw IOException("Invalid OLE2 header signature")
        }
        val sectorShift = buf.getShort(0x1E).toInt() and 0xFFFF
        val miniShift = buf.getShort(0x20).toInt() and 0xFFFF
        sectorSize = 1 shl sectorShift
        miniSectorSize = 1 shl miniShift
        val fatSectorCount = buf.getInt(0x2C)
        val firstDirSector = buf.getInt(0x30)
        miniCutoff = buf.getInt(0x38)
        val firstMiniFatSector = buf.getInt(0x3C)
        val miniFatSectorCount = buf.getInt(0x40)
        val firstDifatSector = buf.getInt(0x44)
        val difatSectorCount = buf.getInt(0x48)

        // Collect FAT sector IDs
        val fatSectors = ArrayList<Int>(fatSectorCount.coerceAtLeast(0))
        for (i in 0 until 109) {
            val s = buf.getInt(0x4C + i * 4)
            if (s >= 0 && fatSectors.size < fatSectorCount) fatSectors += s
        }
        var difatSec = firstDifatSector
        var difatRemaining = difatSectorCount
        val intsPerSector = sectorSize / 4
        while (difatSec >= 0 && difatRemaining > 0 && fatSectors.size < fatSectorCount) {
            val off = sectorOffset(difatSec)
            if (off + sectorSize > data.size) break
            for (i in 0 until intsPerSector - 1) {
                val s = buf.getInt(off + i * 4)
                if (s >= 0 && fatSectors.size < fatSectorCount) fatSectors += s
            }
            difatSec = buf.getInt(off + (intsPerSector - 1) * 4)
            difatRemaining--
        }

        // Build FAT
        fat = IntArray(fatSectors.size * intsPerSector) { END_OF_CHAIN }
        for (idx in fatSectors.indices) {
            val off = sectorOffset(fatSectors[idx])
            if (off + sectorSize > data.size) continue
            for (j in 0 until intsPerSector) {
                fat[idx * intsPerSector + j] = buf.getInt(off + j * 4)
            }
        }

        // Read Directory stream
        val dirBytes = readFatChain(firstDirSector, Long.MAX_VALUE)
        val entryCount = dirBytes.size / 128
        val dirBuf = ByteBuffer.wrap(dirBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until entryCount) {
            val base = i * 128
            val nameLen = (dirBuf.getShort(base + 0x40).toInt() and 0xFFFF).coerceIn(0, 64)
            val name = if (nameLen >= 2) {
                String(dirBytes, base, nameLen - 2, StandardCharsets.UTF_16LE)
            } else ""
            val type = dirBytes[base + 0x42].toInt() and 0xFF
            val startSector = dirBuf.getInt(base + 0x74)
            val size = dirBuf.getInt(base + 0x78).toLong() and 0xFFFFFFFFL
            entries += DirEntry(name, type, startSector, size)
        }

        // Build MiniFAT & Root stream
        val root = entries.firstOrNull { it.type == 5 }
        rootStream = if (root != null && root.startSector >= 0 && root.size > 0) {
            readFatChain(root.startSector, root.size)
        } else {
            ByteArray(0)
        }

        val miniFatBytes = if (firstMiniFatSector >= 0 && miniFatSectorCount > 0) {
            readFatChain(firstMiniFatSector, miniFatSectorCount.toLong() * sectorSize)
        } else {
            ByteArray(0)
        }
        val mfBuf = ByteBuffer.wrap(miniFatBytes).order(ByteOrder.LITTLE_ENDIAN)
        miniFat = IntArray(miniFatBytes.size / 4) { mfBuf.getInt(it * 4) }
    }

    fun readStream(name: String): ByteArray? {
        val entry = entries.firstOrNull { it.type == 2 && it.name.equals(name, ignoreCase = true) }
            ?: return null
        if (entry.size <= 0L) return ByteArray(0)
        return if (entry.size < miniCutoff && rootStream.isNotEmpty()) {
            readMiniChain(entry.startSector, entry.size)
        } else {
            readFatChain(entry.startSector, entry.size)
        }
    }

    private fun sectorOffset(sector: Int): Int = (sector + 1) * sectorSize

    private fun readFatChain(startSector: Int, maxLen: Long): ByteArray {
        if (startSector < 0) return ByteArray(0)
        val out = ByteArrayOutputStream()
        var sec = startSector
        var remaining = maxLen
        var guard = 0
        while (sec >= 0 && sec < fat.size && remaining > 0L && guard++ < fat.size + 1) {
            val off = sectorOffset(sec)
            if (off < 0 || off >= data.size) break
            val toRead = minOf(sectorSize.toLong(), remaining, (data.size - off).toLong()).toInt()
            if (toRead <= 0) break
            out.write(data, off, toRead)
            remaining -= toRead
            sec = fat[sec]
        }
        return out.toByteArray()
    }

    private fun readMiniChain(startSector: Int, maxLen: Long): ByteArray {
        if (startSector < 0) return ByteArray(0)
        val out = ByteArrayOutputStream()
        var sec = startSector
        var remaining = maxLen
        var guard = 0
        while (sec >= 0 && sec < miniFat.size && remaining > 0L && guard++ < miniFat.size + 1) {
            val off = sec * miniSectorSize
            if (off < 0 || off >= rootStream.size) break
            val toRead = minOf(miniSectorSize.toLong(), remaining, (rootStream.size - off).toLong()).toInt()
            if (toRead <= 0) break
            out.write(rootStream, off, toRead)
            remaining -= toRead
            sec = miniFat[sec]
        }
        return out.toByteArray()
    }

    companion object {
        private const val END_OF_CHAIN = -2
        private val MAGIC = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte()
        )

        fun open(file: File): Ole2Reader = Ole2Reader(file.readBytes())
    }
}
