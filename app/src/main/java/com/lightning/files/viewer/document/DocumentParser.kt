/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.viewer.document

import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

object DocumentParser {

    @Throws(IOException::class)
    fun parse(file: File, extension: String, mimeType: String?): DocumentContent {
        val ext = resolveExtension(extension, mimeType)
        return when (ext) {
            "pdf" -> parsePdf(file)
            "xlsx", "xlsm" -> parseXlsx(file, ext.uppercase())
            "xls" -> parseXls(file)
            "csv" -> parseCsv(file)
            "docx" -> parseDocx(file)
            "doc" -> parseDoc(file)
            "odt" -> parseOdt(file)
            "rtf" -> parseRtf(file)
            "pptx" -> parsePptx(file)
            "md", "markdown", "mkd" -> parseMarkdown(file)
            "html", "htm" -> parseHtml(file)
            else -> throw IOException("Unsupported document format: $ext")
        }
    }

    fun resolveExtension(extension: String, mimeType: String?): String {
        val ext = extension.lowercase().trimStart('.')
        if (ext in SUPPORTED_EXTENSIONS) return ext
        return when (mimeType?.lowercase()) {
            "application/pdf" -> "pdf"
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
            "application/vnd.ms-excel.sheet.macroenabled.12" -> "xlsm"
            "application/vnd.ms-excel" -> "xls"
            "text/csv", "text/comma-separated-values", "application/csv" -> "csv"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "application/msword" -> "doc"
            "application/vnd.oasis.opendocument.text" -> "odt"
            "application/rtf", "text/rtf" -> "rtf"
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
            "text/markdown", "text/x-markdown" -> "md"
            "text/html" -> "html"
            else -> ext
        }
    }

    private fun parsePdf(file: File): DocumentContent.Pdf {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val count = pfd.use {
            PdfRenderer(it).use { renderer -> renderer.pageCount }
        }
        return DocumentContent.Pdf(file = file, pageCount = count)
    }

    private fun parseXls(file: File): DocumentContent.Spreadsheet {
        val ole2 = Ole2Reader.open(file)
        val parsed = Biff8XlsReader.parse(ole2, MAX_SPREADSHEET_ROWS, MAX_SPREADSHEET_COLS)
        val mutableSheets = parsed.map { s ->
            SpreadsheetSheet(
                name = s.name,
                rows = s.rows.map { it.toMutableList() }.toMutableList(),
                columnCount = s.columnCount
            )
        }.toMutableList()
        return DocumentContent.Spreadsheet(
            sheets = mutableSheets,
            formatBadge = "XLS",
            isEditable = true
        )
    }

    private fun parseXlsx(file: File, badge: String): DocumentContent.Spreadsheet {
        val sheets = mutableListOf<SpreadsheetSheet>()
        ZipFile(file).use { zip ->
            val sharedStrings = readZipEntry(zip, "xl/sharedStrings.xml")?.let {
                parseSharedStrings(it)
            }.orEmpty()
            val rels = readZipEntry(zip, "xl/_rels/workbook.xml.rels")?.let {
                parseRelationships(it, "xl")
            }.orEmpty()

            val sheetRefs = readZipEntry(zip, "xl/workbook.xml")?.let {
                parseWorkbookSheetRefs(it, rels)
            }.orEmpty().ifEmpty {
                zip.entries().asSequence()
                    .map { it.name }
                    .filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
                    .sorted()
                    .mapIndexed { idx, path -> "Sheet ${idx + 1}" to path }
                    .toList()
            }

            for ((sheetName, sheetPath) in sheetRefs) {
                val xmlBytes = readZipEntry(zip, sheetPath) ?: continue
                sheets += parseXlsxSheet(sheetName, sheetPath, xmlBytes, sharedStrings)
            }
        }
        if (sheets.isEmpty()) {
            sheets += SpreadsheetSheet("Sheet 1", mutableListOf(), 1)
        }
        return DocumentContent.Spreadsheet(sheets = sheets, formatBadge = badge, isEditable = true)
    }

    private fun parseSharedStrings(xmlBytes: ByteArray): List<String> {
        val list = mutableListOf<String>()
        val parser = newXmlParser(xmlBytes)
        var inSi = false
        var inText = false
        val sb = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> {
                        inSi = true
                        sb.setLength(0)
                    }
                    "t" -> if (inSi) inText = true
                }
                XmlPullParser.TEXT -> if (inSi && inText) sb.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> when (parser.name) {
                    "t" -> inText = false
                    "si" -> {
                        list += sb.toString()
                        inSi = false
                    }
                }
            }
            event = parser.next()
        }
        return list
    }

    private fun parseWorkbookSheetRefs(
        xmlBytes: ByteArray,
        rels: Map<String, String>
    ): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        val parser = newXmlParser(xmlBytes)
        var event = parser.eventType
        var idx = 1
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "sheet") {
                val name = parser.getAttributeValue(null, "name") ?: "Sheet $idx"
                val rId = parser.getAttributeValue(null, "r:id")
                    ?: parser.getAttributeValue(null, "id")
                val target = rId?.let { rels[it] } ?: "xl/worksheets/sheet$idx.xml"
                result += name to target
                idx++
            }
            event = parser.next()
        }
        return result
    }

    private fun parseXlsxSheet(
        sheetName: String,
        sheetPath: String,
        xmlBytes: ByteArray,
        sharedStrings: List<String>
    ): SpreadsheetSheet {
        val rowsMap = sortedMapOf<Int, MutableMap<Int, String>>()
        var maxCol = 0
        val parser = newXmlParser(xmlBytes)
        var currentRow = -1
        var currentCol = -1
        var cellType = ""
        var inVal = false
        var inInlineText = false
        val valueBuf = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        val rAttr = parser.getAttributeValue(null, "r")?.toIntOrNull()
                        currentRow = if (rAttr != null) rAttr - 1 else currentRow + 1
                    }
                    "c" -> {
                        val ref = parser.getAttributeValue(null, "r")
                        currentCol = if (ref != null) parseColFromRef(ref) else currentCol + 1
                        cellType = parser.getAttributeValue(null, "t").orEmpty()
                        valueBuf.setLength(0)
                    }
                    "v" -> inVal = true
                    "t" -> if (cellType == "inlineStr") inInlineText = true
                }
                XmlPullParser.TEXT -> {
                    if (inVal || inInlineText) valueBuf.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "v" -> inVal = false
                    "t" -> inInlineText = false
                    "c" -> {
                        if (currentRow in 0 until MAX_SPREADSHEET_ROWS &&
                            currentCol in 0 until MAX_SPREADSHEET_COLS
                        ) {
                            val raw = valueBuf.toString()
                            val text = when (cellType) {
                                "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) }.orEmpty()
                                "b" -> if (raw == "1") "TRUE" else "FALSE"
                                else -> raw
                            }
                            if (text.isNotEmpty()) {
                                rowsMap.getOrPut(currentRow) { hashMapOf() }[currentCol] = text
                            }
                            if (currentCol + 1 > maxCol) maxCol = currentCol + 1
                        }
                    }
                }
            }
            event = parser.next()
        }
        val colCount = maxCol.coerceAtLeast(1)
        val lastRow = rowsMap.keys.maxOrNull() ?: -1
        val rows = ArrayList<MutableList<String>>((lastRow + 1).coerceAtLeast(0))
        for (r in 0..lastRow) {
            val map = rowsMap[r]
            if (map == null) {
                rows.add(MutableList(colCount) { "" })
            } else {
                rows.add(MutableList(colCount) { c -> map[c].orEmpty() })
            }
        }
        return SpreadsheetSheet(sheetName, rows, colCount, zipEntryPath = sheetPath)
    }

    private fun parseColFromRef(ref: String): Int {
        var col = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
            } else break
        }
        return (col - 1).coerceAtLeast(0)
    }

    private fun parseCsv(file: File): DocumentContent.Spreadsheet {
        var text = file.readText(StandardCharsets.UTF_8)
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1)
        }
        val delimiter = detectCsvDelimiter(text)
        val rows = mutableListOf<MutableList<String>>()
        var currentRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length && rows.size < MAX_SPREADSHEET_ROWS) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    delimiter -> {
                        currentRow += cell.toString()
                        cell.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < text.length && text[i + 1] == '\n') i++
                        currentRow += cell.toString()
                        cell.setLength(0)
                        rows += currentRow
                        currentRow = mutableListOf()
                    }
                    '\n' -> {
                        currentRow += cell.toString()
                        cell.setLength(0)
                        rows += currentRow
                        currentRow = mutableListOf()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow += cell.toString()
            rows += currentRow
        }
        val maxCols = rows.maxOfOrNull { it.size }?.coerceAtLeast(1) ?: 1
        for (row in rows) {
            while (row.size < maxCols) row.add("")
        }
        return DocumentContent.Spreadsheet(
            sheets = mutableListOf(
                SpreadsheetSheet(
                    name = file.nameWithoutExtension.ifBlank { "CSV" },
                    rows = rows,
                    columnCount = maxCols
                )
            ),
            formatBadge = "CSV",
            isEditable = true
        )
    }

    private fun detectCsvDelimiter(text: String): Char {
        val sample = text.lineSequence().take(5).joinToString("\n")
        val candidates = charArrayOf(',', ';', '\t', '|')
        return candidates.maxByOrNull { delim ->
            var count = 0
            var inQuotes = false
            for (c in sample) {
                if (c == '"') inQuotes = !inQuotes
                else if (!inQuotes && c == delim) count++
            }
            count
        } ?: ','
    }

    private fun parseDocx(file: File): DocumentContent.Word {
        val blocks = mutableListOf<WordBlock>()
        ZipFile(file).use { zip ->
            val rels = readZipEntry(zip, "word/_rels/document.xml.rels")?.let {
                parseRelationships(it, "word")
            }.orEmpty()
            val docXml = readZipEntry(zip, "word/document.xml")
                ?: throw IOException("Invalid DOCX: missing word/document.xml")

            val parser = newXmlParser(docXml)
            var inTable = false
            var tableRows = mutableListOf<MutableList<String>>()
            var tableCellSb: StringBuilder? = null

            var inPara = false
            var headingLevel = 0
            var isBullet = false
            var bulletLevel = 0
            var paraRuns = mutableListOf<TextRun>()

            var inRun = false
            var bold = false
            var italic = false
            var underline = false
            var colorRgb: Int? = null
            var inText = false
            val textBuf = StringBuilder()

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "w:tbl" -> if (!inTable) {
                            inTable = true
                            tableRows = mutableListOf()
                        }
                        "w:tr" -> if (inTable) tableRows += mutableListOf<String>()
                        "w:tc" -> if (inTable) tableCellSb = StringBuilder()
                        "w:p" -> if (!inTable) {
                            inPara = true
                            headingLevel = 0
                            isBullet = false
                            bulletLevel = 0
                            paraRuns = mutableListOf()
                        }
                        "w:pStyle" -> if (inPara) {
                            val v = parser.getAttributeValue(null, "w:val").orEmpty().lowercase()
                            if (v.startsWith("heading") || v.startsWith("title")) {
                                headingLevel = v.filter { it.isDigit() }.toIntOrNull()?.coerceIn(1, 4) ?: 1
                            }
                        }
                        "w:numPr" -> if (inPara) isBullet = true
                        "w:ilvl" -> if (inPara) {
                            bulletLevel = parser.getAttributeValue(null, "w:val")?.toIntOrNull() ?: 0
                        }
                        "w:r" -> {
                            inRun = true
                            bold = false
                            italic = false
                            underline = false
                            colorRgb = null
                            textBuf.setLength(0)
                        }
                        "w:b" -> if (inRun) {
                            bold = parser.getAttributeValue(null, "w:val") != "0"
                        }
                        "w:i" -> if (inRun) {
                            italic = parser.getAttributeValue(null, "w:val") != "0"
                        }
                        "w:u" -> if (inRun) {
                            val v = parser.getAttributeValue(null, "w:val")
                            underline = v == null || !v.equals("none", ignoreCase = true)
                        }
                        "w:color" -> if (inRun) {
                            colorRgb = parser.getAttributeValue(null, "w:val")?.let { parseHexColor(it) }
                        }
                        "w:t", "w:delText" -> if (inRun) inText = true
                        "w:tab" -> if (inRun) textBuf.append('\t')
                        "w:br" -> if (inRun) textBuf.append('\n')
                        "a:blip" -> if (!inTable) {
                            val embedId = parser.getAttributeValue(null, "r:embed")
                            val imgPath = embedId?.let { rels[it] }
                            if (imgPath != null) {
                                readZipEntry(zip, imgPath)?.let { imgBytes ->
                                    if (imgBytes.isNotEmpty()) blocks += WordBlock.Image(imgBytes)
                                }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inRun && inText) textBuf.append(parser.text.orEmpty())
                    }
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "w:t", "w:delText" -> inText = false
                        "w:r" -> {
                            val txt = textBuf.toString()
                            if (txt.isNotEmpty()) {
                                if (inTable && tableCellSb != null) {
                                    tableCellSb.append(txt)
                                } else if (inPara) {
                                    paraRuns += TextRun(txt, bold, italic, underline, colorRgb)
                                }
                            }
                            inRun = false
                        }
                        "w:p" -> {
                            if (inTable && tableCellSb != null && tableCellSb.isNotEmpty()) {
                                tableCellSb.append('\n')
                            } else if (inPara) {
                                if (paraRuns.isNotEmpty()) {
                                    blocks += when {
                                        headingLevel > 0 -> WordBlock.Heading(headingLevel, paraRuns)
                                        isBullet -> WordBlock.Bullet(bulletLevel, paraRuns)
                                        else -> WordBlock.Paragraph(paraRuns)
                                    }
                                }
                                inPara = false
                            }
                        }
                        "w:tc" -> {
                            if (inTable && tableRows.isNotEmpty()) {
                                tableRows.last().add(tableCellSb?.toString()?.trim().orEmpty())
                            }
                            tableCellSb = null
                        }
                        "w:tbl" -> {
                            if (inTable && tableRows.isNotEmpty()) {
                                blocks += WordBlock.Table(tableRows)
                            }
                            inTable = false
                        }
                    }
                }
                event = parser.next()
            }
        }
        return DocumentContent.Word(blocks = blocks, formatBadge = "DOCX", isEditable = true)
    }

    private fun parseDoc(file: File): DocumentContent.Word {
        val text = runCatching { extractDocTextViaOle2(file) }.getOrElse { "" }
        val blocks = text
            .split('\r', '\n')
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .map { line -> WordBlock.Paragraph(listOf(TextRun(line))) }
            .toMutableList<WordBlock>()
        if (blocks.isEmpty()) {
            throw IOException("Could not extract readable text from .doc file")
        }
        return DocumentContent.Word(blocks = blocks, formatBadge = "DOC", isEditable = false)
    }

    private fun extractDocTextViaOle2(file: File): String {
        val ole2 = Ole2Reader.open(file)
        val wordBytes = ole2.readStream("WordDocument")
            ?: throw IOException("Invalid DOC: missing WordDocument stream")
        if (wordBytes.size < 0x200) return ""
        val fib = ByteBuffer.wrap(wordBytes).order(ByteOrder.LITTLE_ENDIAN)
        val flags = fib.getShort(0x000A).toInt() and 0xFFFF
        val tableName = if ((flags and 0x0200) != 0) "1Table" else "0Table"
        val tableEntry = ole2.readStream(tableName)
        if (tableEntry != null && wordBytes.size > 0x01AA) {
            val fcClx = fib.getInt(0x01A2)
            val lcbClx = fib.getInt(0x01A6)
            if (fcClx >= 0 && lcbClx > 0 && fcClx + lcbClx <= tableEntry.size) {
                val extracted = parseDocPieceTable(wordBytes, tableEntry, fcClx, lcbClx)
                if (extracted.isNotBlank()) return extracted
            }
        }
        return extractPrintableFallback(wordBytes)
    }

    private fun parseDocPieceTable(
        wordBytes: ByteArray,
        tableBytes: ByteArray,
        fcClx: Int,
        lcbClx: Int
    ): String {
        var pos = fcClx
        val end = fcClx + lcbClx
        while (pos < end) {
            val clxt = tableBytes[pos].toInt() and 0xFF
            if (clxt == 1) {
                if (pos + 3 > end) break
                val cb = ByteBuffer.wrap(tableBytes, pos + 1, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                pos += 3 + cb
            } else if (clxt == 2) {
                if (pos + 5 > end) break
                val lcb = ByteBuffer.wrap(tableBytes, pos + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val pcdStart = pos + 5
                if (lcb < 4 || pcdStart + lcb > end) break
                val n = (lcb - 4) / 12
                if (n <= 0) break
                val cpBuf = ByteBuffer.wrap(tableBytes, pcdStart, (n + 1) * 4).order(ByteOrder.LITTLE_ENDIAN)
                val cps = IntArray(n + 1) { cpBuf.int }
                val sb = StringBuilder()
                val pcdBase = pcdStart + (n + 1) * 4
                for (i in 0 until n) {
                    val charCount = cps[i + 1] - cps[i]
                    if (charCount <= 0) continue
                    val fcRaw = ByteBuffer.wrap(tableBytes, pcdBase + i * 8 + 2, 4)
                        .order(ByteOrder.LITTLE_ENDIAN).int
                    val isAnsi = (fcRaw and 0x40000000) != 0
                    val offset = if (isAnsi) (fcRaw and 0x3FFFFFFF) / 2 else (fcRaw and 0x3FFFFFFF)
                    val byteLen = if (isAnsi) charCount else charCount * 2
                    if (offset < 0 || offset + byteLen > wordBytes.size) continue
                    val piece = if (isAnsi) {
                        String(wordBytes, offset, byteLen, Charset.forName("windows-1252"))
                    } else {
                        String(wordBytes, offset, byteLen, StandardCharsets.UTF_16LE)
                    }
                    sb.append(piece)
                }
                return cleanDocControlChars(sb.toString())
            } else {
                break
            }
        }
        return ""
    }

    private fun cleanDocControlChars(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '\r', '\u0007', '\u000B', '\u000C' -> sb.append('\n')
                '\t' -> sb.append('\t')
                else -> if (ch >= ' ') sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun extractPrintableFallback(bytes: ByteArray): String {
        val sb = StringBuilder()
        var run = StringBuilder()
        for (b in bytes) {
            val c = (b.toInt() and 0xFF).toChar()
            if (c in ' '..'~' || c == '\r' || c == '\n' || c == '\t') {
                run.append(c)
            } else {
                if (run.length >= 16) sb.append(run).append('\n')
                run = StringBuilder()
            }
        }
        if (run.length >= 16) sb.append(run)
        return sb.toString()
    }

    private fun parseOdt(file: File): DocumentContent.Word {
        var contentXml: ByteArray? = null
        ZipInputStream(BufferedInputStream(FileInputStream(file))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name == "content.xml") {
                    contentXml = zis.readBytes()
                    break
                }
                entry = zis.nextEntry
            }
        }
        val xmlBytes = contentXml ?: throw IOException("Invalid ODT: missing content.xml")
        val blocks = mutableListOf<WordBlock>()
        val parser = newXmlParser(xmlBytes)

        var inParagraph = false
        var isHeading = false
        var headingLevel = 1
        var listDepth = 0
        var inTable = false
        var currentTableRows = mutableListOf<MutableList<String>>()
        var currentCellText: StringBuilder? = null
        var currentRuns = mutableListOf<TextRun>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "text:list" -> listDepth++
                        "table:table" -> {
                            inTable = true
                            currentTableRows = mutableListOf()
                        }
                        "table:table-row" -> if (inTable) currentTableRows += mutableListOf<String>()
                        "table:table-cell" -> if (inTable) currentCellText = StringBuilder()
                        "text:h" -> {
                            if (!inTable) {
                                inParagraph = true
                                isHeading = true
                                headingLevel = parser.getAttributeValue(null, "text:outline-level")
                                    ?.toIntOrNull()?.coerceIn(1, 4) ?: 1
                                currentRuns = mutableListOf()
                            }
                        }
                        "text:p" -> {
                            if (!inTable) {
                                inParagraph = true
                                isHeading = false
                                currentRuns = mutableListOf()
                            }
                        }
                        "text:s" -> {
                            val count = parser.getAttributeValue(null, "text:c")?.toIntOrNull() ?: 1
                            val spaces = " ".repeat(count.coerceAtMost(64))
                            currentCellText?.append(spaces)
                            if (inParagraph) currentRuns += TextRun(spaces)
                        }
                        "text:tab" -> {
                            currentCellText?.append('\t')
                            if (inParagraph) currentRuns += TextRun("\t")
                        }
                        "text:line-break" -> {
                            currentCellText?.append('\n')
                            if (inParagraph) currentRuns += TextRun("\n")
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val txt = parser.text.orEmpty()
                    if (txt.isNotEmpty()) {
                        if (inTable && currentCellText != null) {
                            currentCellText.append(txt)
                        } else if (inParagraph) {
                            currentRuns += TextRun(txt)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "text:list" -> if (listDepth > 0) listDepth--
                        "table:table-cell" -> {
                            if (inTable && currentTableRows.isNotEmpty()) {
                                currentTableRows.last().add(currentCellText?.toString()?.trim().orEmpty())
                            }
                            currentCellText = null
                        }
                        "table:table" -> {
                            if (currentTableRows.isNotEmpty()) blocks += WordBlock.Table(currentTableRows)
                            inTable = false
                        }
                        "text:h", "text:p" -> {
                            if (inParagraph && currentRuns.any { it.text.isNotBlank() }) {
                                when {
                                    isHeading -> blocks += WordBlock.Heading(headingLevel, currentRuns)
                                    listDepth > 0 -> blocks += WordBlock.Bullet((listDepth - 1).coerceAtLeast(0), currentRuns)
                                    else -> blocks += WordBlock.Paragraph(currentRuns)
                                }
                            }
                            inParagraph = false
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        return DocumentContent.Word(blocks = blocks, formatBadge = "ODT", isEditable = true)
    }

    private fun parseRtf(file: File): DocumentContent.Word {
        val raw = file.readText(Charset.forName("windows-1252"))
        val blocks = mutableListOf<WordBlock>()
        var currentRuns = mutableListOf<TextRun>()
        val sb = StringBuilder()

        data class RtfState(
            var bold: Boolean = false,
            var italic: Boolean = false,
            var underline: Boolean = false,
            var ucSkip: Int = 1,
            var skipGroup: Boolean = false
        )

        val stack = ArrayDeque<RtfState>()
        var state = RtfState()

        fun flushRun() {
            if (sb.isNotEmpty()) {
                currentRuns += TextRun(
                    text = sb.toString(),
                    bold = state.bold,
                    italic = state.italic,
                    underline = state.underline
                )
                sb.setLength(0)
            }
        }

        fun flushParagraph() {
            flushRun()
            if (currentRuns.any { it.text.isNotBlank() }) {
                blocks += WordBlock.Paragraph(currentRuns)
            }
            currentRuns = mutableListOf()
        }

        var i = 0
        var skipChars = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (skipChars > 0 && ch != '{' && ch != '}' && ch != '\\') {
                skipChars--
                i++
                continue
            }
            when (ch) {
                '{' -> {
                    flushRun()
                    stack.addLast(state.copy())
                    i++
                }
                '}' -> {
                    flushRun()
                    if (stack.isNotEmpty()) state = stack.removeLast()
                    skipChars = 0
                    i++
                }
                '\\' -> {
                    if (i + 1 >= raw.length) break
                    val next = raw[i + 1]
                    when {
                        next == '\\' || next == '{' || next == '}' -> {
                            if (!state.skipGroup) sb.append(next)
                            i += 2
                        }
                        next == '*' -> {
                            state.skipGroup = true
                            i += 2
                        }
                        next == '\'' && i + 3 < raw.length -> {
                            val hex = raw.substring(i + 2, i + 4).toIntOrNull(16)
                            if (!state.skipGroup && hex != null) {
                                sb.append(String(byteArrayOf(hex.toByte()), Charset.forName("windows-1252")))
                            }
                            i += 4
                        }
                        next == '~' -> {
                            if (!state.skipGroup) sb.append('\u00A0')
                            i += 2
                        }
                        next == '-' -> i += 2
                        next == '_' -> {
                            if (!state.skipGroup) sb.append('-')
                            i += 2
                        }
                        next.isLetter() -> {
                            var j = i + 1
                            while (j < raw.length && raw[j].isLetter()) j++
                            val word = raw.substring(i + 1, j)
                            val paramStart = j
                            if (j < raw.length && (raw[j] == '-' || raw[j].isDigit())) {
                                j++
                                while (j < raw.length && raw[j].isDigit()) j++
                            }
                            val param = raw.substring(paramStart, j).toIntOrNull()
                            if (j < raw.length && raw[j] == ' ') j++
                            if (!state.skipGroup) {
                                when (word) {
                                    "fonttbl", "colortbl", "stylesheet", "info", "pict", "object", "header", "footer", "fldinst" -> {
                                        state.skipGroup = true
                                    }
                                    "par", "line" -> flushParagraph()
                                    "tab" -> sb.append('\t')
                                    "emdash" -> sb.append('—')
                                    "endash" -> sb.append('–')
                                    "lquote" -> sb.append('‘')
                                    "rquote" -> sb.append('’')
                                    "ldblquote" -> sb.append('“')
                                    "rdblquote" -> sb.append('”')
                                    "bullet" -> sb.append('•')
                                    "b" -> {
                                        flushRun()
                                        state.bold = param != 0
                                    }
                                    "i" -> {
                                        flushRun()
                                        state.italic = param != 0
                                    }
                                    "ul" -> {
                                        flushRun()
                                        state.underline = param != 0
                                    }
                                    "ulnone" -> {
                                        flushRun()
                                        state.underline = false
                                    }
                                    "uc" -> state.ucSkip = param ?: 1
                                    "u" -> {
                                        if (param != null) {
                                            val code = if (param < 0) param + 65536 else param
                                            sb.append(code.toChar())
                                            skipChars = state.ucSkip
                                        }
                                    }
                                }
                            }
                            i = j
                        }
                        else -> i += 2
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (!state.skipGroup) sb.append(ch)
                    i++
                }
            }
        }
        flushParagraph()
        return DocumentContent.Word(blocks = blocks, formatBadge = "RTF", isEditable = true)
    }

    private fun parsePptx(file: File): DocumentContent.Presentation {
        val slides = mutableListOf<PresentationSlide>()
        ZipFile(file).use { zip ->
            val presRels = readZipEntry(zip, "ppt/_rels/presentation.xml.rels")?.let {
                parseRelationships(it, "ppt")
            }.orEmpty()

            val slidePaths = readZipEntry(zip, "ppt/presentation.xml")?.let {
                parsePresentationSlidePaths(it, presRels)
            }.orEmpty().ifEmpty {
                zip.entries().asSequence()
                    .map { it.name }
                    .filter { it.matches(Regex("""ppt/slides/slide\d+\.xml""")) }
                    .sortedBy { it.removePrefix("ppt/slides/slide").removeSuffix(".xml").toIntOrNull() ?: 0 }
                    .toList()
            }

            slidePaths.forEachIndexed { index, slidePath ->
                val slideXml = readZipEntry(zip, slidePath) ?: return@forEachIndexed
                val slideFileName = slidePath.substringAfterLast('/')
                val slideRels = readZipEntry(zip, "ppt/slides/_rels/$slideFileName.rels")?.let {
                    parseRelationships(it, "ppt/slides")
                }.orEmpty()

                val elements = parseSlideElements(slideXml, zip, slideRels)
                val title = (elements.firstOrNull { (it as? SlideElement.TextBox)?.isTitle == true }
                    as? SlideElement.TextBox)
                    ?.paragraphs?.firstOrNull()?.joinToString("") { it.text }?.trim()

                val notesPath = slideRels.values.firstOrNull { it.contains("notesSlides/") }
                val notes = notesPath?.let { readZipEntry(zip, it) }?.let { parseNotesText(it) }

                slides += PresentationSlide(
                    index = index,
                    title = title,
                    elements = elements,
                    notes = notes,
                    slideZipPath = slidePath,
                    notesZipPath = notesPath
                )
            }
        }
        return DocumentContent.Presentation(slides = slides, formatBadge = "PPTX", isEditable = true)
    }

    private fun parsePresentationSlidePaths(
        xmlBytes: ByteArray,
        rels: Map<String, String>
    ): List<String> {
        val list = mutableListOf<String>()
        val parser = newXmlParser(xmlBytes)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "p:sldId") {
                val rId = parser.getAttributeValue(null, "r:id")
                val target = rId?.let { rels[it] }
                if (target != null) list += target
            }
            event = parser.next()
        }
        return list
    }

    private fun parseSlideElements(
        xmlBytes: ByteArray,
        zip: ZipFile,
        rels: Map<String, String>
    ): MutableList<SlideElement> {
        val elements = mutableListOf<SlideElement>()
        val parser = newXmlParser(xmlBytes)

        var inTable = false
        var tableRows = mutableListOf<MutableList<String>>()
        var tableCellSb: StringBuilder? = null

        var inShape = false
        var isTitle = false
        var shapeParas = mutableListOf<MutableList<TextRun>>()
        var currentPara: MutableList<TextRun>? = null
        var inRun = false
        var bold = false
        var italic = false
        var underline = false
        var inText = false
        val textBuf = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "a:tbl" -> if (!inTable) {
                        inTable = true
                        tableRows = mutableListOf()
                    }
                    "a:tr" -> if (inTable) tableRows += mutableListOf<String>()
                    "a:tc" -> if (inTable) tableCellSb = StringBuilder()
                    "p:sp" -> if (!inTable) {
                        inShape = true
                        isTitle = false
                        shapeParas = mutableListOf()
                    }
                    "p:ph" -> if (inShape) {
                        val t = parser.getAttributeValue(null, "type").orEmpty()
                        if (t == "title" || t == "ctrTitle") isTitle = true
                    }
                    "a:p" -> if (inShape && !inTable) {
                        currentPara = mutableListOf()
                    }
                    "a:r" -> {
                        inRun = true
                        bold = false
                        italic = false
                        underline = false
                        textBuf.setLength(0)
                    }
                    "a:rPr" -> if (inRun) {
                        bold = parser.getAttributeValue(null, "b") == "1"
                        italic = parser.getAttributeValue(null, "i") == "1"
                        val u = parser.getAttributeValue(null, "u")
                        underline = u != null && u != "none"
                    }
                    "a:t" -> if (inRun) inText = true
                    "a:br" -> if (inRun) textBuf.append('\n')
                    "a:blip" -> if (!inTable) {
                        val embedId = parser.getAttributeValue(null, "r:embed")
                        val imgPath = embedId?.let { rels[it] }
                        if (imgPath != null) {
                            readZipEntry(zip, imgPath)?.let { imgBytes ->
                                if (imgBytes.isNotEmpty()) elements += SlideElement.Image(imgBytes)
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> if (inRun && inText) textBuf.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> when (parser.name) {
                    "a:t" -> inText = false
                    "a:r" -> {
                        val txt = textBuf.toString()
                        if (txt.isNotEmpty()) {
                            if (inTable && tableCellSb != null) {
                                tableCellSb.append(txt)
                            } else {
                                currentPara?.add(TextRun(txt, bold, italic, underline))
                            }
                        }
                        inRun = false
                    }
                    "a:p" -> {
                        if (inTable && tableCellSb != null && tableCellSb.isNotEmpty()) {
                            tableCellSb.append('\n')
                        } else if (inShape && currentPara != null) {
                            if (currentPara.isNotEmpty()) shapeParas += currentPara
                            currentPara = null
                        }
                    }
                    "p:sp" -> {
                        if (inShape && shapeParas.isNotEmpty()) {
                            elements += SlideElement.TextBox(shapeParas, isTitle = isTitle)
                        }
                        inShape = false
                    }
                    "a:tc" -> {
                        if (inTable && tableRows.isNotEmpty()) {
                            tableRows.last().add(tableCellSb?.toString()?.trim().orEmpty())
                        }
                        tableCellSb = null
                    }
                    "a:tbl" -> {
                        if (inTable && tableRows.isNotEmpty()) {
                            elements += SlideElement.Table(tableRows)
                        }
                        inTable = false
                    }
                }
            }
            event = parser.next()
        }
        return elements
    }

    private fun parseNotesText(xmlBytes: ByteArray): String? {
        val sb = StringBuilder()
        val parser = newXmlParser(xmlBytes)
        var inText = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> if (parser.name == "a:t") inText = true
                XmlPullParser.TEXT -> if (inText) sb.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> when (parser.name) {
                    "a:t" -> inText = false
                    "a:p" -> if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
                }
            }
            event = parser.next()
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun parseRelationships(xmlBytes: ByteArray, baseDir: String): Map<String, String> {
        val map = hashMapOf<String, String>()
        val parser = newXmlParser(xmlBytes)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val target = parser.getAttributeValue(null, "Target")
                if (id != null && target != null) {
                    map[id] = normalizeZipTarget(baseDir, target)
                }
            }
            event = parser.next()
        }
        return map
    }

    private fun normalizeZipTarget(baseDir: String, target: String): String {
        if (target.startsWith("/")) return target.trimStart('/')
        val parts = (baseDir.split('/') + target.split('/')).filter { it.isNotEmpty() }
        val resolved = ArrayDeque<String>()
        for (p in parts) {
            when (p) {
                "." -> Unit
                ".." -> if (resolved.isNotEmpty()) resolved.removeLast()
                else -> resolved.addLast(p)
            }
        }
        return resolved.joinToString("/")
    }

    private fun readZipEntry(zip: ZipFile, name: String): ByteArray? {
        val entry = zip.getEntry(name) ?: return null
        return zip.getInputStream(entry).use { it.readBytes() }
    }

    private fun newXmlParser(xmlBytes: ByteArray): XmlPullParser =
        Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
        }

    private fun parseHexColor(hex: String): Int? {
        val cleaned = hex.trim().removePrefix("#")
        if (cleaned.length != 6 || cleaned.equals("auto", ignoreCase = true)) return null
        return runCatching { Color.parseColor("#$cleaned") }.getOrNull()
    }

    private const val MAX_SPREADSHEET_ROWS = 5000
    private const val MAX_SPREADSHEET_COLS = 100

    private fun parseMarkdown(file: File): DocumentContent.Word {
        val text = file.readText(StandardCharsets.UTF_8)
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = mutableListOf<WordBlock>()
        val dashColSepRegex = Regex("""^\s*-{2,}(\s+-{2,})+\s*$""")
        val fenceRegex = Regex("""^\s*(```|~~~).*$""")
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                i++
                continue
            }
            // Fenced code block (``` or ~~~)
            val fenceMatch = fenceRegex.matchEntire(line)
            if (fenceMatch != null) {
                val fence = fenceMatch.groupValues[1]
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith(fence)) {
                    codeLines.add(lines[i])
                    i++
                }
                if (i < lines.size) i++
                if (codeLines.isNotEmpty()) {
                    blocks.add(WordBlock.Paragraph(listOf(TextRun(codeLines.joinToString("\n")))))
                }
                continue
            }
            // ATX headings (# ... ######)
            val headingMatch = Regex("""^(#{1,6})\s+(.*)$""").matchEntire(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length.coerceIn(1, 4)
                val body = headingMatch.groupValues[2].trimEnd('#').trim()
                blocks.add(WordBlock.Heading(level, parseMarkdownInline(body)))
                i++
                continue
            }
            // Setext headings (Title\n=== or Title\n---)
            if (i + 1 < lines.size && !trimmed.startsWith(">") && !trimmed.startsWith("-") &&
                !trimmed.startsWith("*") && !trimmed.startsWith("+")
            ) {
                val nextTrim = lines[i + 1].trim()
                if (Regex("""^={2,}$""").matches(nextTrim)) {
                    blocks.add(WordBlock.Heading(1, parseMarkdownInline(trimmed)))
                    i += 2
                    continue
                }
                if (Regex("""^-{2,}$""").matches(nextTrim)) {
                    blocks.add(WordBlock.Heading(2, parseMarkdownInline(trimmed)))
                    i += 2
                    continue
                }
            }
            // Pandoc multiline table: starts with ----  ----
            if (dashColSepRegex.matches(line) && i + 2 < lines.size) {
                val colRanges = Regex("""-{2,}""").findAll(line).map { it.range }.toList()
                val headerLine = lines[i + 1]
                val secondSep = lines[i + 2]
                if (dashColSepRegex.matches(secondSep)) {
                    val tableRows = mutableListOf<List<String>>()
                    tableRows.add(sliceColumns(headerLine, colRanges))
                    i += 3
                    var curRow = MutableList(colRanges.size) { StringBuilder() }
                    var hasRowData = false
                    while (i < lines.size) {
                        val cur = lines[i]
                        if (dashColSepRegex.matches(cur)) {
                            if (hasRowData) {
                                tableRows.add(curRow.map { it.toString().trim() })
                            }
                            i++
                            break
                        }
                        if (cur.trim().isEmpty()) {
                            if (hasRowData) {
                                tableRows.add(curRow.map { it.toString().trim() })
                                curRow = MutableList(colRanges.size) { StringBuilder() }
                                hasRowData = false
                            }
                            i++
                            continue
                        }
                        val parts = sliceColumns(cur, colRanges)
                        parts.forEachIndexed { idx, cell ->
                            if (cell.isNotEmpty()) {
                                if (curRow[idx].isNotEmpty()) curRow[idx].append(' ')
                                curRow[idx].append(cell)
                                hasRowData = true
                            }
                        }
                        i++
                    }
                    if (tableRows.isNotEmpty()) blocks.add(WordBlock.Table(tableRows))
                    continue
                }
            }
            // Pandoc simple table: header line followed by ----  ----
            if (i + 1 < lines.size && dashColSepRegex.matches(lines[i + 1])) {
                val sepLine = lines[i + 1]
                val colRanges = Regex("""-{2,}""").findAll(sepLine).map { it.range }.toList()
                val tableRows = mutableListOf<List<String>>()
                tableRows.add(sliceColumns(line, colRanges))
                i += 2
                while (i < lines.size && lines[i].trim().isNotEmpty() && !dashColSepRegex.matches(lines[i])) {
                    tableRows.add(sliceColumns(lines[i], colRanges))
                    i++
                }
                if (i < lines.size && dashColSepRegex.matches(lines[i])) i++
                blocks.add(WordBlock.Table(tableRows))
                continue
            }
            // Horizontal rule (---, ***, ___)
            if (Regex("""^([-*_])(\s*\1){2,}$""").matches(trimmed)) {
                i++
                continue
            }
            // Pipe table (| col | col |)
            if (trimmed.contains('|') && i + 1 < lines.size &&
                Regex("""^\|?(\s*:?-{2,}:?\s*\|)+\s*:?-{2,}:?\s*\|?$""").matches(lines[i + 1].trim())
            ) {
                val tableRows = mutableListOf<List<String>>()
                fun splitMdRow(r: String): List<String> =
                    r.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }
                tableRows.add(splitMdRow(trimmed))
                i += 2
                while (i < lines.size && lines[i].trim().contains('|') && lines[i].trim().isNotEmpty()) {
                    tableRows.add(splitMdRow(lines[i]))
                    i++
                }
                blocks.add(WordBlock.Table(tableRows))
                continue
            }
            // Pandoc line block (| line)
            if (trimmed.startsWith("| ")) {
                val lineBlock = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith("| ")) {
                    lineBlock.add(lines[i].trim().removePrefix("| "))
                    i++
                }
                blocks.add(WordBlock.Paragraph(parseMarkdownInline(lineBlock.joinToString("\n"))))
                continue
            }
            // Display math block ($$ ... $$)
            if (trimmed.startsWith("$$")) {
                val mathText = if (trimmed.endsWith("$$") && trimmed.length > 4) {
                    trimmed.removePrefix("$$").removeSuffix("$$").trim()
                } else {
                    val sb = StringBuilder(trimmed.removePrefix("$$"))
                    i++
                    while (i < lines.size && !lines[i].trim().endsWith("$$")) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(lines[i].trim())
                        i++
                    }
                    if (i < lines.size) {
                        val last = lines[i].trim().removeSuffix("$$").trim()
                        if (last.isNotEmpty()) {
                            if (sb.isNotEmpty()) sb.append(' ')
                            sb.append(last)
                        }
                    }
                    sb.toString().trim()
                }
                i++
                blocks.add(WordBlock.Paragraph(listOf(TextRun(renderLatexMath(mathText), italic = true))))
                continue
            }
            // Standalone image (![alt](path))
            val imgMatch = Regex("""^!\[([^\]]*)]\(([^)\s]+)(?:\s+"[^"]*")?\)$""").matchEntire(trimmed)
            if (imgMatch != null) {
                val alt = imgMatch.groupValues[1]
                val src = imgMatch.groupValues[2]
                val localImg = File(file.parentFile, src)
                val bytes = if (localImg.isFile && localImg.length() in 1L..(8L * 1024 * 1024)) {
                    runCatching { localImg.readBytes() }.getOrNull()
                } else null
                if (bytes != null) {
                    blocks.add(WordBlock.Image(bytes))
                } else {
                    val label = if (alt.isNotBlank()) "[Image: $alt]" else "[Image]"
                    blocks.add(WordBlock.Paragraph(listOf(TextRun(label, italic = true))))
                }
                i++
                continue
            }
            // Blockquote (> ...)
            if (trimmed.startsWith(">")) {
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines.add(lines[i].trim().removePrefix(">").trimStart())
                    i++
                }
                val runs = listOf(TextRun("│ ", bold = true)) +
                    parseMarkdownInline(quoteLines.joinToString(" ")).map { it.copy(italic = true) }
                blocks.add(WordBlock.Paragraph(runs))
                continue
            }
            // Definition list item (: ...)
            if (trimmed.startsWith(": ")) {
                blocks.add(WordBlock.Bullet(1, parseMarkdownInline(trimmed.removePrefix(": ").trim())))
                i++
                continue
            }
            // Unordered list (-, *, +)
            val bulletMatch = Regex("""^(\s*)[-*+]\s+(.*)$""").matchEntire(line)
            if (bulletMatch != null) {
                val indentLevel = (bulletMatch.groupValues[1].length / 2).coerceIn(0, 4)
                blocks.add(WordBlock.Bullet(indentLevel, parseMarkdownInline(bulletMatch.groupValues[2])))
                i++
                continue
            }
            // Ordered list (1. ...)
            val numMatch = Regex("""^(\s*\d+\.)\s+(.*)$""").matchEntire(line)
            if (numMatch != null) {
                val runs = listOf(TextRun("${numMatch.groupValues[1]} ", bold = true)) +
                    parseMarkdownInline(numMatch.groupValues[2])
                blocks.add(WordBlock.Paragraph(runs))
                i++
                continue
            }
            // Indented code block (4 spaces or tab)
            if (line.startsWith("    ") || line.startsWith("\t")) {
                val codeLines = mutableListOf<String>()
                while (i < lines.size && (lines[i].startsWith("    ") || lines[i].startsWith("\t") || lines[i].trim().isEmpty())) {
                    if (lines[i].trim().isEmpty() && i + 1 < lines.size &&
                        !lines[i + 1].startsWith("    ") && !lines[i + 1].startsWith("\t")
                    ) {
                        break
                    }
                    codeLines.add(lines[i].removePrefix("    ").removePrefix("\t"))
                    i++
                }
                if (codeLines.any { it.isNotBlank() }) {
                    blocks.add(WordBlock.Paragraph(listOf(TextRun(codeLines.joinToString("\n").trimEnd()))))
                }
                continue
            }
            // Standard paragraph
            val paraLines = mutableListOf<String>()
            while (i < lines.size) {
                val cur = lines[i]
                val curTrim = cur.trim()
                if (curTrim.isEmpty() || curTrim.startsWith("#") || fenceRegex.matches(cur) ||
                    curTrim.startsWith(">") || curTrim.startsWith(": ") ||
                    curTrim.startsWith("$$") || curTrim.startsWith("| ") ||
                    Regex("""^\s*[-*+]\s+.*$""").matches(cur) ||
                    Regex("""^\s*\d+\.\s+.*$""").matches(cur) ||
                    Regex("""^([-*_])(\s*\1){2,}$""").matches(curTrim) ||
                    dashColSepRegex.matches(cur)
                ) {
                    break
                }
                // Stop before a Setext heading line
                if (i + 1 < lines.size && (Regex("""^={2,}$""").matches(lines[i + 1].trim()) ||
                        Regex("""^-{2,}$""").matches(lines[i + 1].trim()))
                ) {
                    if (paraLines.isEmpty()) {
                        paraLines.add(curTrim)
                        i++
                    }
                    break
                }
                paraLines.add(curTrim)
                i++
            }
            if (paraLines.isNotEmpty()) {
                blocks.add(WordBlock.Paragraph(parseMarkdownInline(paraLines.joinToString(" "))))
            }
        }
        return DocumentContent.Word(blocks = blocks, formatBadge = "MD", isEditable = true)
    }

    private fun sliceColumns(line: String, colRanges: List<IntRange>): List<String> {
        return colRanges.mapIndexed { idx, range ->
            val start = range.first.coerceAtMost(line.length)
            val end = if (idx == colRanges.lastIndex) {
                line.length
            } else {
                val nextStart = colRanges[idx + 1].first
                minOf(maxOf(range.last + 1, nextStart - 1), line.length)
            }
            if (start < end) line.substring(start, end).trim() else ""
        }
    }

    private fun parseMarkdownInline(input: String): List<TextRun> {
        val runs = mutableListOf<TextRun>()
        val tokenRegex = Regex("""(\*\*|__)(.+?)\1|(\*|_)(.+?)\3|`([^`]+)`|\$\$(.+?)\$\$|\$([^$\n]+)\$|!\[([^\]]*)]\([^)]+\)|\[([^\]]+)]\([^)]+\)""")
        var pos = 0
        for (match in tokenRegex.findAll(input)) {
            if (match.range.first > pos) {
                runs.add(TextRun(unescapeMarkdown(input.substring(pos, match.range.first))))
            }
            when {
                match.groupValues[2].isNotEmpty() -> runs.add(TextRun(unescapeMarkdown(match.groupValues[2]), bold = true))
                match.groupValues[4].isNotEmpty() -> runs.add(TextRun(unescapeMarkdown(match.groupValues[4]), italic = true))
                match.groupValues[5].isNotEmpty() -> runs.add(TextRun(match.groupValues[5]))
                match.groupValues[6].isNotEmpty() -> runs.add(TextRun(renderLatexMath(match.groupValues[6]), italic = true))
                match.groupValues[7].isNotEmpty() -> runs.add(TextRun(renderLatexMath(match.groupValues[7]), italic = true))
                match.groupValues[8].isNotEmpty() -> runs.add(TextRun("[Image: ${match.groupValues[8]}]", italic = true))
                match.groupValues[9].isNotEmpty() -> runs.add(TextRun(unescapeMarkdown(match.groupValues[9]), underline = true))
            }
            pos = match.range.last + 1
        }
        if (pos < input.length) {
            runs.add(TextRun(unescapeMarkdown(input.substring(pos))))
        }
        if (runs.isEmpty()) runs.add(TextRun(unescapeMarkdown(input)))
        return runs
    }

    private fun unescapeMarkdown(text: String): String =
        text.replace(Regex("""\\([\\`*_\{\}\[\]()#+\-.!|>~$])"""), "$1")

    private fun renderLatexMath(expr: String): String {
        var s = expr.trim()
        val fracRegex = Regex("""\\frac\{([^\{\}]+)\}\{([^\{\}]+)\}""")
        while (fracRegex.containsMatchIn(s)) {
            s = fracRegex.replace(s) { m -> "${m.groupValues[1]}/${m.groupValues[2]}" }
        }
        s = Regex("""\\sqrt\{([^\{\}]+)\}""").replace(s) { m -> "√(${m.groupValues[1]})" }
        val supMap = mapOf(
            '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
            '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
            '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾',
            'n' to 'ⁿ', 'i' to 'ⁱ'
        )
        val subMap = mapOf(
            '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄',
            '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
            '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎'
        )
        s = Regex("""\^\{([^\{\}]+)\}|\^([0-9ni+\-])""").replace(s) { m ->
            val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
            raw.map { supMap[it] ?: it }.joinToString("")
        }
        s = Regex("""_\{([^\{\}]+)\}|_([0-9+\-])""").replace(s) { m ->
            val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
            raw.map { subMap[it] ?: it }.joinToString("")
        }
        val symbols = listOf(
            "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
            "\\epsilon" to "ε", "\\zeta" to "ζ", "\\eta" to "η", "\\theta" to "θ",
            "\\iota" to "ι", "\\kappa" to "κ", "\\lambda" to "λ", "\\mu" to "μ",
            "\\nu" to "ν", "\\xi" to "ξ", "\\pi" to "π", "\\rho" to "ρ",
            "\\sigma" to "σ", "\\tau" to "τ", "\\upsilon" to "υ", "\\phi" to "φ",
            "\\chi" to "χ", "\\psi" to "ψ", "\\omega" to "ω",
            "\\Gamma" to "Γ", "\\Delta" to "Δ", "\\Theta" to "Θ", "\\Lambda" to "Λ",
            "\\Xi" to "Ξ", "\\Pi" to "Π", "\\Sigma" to "Σ", "\\Phi" to "Φ",
            "\\Psi" to "Ψ", "\\Omega" to "Ω",
            "\\infty" to "∞", "\\partial" to "∂", "\\nabla" to "∇",
            "\\int" to "∫", "\\iint" to "∬", "\\sum" to "∑", "\\prod" to "∏",
            "\\sqrt" to "√", "\\pm" to "±", "\\mp" to "∓", "\\times" to "×",
            "\\div" to "÷", "\\cdot" to "·", "\\leq" to "≤", "\\le" to "≤",
            "\\geq" to "≥", "\\ge" to "≥", "\\neq" to "≠", "\\ne" to "≠",
            "\\approx" to "≈", "\\equiv" to "≡", "\\propto" to "∝",
            "\\rightarrow" to "→", "\\to" to "→", "\\leftarrow" to "←",
            "\\Rightarrow" to "⇒", "\\Leftrightarrow" to "⇔",
            "\\forall" to "∀", "\\exists" to "∃", "\\in" to "∈", "\\notin" to "∉",
            "\\subset" to "⊂", "\\subseteq" to "⊆", "\\cup" to "∪", "\\cap" to "∩",
            "\\degree" to "°"
        )
        for ((tex, uni) in symbols) {
            s = s.replace(tex, uni)
        }
        return s.replace("{", "").replace("}", "").replace(Regex("""\s+"""), " ").trim()
    }

    private fun parseHtml(file: File): DocumentContent.Word {
        var html = file.readText(StandardCharsets.UTF_8)
        html = html.replace(Regex("<!DOCTYPE[^>]*>", RegexOption.IGNORE_CASE), "")
        html = html.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        html = html.replace(Regex("<(head|script|style|noscript|title)\\b[^>]*>.*?</\\1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "")

        val blocks = mutableListOf<WordBlock>()
        val blockRegex = Regex(
            "<(h[1-6]|p|li|blockquote|pre|table)\\b[^>]*>(.*?)</\\1>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        var lastEnd = 0
        for (match in blockRegex.findAll(html)) {
            val between = html.substring(lastEnd, match.range.first)
            appendLooseHtmlText(between, blocks)
            lastEnd = match.range.last + 1

            val tag = match.groupValues[1].lowercase()
            val inner = match.groupValues[2]
            when {
                tag.startsWith("h") -> {
                    val level = tag.substring(1).toIntOrNull()?.coerceIn(1, 4) ?: 1
                    val runs = parseHtmlInline(inner)
                    if (runs.any { it.text.isNotBlank() }) blocks.add(WordBlock.Heading(level, runs))
                }
                tag == "li" -> {
                    val runs = parseHtmlInline(inner)
                    if (runs.any { it.text.isNotBlank() }) blocks.add(WordBlock.Bullet(0, runs))
                }
                tag == "table" -> {
                    val rows = mutableListOf<List<String>>()
                    val trRegex = Regex("<tr\\b[^>]*>(.*?)</tr>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    val tdRegex = Regex("<(?:td|th)\\b[^>]*>(.*?)</(?:td|th)>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    for (tr in trRegex.findAll(inner)) {
                        val cells = tdRegex.findAll(tr.groupValues[1]).map { cell ->
                            parseHtmlInline(cell.groupValues[1]).joinToString("") { it.text }.trim()
                        }.toList()
                        if (cells.isNotEmpty()) rows.add(cells)
                    }
                    if (rows.isNotEmpty()) blocks.add(WordBlock.Table(rows))
                }
                else -> {
                    val runs = parseHtmlInline(inner)
                    if (runs.any { it.text.isNotBlank() }) blocks.add(WordBlock.Paragraph(runs))
                }
            }
        }
        if (lastEnd < html.length) {
            appendLooseHtmlText(html.substring(lastEnd), blocks)
        }
        if (blocks.isEmpty()) {
            val plain = decodeHtmlEntities(html.replace(Regex("<[^>]+>"), " ")).trim()
            if (plain.isNotEmpty()) blocks.add(WordBlock.Paragraph(listOf(TextRun(plain))))
        }
        return DocumentContent.Word(blocks = blocks, formatBadge = "HTML", isEditable = true)
    }

    private fun appendLooseHtmlText(fragment: String, blocks: MutableList<WordBlock>) {
        val runs = parseHtmlInline(fragment)
        val combined = runs.joinToString("") { it.text }.trim()
        if (combined.isNotEmpty()) {
            blocks.add(WordBlock.Paragraph(runs))
        }
    }

    private fun parseHtmlInline(fragment: String): List<TextRun> {
        val normalized = fragment.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        val runs = mutableListOf<TextRun>()
        val tagRegex = Regex("<(/?)([a-zA-Z0-9]+)\\b[^>]*>")
        var bold = 0
        var italic = 0
        var underline = 0
        var pos = 0
        for (match in tagRegex.findAll(normalized)) {
            if (match.range.first > pos) {
                val raw = decodeHtmlEntities(normalized.substring(pos, match.range.first))
                    .replace(Regex("[ \\t\\r\\n]+"), " ")
                if (raw.isNotEmpty()) {
                    runs.add(TextRun(raw, bold = bold > 0, italic = italic > 0, underline = underline > 0))
                }
            }
            val closing = match.groupValues[1] == "/"
            val name = match.groupValues[2].lowercase()
            val delta = if (closing) -1 else 1
            when (name) {
                "b", "strong" -> bold = (bold + delta).coerceAtLeast(0)
                "i", "em" -> italic = (italic + delta).coerceAtLeast(0)
                "u", "a" -> underline = (underline + delta).coerceAtLeast(0)
            }
            pos = match.range.last + 1
        }
        if (pos < normalized.length) {
            val raw = decodeHtmlEntities(normalized.substring(pos)).replace(Regex("[ \\t\\r\\n]+"), " ")
            if (raw.isNotEmpty()) {
                runs.add(TextRun(raw, bold = bold > 0, italic = italic > 0, underline = underline > 0))
            }
        }
        if (runs.isNotEmpty()) {
            runs[0] = runs[0].copy(text = runs[0].text.trimStart())
            val lastIdx = runs.lastIndex
            runs[lastIdx] = runs[lastIdx].copy(text = runs[lastIdx].text.trimEnd())
        }
        return runs.filter { it.text.isNotEmpty() }
    }

    private fun decodeHtmlEntities(text: String): String {
        val named = text
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
        return Regex("&#(x?[0-9a-fA-F]+);").replace(named) { m ->
            val raw = m.groupValues[1]
            val code = if (raw.startsWith("x", ignoreCase = true)) {
                raw.substring(1).toIntOrNull(16)
            } else {
                raw.toIntOrNull()
            }
            if (code != null && code in 1..0x10FFFF) String(Character.toChars(code)) else m.value
        }
    }

    private val SUPPORTED_EXTENSIONS = setOf(
        "pdf", "xlsx", "xlsm", "xls", "csv", "docx", "doc", "odt", "rtf", "pptx",
        "md", "markdown", "mkd", "html", "htm"
    )
}
