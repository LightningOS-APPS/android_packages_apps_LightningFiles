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
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin minimal BIFF8 (.xls) + OLE2 compound file writer.
 */
internal object Biff8XlsWriter {

    fun write(targetFile: File, sheets: List<SpreadsheetSheet>) {
        val workbookBytes = buildWorkbookStream(sheets)
        val ole2Bytes = wrapInOle2(workbookBytes)
        FileOutputStream(targetFile).use { it.write(ole2Bytes) }
    }

    private fun buildWorkbookStream(sheets: List<SpreadsheetSheet>): ByteArray {
        val uniqueStrings = linkedMapOf<String, Int>()
        for (sheet in sheets) {
            for (row in sheet.rows) {
                for (cell in row) {
                    if (cell.isNotEmpty() && cell.toDoubleOrNull() == null) {
                        uniqueStrings.putIfAbsent(cell, uniqueStrings.size)
                    }
                }
            }
        }

        // Build each sheet's binary stream first so we know their sizes
        val sheetStreams = sheets.map { sheet ->
            val sOut = ByteArrayOutputStream()
            writeRecord(sOut, 0x0809, le16(0x0600) + le16(0x0010) + ByteArray(12)) // BOF worksheet
            val maxRow = sheet.rows.size
            val maxCol = sheet.columnCount.coerceAtLeast(1)
            writeRecord(sOut, 0x0200, le32(0) + le32(maxRow) + le16(0) + le16(maxCol) + le16(0)) // DIMENSIONS
            sheet.rows.forEachIndexed { rIdx, row ->
                row.forEachIndexed { cIdx, cell ->
                    if (cell.isEmpty()) return@forEachIndexed
                    val num = cell.toDoubleOrNull()
                    if (num != null && !num.isNaN() && !num.isInfinite() && (!cell.startsWith("0") || cell == "0" || cell.startsWith("0."))) {
                        val b = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
                        b.putShort(rIdx.toShort())
                        b.putShort(cIdx.toShort())
                        b.putShort(0) // xf
                        b.putDouble(num)
                        writeRecord(sOut, 0x0203, b.array()) // NUMBER
                    } else {
                        val sstIdx = uniqueStrings[cell] ?: 0
                        val b = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                        b.putShort(rIdx.toShort())
                        b.putShort(cIdx.toShort())
                        b.putShort(0) // xf
                        b.putInt(sstIdx)
                        writeRecord(sOut, 0x00FD, b.array()) // LABELSST
                    }
                }
            }
            writeRecord(sOut, 0x000A, ByteArray(0)) // EOF
            sOut.toByteArray()
        }

        // Build Globals header without BoundSheet offsets first, then patch offsets
        val globalsPre = ByteArrayOutputStream()
        writeRecord(globalsPre, 0x0809, le16(0x0600) + le16(0x0005) + ByteArray(12)) // BOF workbook globals
        writeRecord(globalsPre, 0x0042, le16(0x04B0)) // CODEPAGE UTF-16
        writeRecord(globalsPre, 0x00E0, ByteArray(20)) // minimal XF

        val boundSheetEntries = sheets.map { sheet ->
            val name = sheet.name.take(31).ifBlank { "Sheet" }
            val nameBytes = name.toByteArray(StandardCharsets.UTF_16LE)
            val rec = ByteArrayOutputStream()
            rec.write(ByteArray(4)) // offset placeholder
            rec.write(0) // visible
            rec.write(0) // worksheet
            rec.write(name.length)
            rec.write(1) // UTF-16LE
            rec.write(nameBytes)
            rec.toByteArray()
        }

        val sstBytes = buildSstRecords(uniqueStrings.keys.toList())
        val eofRecord = byteArrayOf(0x0A, 0x00, 0x00, 0x00)

        val globalsSize = globalsPre.size() +
            boundSheetEntries.sumOf { 4 + it.size } +
            sstBytes.size +
            eofRecord.size

        val wbOut = ByteArrayOutputStream()
        wbOut.write(globalsPre.toByteArray())
        var runningOffset = globalsSize
        for (i in boundSheetEntries.indices) {
            val bs = boundSheetEntries[i]
            ByteBuffer.wrap(bs).order(ByteOrder.LITTLE_ENDIAN).putInt(0, runningOffset)
            writeRecord(wbOut, 0x0085, bs) // BOUNDSHEET
            runningOffset += sheetStreams[i].size
        }
        wbOut.write(sstBytes)
        wbOut.write(eofRecord)
        for (s in sheetStreams) {
            wbOut.write(s)
        }
        return wbOut.toByteArray()
    }

    private fun buildSstRecords(strings: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val payload = ByteArrayOutputStream()
        payload.write(le32(strings.size))
        payload.write(le32(strings.size))
        for (s in strings) {
            val utf16 = s.toByteArray(StandardCharsets.UTF_16LE)
            val chunk = ByteArrayOutputStream()
            chunk.write(le16(s.length))
            chunk.write(1) // UTF-16LE
            chunk.write(utf16)
            val chunkBytes = chunk.toByteArray()
            if (payload.size() + chunkBytes.size > 8200 && payload.size() > 8) {
                writeRecord(out, if (out.size() == 0) 0x00FC else 0x003C, payload.toByteArray())
                payload.reset()
                payload.write(1) // CONTINUE encoding flag
                payload.write(le16(s.length))
                payload.write(1)
                payload.write(utf16)
                continue
            }
            payload.write(chunkBytes)
        }
        writeRecord(out, if (out.size() == 0) 0x00FC else 0x003C, payload.toByteArray())
        return out.toByteArray()
    }

    private fun wrapInOle2(workbookStream: ByteArray): ByteArray {
        val sectorSize = 512
        val minStreamSize = maxOf(workbookStream.size, 4096) // >= miniCutoff so it uses normal FAT
        val wbSectors = (minStreamSize + sectorSize - 1) / sectorSize
        val dirSector = wbSectors
        val totalDataSectors = dirSector + 1 // +1 for directory sector
        var fatSectorsCount = 1
        while (fatSectorsCount * 128 < totalDataSectors + fatSectorsCount) {
            fatSectorsCount++
        }

        val totalSectors = 1 + totalDataSectors + fatSectorsCount // header + wb + dir + fat
        val image = ByteArray(totalSectors * sectorSize)
        val hdr = ByteBuffer.wrap(image, 0, sectorSize).order(ByteOrder.LITTLE_ENDIAN)

        // OLE2 Magic
        val magic = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte()
        )
        System.arraycopy(magic, 0, image, 0, 8)
        hdr.putShort(0x18, 0x003E) // minor version
        hdr.putShort(0x1A, 0x0003) // major version 3
        hdr.putShort(0x1C, 0xFFFE.toShort()) // little-endian
        hdr.putShort(0x1E, 9) // sector shift (512)
        hdr.putShort(0x20, 6) // mini sector shift (64)
        hdr.putInt(0x2C, fatSectorsCount)
        hdr.putInt(0x30, dirSector)
        hdr.putInt(0x38, 4096) // mini stream cutoff
        hdr.putInt(0x3C, -2) // no miniFAT
        hdr.putInt(0x40, 0)
        hdr.putInt(0x44, -2) // no DIFAT chain
        hdr.putInt(0x48, 0)
        for (i in 0 until 109) {
            hdr.putInt(0x4C + i * 4, if (i < fatSectorsCount) totalDataSectors + i else -1)
        }

        // Write Workbook stream starting at sector 0 (file offset 512)
        System.arraycopy(workbookStream, 0, image, sectorSize, workbookStream.size)

        // Write Directory entries at dirSector
        val dirOff = (1 + dirSector) * sectorSize
        writeDirEntry(image, dirOff, "Root Entry", 5, -2, 0, left = -1, right = -1, child = 1)
        writeDirEntry(image, dirOff + 128, "Workbook", 2, 0, workbookStream.size, left = -1, right = -1, child = -1)

        // Write FAT
        val fatOff = (1 + totalDataSectors) * sectorSize
        val fatBuf = ByteBuffer.wrap(image, fatOff, fatSectorsCount * sectorSize)
            .slice()
            .order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until fatSectorsCount * 128) fatBuf.putInt(i * 4, -1)
        for (s in 0 until wbSectors - 1) fatBuf.putInt(s * 4, s + 1)
        fatBuf.putInt((wbSectors - 1) * 4, -2) // end of Workbook
        fatBuf.putInt(dirSector * 4, -2) // end of Dir
        for (i in 0 until fatSectorsCount) {
            fatBuf.putInt((totalDataSectors + i) * 4, -3) // FATSECT
        }

        return image
    }

    private fun writeDirEntry(
        image: ByteArray,
        offset: Int,
        name: String,
        type: Int,
        startSector: Int,
        size: Int,
        left: Int,
        right: Int,
        child: Int
    ) {
        val nameBytes = name.toByteArray(StandardCharsets.UTF_16LE)
        System.arraycopy(nameBytes, 0, image, offset, nameBytes.size)
        val b = ByteBuffer.wrap(image, offset, 128).slice().order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(0x40, (nameBytes.size + 2).toShort())
        image[offset + 0x42] = type.toByte()
        image[offset + 0x43] = 1 // black
        b.putInt(0x44, left)
        b.putInt(0x48, right)
        b.putInt(0x4C, child)
        b.putInt(0x74, startSector)
        b.putInt(0x78, size)
    }

    private fun writeRecord(out: ByteArrayOutputStream, opcode: Int, data: ByteArray) {
        out.write(opcode and 0xFF)
        out.write((opcode ushr 8) and 0xFF)
        out.write(data.size and 0xFF)
        out.write((data.size ushr 8) and 0xFF)
        out.write(data)
    }

    private fun le16(v: Int): ByteArray = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte()
    )
}
