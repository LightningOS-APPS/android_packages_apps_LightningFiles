/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.viewer.document

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.text.DecimalFormat
import kotlin.math.pow

/**
 * Pure-Kotlin BIFF8 (.xls) reader built on top of [Ole2Reader].
 */
internal object Biff8XlsReader {
    private val NUMBER_FORMAT = DecimalFormat("#.##########")

    private data class BoundSheet(val name: String, val offset: Int)

    fun parse(ole2: Ole2Reader, maxRows: Int, maxCols: Int): List<SpreadsheetSheet> {
        val stream = ole2.readStream("Workbook") ?: ole2.readStream("Book")
            ?: throw IOException("Invalid XLS file: missing Workbook stream")
        val buf = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)

        val boundSheets = mutableListOf<BoundSheet>()
        val sst = mutableListOf<String>()

        var pos = 0
        while (pos + 4 <= stream.size) {
            val opcode = buf.getShort(pos).toInt() and 0xFFFF
            val len = buf.getShort(pos + 2).toInt() and 0xFFFF
            val dataStart = pos + 4
            if (dataStart + len > stream.size) break

            when (opcode) {
                REC_BOUNDSHEET -> {
                    if (len >= 8) {
                        val offset = buf.getInt(dataStart)
                        val name = readBiff8ShortString(stream, dataStart + 6, len - 6)
                        boundSheets += BoundSheet(name.ifBlank { "Sheet ${boundSheets.size + 1}" }, offset)
                    }
                }
                REC_SST -> {
                    parseSst(stream, pos, sst)
                    // Skip any immediately following CONTINUE records already consumed
                    var nextPos = pos + 4 + len
                    while (nextPos + 4 <= stream.size &&
                        (buf.getShort(nextPos).toInt() and 0xFFFF) == REC_CONTINUE
                    ) {
                        val cLen = buf.getShort(nextPos + 2).toInt() and 0xFFFF
                        nextPos += 4 + cLen
                    }
                    pos = nextPos
                    continue
                }
                REC_EOF -> {
                    if (boundSheets.isNotEmpty()) break
                }
            }
            pos = dataStart + len
        }

        if (boundSheets.isEmpty()) {
            return listOf(SpreadsheetSheet("Sheet 1", mutableListOf(), 1))
        }

        val result = mutableListOf<SpreadsheetSheet>()
        for (sheet in boundSheets) {
            val rowsMap = sortedMapOf<Int, MutableMap<Int, String>>()
            var colCount = 1
            var p = sheet.offset
            var lastFormulaCell: Pair<Int, Int>? = null
            while (p + 4 <= stream.size) {
                val op = buf.getShort(p).toInt() and 0xFFFF
                val l = buf.getShort(p + 2).toInt() and 0xFFFF
                val d = p + 4
                if (d + l > stream.size) break
                if (op == REC_EOF) break

                when (op) {
                    REC_LABELSST -> if (l >= 10) {
                        val r = buf.getShort(d).toInt() and 0xFFFF
                        val c = buf.getShort(d + 2).toInt() and 0xFFFF
                        val sstIdx = buf.getInt(d + 6)
                        val v = sst.getOrElse(sstIdx) { "" }
                        putCell(rowsMap, r, c, v, maxRows, maxCols)
                        if (c + 1 > colCount && c < maxCols) colCount = c + 1
                    }
                    REC_LABEL, REC_RSTRING -> if (l >= 8) {
                        val r = buf.getShort(d).toInt() and 0xFFFF
                        val c = buf.getShort(d + 2).toInt() and 0xFFFF
                        val v = readBiff8LongString(stream, d + 6, l - 6)
                        putCell(rowsMap, r, c, v, maxRows, maxCols)
                        if (c + 1 > colCount && c < maxCols) colCount = c + 1
                    }
                    REC_NUMBER -> if (l >= 14) {
                        val r = buf.getShort(d).toInt() and 0xFFFF
                        val c = buf.getShort(d + 2).toInt() and 0xFFFF
                        val num = buf.getDouble(d + 6)
                        putCell(rowsMap, r, c, formatNumber(num), maxRows, maxCols)
                        if (c + 1 > colCount && c < maxCols) colCount = c + 1
                    }
                    REC_RK -> if (l >= 10) {
                        val r = buf.getShort(d).toInt() and 0xFFFF
                        val c = buf.getShort(d + 2).toInt() and 0xFFFF
                        val num = decodeRk(buf.getInt(d + 6))
                        putCell(rowsMap, r, c, formatNumber(num), maxRows, maxCols)
                        if (c + 1 > colCount && c < maxCols) colCount = c + 1
                    }
                    REC_MULRK -> if (l >= 10) {
                        val r = buf.getShort(d).toInt() and 0xFFFF
                        val firstCol = buf.getShort(d + 2).toInt() and 0xFFFF
                        val count = (l - 6) / 6
                        for (i in 0 until count) {
                            val c = firstCol + i
                            val rk = buf.getInt(d + 4 + i * 6 + 2)
                            putCell(rowsMap, r, c, formatNumber(decodeRk(rk)), maxRows, maxCols)
                            if (c + 1 > colCount && c < maxCols) colCount = c + 1
                        }
                    }
                    REC_BOOLERR -> if (l >= 8) {
                        val r = buf.getShort(d).toInt() and 0xFFFF
                        val c = buf.getShort(d + 2).toInt() and 0xFFFF
                        val valByte = stream[d + 6].toInt() and 0xFF
                        val isErr = (stream[d + 7].toInt() and 0xFF) != 0
                        val v = if (isErr) "#ERR" else if (valByte != 0) "TRUE" else "FALSE"
                        putCell(rowsMap, r, c, v, maxRows, maxCols)
                        if (c + 1 > colCount && c < maxCols) colCount = c + 1
                    }
                    REC_FORMULA -> if (l >= 20) {
                        val r = buf.getShort(d).toInt() and 0xFFFF
                        val c = buf.getShort(d + 2).toInt() and 0xFFFF
                        val byte6 = stream[d + 12].toInt() and 0xFF
                        val byte7 = stream[d + 13].toInt() and 0xFF
                        if (byte6 == 0xFF && byte7 == 0xFF) {
                            val kind = stream[d + 6].toInt() and 0xFF
                            when (kind) {
                                0 -> lastFormulaCell = r to c // string follows in REC_STRING
                                1 -> putCell(rowsMap, r, c, if (stream[d + 8].toInt() != 0) "TRUE" else "FALSE", maxRows, maxCols)
                                2 -> putCell(rowsMap, r, c, "#ERR", maxRows, maxCols)
                            }
                        } else {
                            val num = buf.getDouble(d + 6)
                            putCell(rowsMap, r, c, formatNumber(num), maxRows, maxCols)
                        }
                        if (c + 1 > colCount && c < maxCols) colCount = c + 1
                    }
                    REC_STRING -> if (l >= 3 && lastFormulaCell != null) {
                        val (r, c) = lastFormulaCell
                        val v = readBiff8LongString(stream, d, l)
                        putCell(rowsMap, r, c, v, maxRows, maxCols)
                        lastFormulaCell = null
                    }
                }
                if (op != REC_FORMULA) lastFormulaCell = null
                p = d + l
            }

            val maxRowIdx = rowsMap.keys.maxOrNull() ?: -1
            val rows = ArrayList<MutableList<String>>((maxRowIdx + 1).coerceAtLeast(0))
            for (r in 0..maxRowIdx) {
                val cellMap = rowsMap[r]
                if (cellMap == null) {
                    rows.add(mutableListOf())
                } else {
                    rows.add(MutableList(colCount) { c -> cellMap[c].orEmpty() })
                }
            }
            result += SpreadsheetSheet(sheet.name, rows, colCount)
        }
        return result
    }

    private fun putCell(
        rowsMap: MutableMap<Int, MutableMap<Int, String>>,
        row: Int,
        col: Int,
        value: String,
        maxRows: Int,
        maxCols: Int
    ) {
        if (row < 0 || row >= maxRows || col < 0 || col >= maxCols) return
        rowsMap.getOrPut(row) { hashMapOf() }[col] = value
    }

    private fun parseSst(stream: ByteArray, sstRecordPos: Int, out: MutableList<String>) {
        val buf = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)
        val firstLen = buf.getShort(sstRecordPos + 2).toInt() and 0xFFFF
        if (firstLen < 8) return

        // Gather SST + following CONTINUE slices
        val slices = mutableListOf<IntRange>()
        slices += (sstRecordPos + 4 + 8) until (sstRecordPos + 4 + firstLen)
        var p = sstRecordPos + 4 + firstLen
        while (p + 4 <= stream.size && (buf.getShort(p).toInt() and 0xFFFF) == REC_CONTINUE) {
            val cLen = buf.getShort(p + 2).toInt() and 0xFFFF
            if (p + 4 + cLen > stream.size) break
            slices += (p + 4) until (p + 4 + cLen)
            p += 4 + cLen
        }

        val totalStrings = buf.getInt(sstRecordPos + 4 + 4).coerceAtLeast(0)
        var sliceIdx = 0
        var offsetInSlice = slices[0].first

        fun ensureSlice(): Boolean {
            while (sliceIdx < slices.size && offsetInSlice > slices[sliceIdx].last) {
                sliceIdx++
                if (sliceIdx < slices.size) offsetInSlice = slices[sliceIdx].first
            }
            return sliceIdx < slices.size
        }

        fun readUByte(): Int {
            if (!ensureSlice()) return 0
            return stream[offsetInSlice++].toInt() and 0xFF
        }

        fun readUShort(): Int = readUByte() or (readUByte() shl 8)
        fun readInt(): Int = readUByte() or (readUByte() shl 8) or (readUByte() shl 16) or (readUByte() shl 24)

        fun skipBytes(count: Int) {
            var rem = count
            while (rem > 0 && ensureSlice()) {
                val avail = slices[sliceIdx].last - offsetInSlice + 1
                val step = minOf(rem, avail)
                offsetInSlice += step
                rem -= step
            }
        }

        for (i in 0 until totalStrings) {
            if (!ensureSlice()) break
            val charCount = readUShort()
            var flags = readUByte()
            var isUnicode = (flags and 0x01) != 0
            val hasAsian = (flags and 0x04) != 0
            val hasRich = (flags and 0x08) != 0
            val rtCount = if (hasRich) readUShort() else 0
            val extLen = if (hasAsian) readInt() else 0

            val sb = StringBuilder(charCount)
            var charsLeft = charCount
            while (charsLeft > 0 && ensureSlice()) {
                val availBytes = slices[sliceIdx].last - offsetInSlice + 1
                val charSize = if (isUnicode) 2 else 1
                val availChars = availBytes / charSize
                if (availChars == 0) {
                    // Crossed into CONTINUE record; first byte of new slice is encoding flag
                    sliceIdx++
                    if (sliceIdx >= slices.size) break
                    offsetInSlice = slices[sliceIdx].first
                    val contFlag = readUByte()
                    isUnicode = (contFlag and 0x01) != 0
                    continue
                }
                val take = minOf(charsLeft, availChars)
                if (isUnicode) {
                    sb.append(String(stream, offsetInSlice, take * 2, StandardCharsets.UTF_16LE))
                    offsetInSlice += take * 2
                } else {
                    sb.append(String(stream, offsetInSlice, take, Charset.forName("windows-1252")))
                    offsetInSlice += take
                }
                charsLeft -= take
                if (charsLeft > 0 && offsetInSlice > slices[sliceIdx].last) {
                    sliceIdx++
                    if (sliceIdx >= slices.size) break
                    offsetInSlice = slices[sliceIdx].first
                    val contFlag = readUByte()
                    isUnicode = (contFlag and 0x01) != 0
                }
            }
            skipBytes(rtCount * 4 + extLen)
            out += sb.toString()
        }
    }

    private fun readBiff8ShortString(stream: ByteArray, offset: Int, maxLen: Int): String {
        if (maxLen < 2) return ""
        val charCount = stream[offset].toInt() and 0xFF
        val flags = stream[offset + 1].toInt() and 0xFF
        val isUnicode = (flags and 0x01) != 0
        val byteLen = (if (isUnicode) charCount * 2 else charCount).coerceAtMost(maxLen - 2)
        return if (isUnicode) {
            String(stream, offset + 2, byteLen, StandardCharsets.UTF_16LE)
        } else {
            String(stream, offset + 2, byteLen, Charset.forName("windows-1252"))
        }
    }

    private fun readBiff8LongString(stream: ByteArray, offset: Int, maxLen: Int): String {
        if (maxLen < 3) return ""
        val charCount = (stream[offset].toInt() and 0xFF) or ((stream[offset + 1].toInt() and 0xFF) shl 8)
        val flags = stream[offset + 2].toInt() and 0xFF
        val isUnicode = (flags and 0x01) != 0
        val start = offset + 3
        val byteLen = (if (isUnicode) charCount * 2 else charCount).coerceAtMost((offset + maxLen) - start)
        if (byteLen <= 0) return ""
        return if (isUnicode) {
            String(stream, start, byteLen, StandardCharsets.UTF_16LE)
        } else {
            String(stream, start, byteLen, Charset.forName("windows-1252"))
        }
    }

    private fun decodeRk(rk: Int): Double {
        val raw = if ((rk and 0x02) != 0) {
            (rk shr 2).toDouble()
        } else {
            val bits = (rk and 0xFFFFFFFC.toInt()).toLong() shl 32
            java.lang.Double.longBitsToDouble(bits)
        }
        return if ((rk and 0x01) != 0) raw / 100.0 else raw
    }

    private fun formatNumber(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return ""
        if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 1e15) {
            return value.toLong().toString()
        }
        return NUMBER_FORMAT.format(value)
    }

    private const val REC_FORMULA = 0x0006
    private const val REC_EOF = 0x000A
    private const val REC_CONTINUE = 0x003C
    private const val REC_BOUNDSHEET = 0x0085
    private const val REC_MULRK = 0x00BD
    private const val REC_RSTRING = 0x00D6
    private const val REC_SST = 0x00FC
    private const val REC_LABELSST = 0x00FD
    private const val REC_NUMBER = 0x0203
    private const val REC_LABEL = 0x0204
    private const val REC_BOOLERR = 0x0205
    private const val REC_STRING = 0x0207
    private const val REC_RK = 0x027E
}
