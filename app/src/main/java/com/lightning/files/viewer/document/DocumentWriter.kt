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
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin writer that saves edited [DocumentContent] back to a file
 * (.csv, .xlsx, .xlsm, .docx, .odt, .rtf, .pptx) without external dependencies.
 */
object DocumentWriter {

    @Throws(IOException::class)
    fun write(sourceFile: File, targetFile: File, content: DocumentContent, ext: String) {
        when (content) {
            is DocumentContent.Spreadsheet -> when (ext.lowercase()) {
                "csv" -> writeCsv(targetFile, content.sheets.first())
                "xlsx", "xlsm" -> writeXlsx(sourceFile, targetFile, content.sheets)
                "xls" -> Biff8XlsWriter.write(targetFile, content.sheets)
                else -> throw IOException("Saving .$ext is not supported")
            }
            is DocumentContent.Word -> when (ext.lowercase()) {
                "docx" -> writeDocx(sourceFile, targetFile, content.blocks)
                "odt" -> writeOdt(sourceFile, targetFile, content.blocks)
                "rtf" -> writeRtf(targetFile, content.blocks)
                "md", "markdown", "mkd" -> writeMarkdown(targetFile, content.blocks)
                "html", "htm" -> writeHtml(targetFile, content.blocks)
                else -> throw IOException("Saving .$ext is not supported")
            }
            is DocumentContent.Presentation -> writePptx(sourceFile, targetFile, content.slides)
            is DocumentContent.Pdf -> throw IOException("PDF editing is not supported")
        }
    }

    private fun writeCsv(targetFile: File, sheet: SpreadsheetSheet) {
        val sb = StringBuilder()
        for (row in sheet.rows) {
            for (c in row.indices) {
                if (c > 0) sb.append(',')
                val cell = row[c]
                if (cell.contains(',') || cell.contains('"') || cell.contains('\n') || cell.contains('\r')) {
                    sb.append('"').append(cell.replace("\"", "\"\"")).append('"')
                } else {
                    sb.append(cell)
                }
            }
            sb.append('\n')
        }
        targetFile.writeText(sb.toString(), StandardCharsets.UTF_8)
    }

    private fun writeXlsx(sourceFile: File, targetFile: File, sheets: List<SpreadsheetSheet>) {
        val replacements = hashMapOf<String, ByteArray>()
        for (sheet in sheets) {
            val path = sheet.zipEntryPath ?: continue
            val existingXml = ZipFile(sourceFile).use { zip ->
                zip.getEntry(path)?.let { zip.getInputStream(it).use { s -> s.readBytes() } }
            }
            val sheetDataXml = buildXlsxSheetDataXml(sheet)
            val newXml = if (existingXml != null) {
                val str = String(existingXml, StandardCharsets.UTF_8)
                val regex = Regex("""<sheetData\b[^>]*/>|<sheetData\b[^>]*>[\s\S]*?</sheetData>""")
                if (regex.containsMatchIn(str)) {
                    regex.replace(str) { Regex.escapeReplacement(sheetDataXml) }
                } else {
                    buildFullXlsxSheetXml(sheetDataXml)
                }
            } else {
                buildFullXlsxSheetXml(sheetDataXml)
            }
            replacements[path] = newXml.toByteArray(StandardCharsets.UTF_8)
        }
        rewriteZip(sourceFile, targetFile, replacements)
    }

    private fun buildFullXlsxSheetXml(sheetDataXml: String): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""" +
            sheetDataXml +
            """</worksheet>"""

    private fun buildXlsxSheetDataXml(sheet: SpreadsheetSheet): String {
        val sb = StringBuilder("<sheetData>")
        sheet.rows.forEachIndexed { rIdx, row ->
            if (row.all { it.isEmpty() }) return@forEachIndexed
            val rowNum = rIdx + 1
            sb.append("<row r=\"").append(rowNum).append("\">")
            row.forEachIndexed { cIdx, cell ->
                if (cell.isEmpty()) return@forEachIndexed
                val ref = "${colName(cIdx)}$rowNum"
                val num = cell.toDoubleOrNull()
                if (num != null && !num.isNaN() && !num.isInfinite() && !cell.startsWith("0") || cell == "0") {
                    sb.append("<c r=\"").append(ref).append("\"><v>").append(cell).append("</v></c>")
                } else {
                    sb.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                        .append(escapeXml(cell))
                        .append("</t></is></c>")
                }
            }
            sb.append("</row>")
        }
        sb.append("</sheetData>")
        return sb.toString()
    }

    private fun writeDocx(sourceFile: File, targetFile: File, blocks: List<WordBlock>) {
        val bodyInner = StringBuilder()
        for (block in blocks) {
            when (block) {
                is WordBlock.Heading -> {
                    bodyInner.append("<w:p><w:pPr><w:pStyle w:val=\"Heading").append(block.level)
                        .append("\"/></w:pPr>")
                    appendDocxRuns(bodyInner, block.runs)
                    bodyInner.append("</w:p>")
                }
                is WordBlock.Bullet -> {
                    bodyInner.append("<w:p><w:pPr><w:numPr><w:ilvl w:val=\"").append(block.level)
                        .append("\"/><w:numId w:val=\"1\"/></w:numPr></w:pPr>")
                    appendDocxRuns(bodyInner, block.runs)
                    bodyInner.append("</w:p>")
                }
                is WordBlock.Paragraph -> {
                    bodyInner.append("<w:p>")
                    appendDocxRuns(bodyInner, block.runs)
                    bodyInner.append("</w:p>")
                }
                is WordBlock.Table -> {
                    bodyInner.append("<w:tbl>")
                    for (row in block.rows) {
                        bodyInner.append("<w:tr>")
                        for (cell in row) {
                            bodyInner.append("<w:tc><w:p><w:r><w:t xml:space=\"preserve\">")
                                .append(escapeXml(cell))
                                .append("</w:t></w:r></w:p></w:tc>")
                        }
                        bodyInner.append("</w:tr>")
                    }
                    bodyInner.append("</w:tbl>")
                }
                is WordBlock.Image -> Unit
            }
        }
        val existingDoc = ZipFile(sourceFile).use { zip ->
            zip.getEntry("word/document.xml")?.let { zip.getInputStream(it).use { s -> s.readBytes() } }
        }
        val docXml = if (existingDoc != null) {
            val str = String(existingDoc, StandardCharsets.UTF_8)
            val sectPr = Regex("""<w:sectPr\b[\s\S]*?</w:sectPr>""").find(str)?.value.orEmpty()
            val bodyRegex = Regex("""<w:body\b[^>]*>[\s\S]*?</w:body>""")
            if (bodyRegex.containsMatchIn(str)) {
                bodyRegex.replace(str) {
                    Regex.escapeReplacement("<w:body>$bodyInner$sectPr</w:body>")
                }
            } else {
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$bodyInner$sectPr</w:body></w:document>"""
            }
        } else {
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$bodyInner</w:body></w:document>"""
        }
        rewriteZip(sourceFile, targetFile, mapOf("word/document.xml" to docXml.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun appendDocxRuns(sb: StringBuilder, runs: List<TextRun>) {
        for (run in runs) {
            sb.append("<w:r>")
            if (run.bold || run.italic || run.underline) {
                sb.append("<w:rPr>")
                if (run.bold) sb.append("<w:b/>")
                if (run.italic) sb.append("<w:i/>")
                if (run.underline) sb.append("<w:u w:val=\"single\"/>")
                sb.append("</w:rPr>")
            }
            sb.append("<w:t xml:space=\"preserve\">").append(escapeXml(run.text)).append("</w:t></w:r>")
        }
    }

    private fun writeOdt(sourceFile: File, targetFile: File, blocks: List<WordBlock>) {
        val bodyInner = StringBuilder()
        for (block in blocks) {
            when (block) {
                is WordBlock.Heading -> {
                    bodyInner.append("<text:h text:outline-level=\"").append(block.level).append("\">")
                    bodyInner.append(escapeXml(block.runs.joinToString("") { it.text }))
                    bodyInner.append("</text:h>")
                }
                is WordBlock.Bullet -> {
                    bodyInner.append("<text:list><text:list-item><text:p>")
                        .append(escapeXml(block.runs.joinToString("") { it.text }))
                        .append("</text:p></text:list-item></text:list>")
                }
                is WordBlock.Paragraph -> {
                    bodyInner.append("<text:p>")
                        .append(escapeXml(block.runs.joinToString("") { it.text }))
                        .append("</text:p>")
                }
                is WordBlock.Table -> {
                    bodyInner.append("<table:table>")
                    for (row in block.rows) {
                        bodyInner.append("<table:table-row>")
                        for (cell in row) {
                            bodyInner.append("<table:table-cell><text:p>")
                                .append(escapeXml(cell))
                                .append("</text:p></table:table-cell>")
                        }
                        bodyInner.append("</table:table-row>")
                    }
                    bodyInner.append("</table:table>")
                }
                is WordBlock.Image -> Unit
            }
        }
        val existingContent = ZipFile(sourceFile).use { zip ->
            zip.getEntry("content.xml")?.let { zip.getInputStream(it).use { s -> s.readBytes() } }
        }
        val contentXml = if (existingContent != null) {
            val str = String(existingContent, StandardCharsets.UTF_8)
            val textRegex = Regex("""<office:text\b[^>]*>[\s\S]*?</office:text>""")
            if (textRegex.containsMatchIn(str)) {
                textRegex.replace(str) {
                    Regex.escapeReplacement("<office:text>$bodyInner</office:text>")
                }
            } else {
                buildFullOdtContentXml(bodyInner.toString())
            }
        } else {
            buildFullOdtContentXml(bodyInner.toString())
        }
        rewriteZip(sourceFile, targetFile, mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun buildFullOdtContentXml(bodyInner: String): String =
        """<?xml version="1.0" encoding="UTF-8"?>""" +
            """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" """ +
            """xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" """ +
            """xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0">""" +
            """<office:body><office:text>$bodyInner</office:text></office:body></office:document-content>"""

    private fun writeRtf(targetFile: File, blocks: List<WordBlock>) {
        val sb = StringBuilder("{\\rtf1\\ansi\\deff0\\uc1\n")
        for (block in blocks) {
            val runs = when (block) {
                is WordBlock.Heading -> block.runs.map { it.copy(bold = true) }
                is WordBlock.Bullet -> listOf(TextRun("• ")) + block.runs
                is WordBlock.Paragraph -> block.runs
                is WordBlock.Table -> block.rows.map { TextRun(it.joinToString("\t") + "\n") }
                is WordBlock.Image -> continue
            }
            for (run in runs) {
                if (run.bold) sb.append("\\b ")
                if (run.italic) sb.append("\\i ")
                if (run.underline) sb.append("\\ul ")
                for (ch in run.text) {
                    when (ch) {
                        '\\', '{', '}' -> sb.append('\\').append(ch)
                        '\t' -> sb.append("\\tab ")
                        '\n' -> sb.append("\\line ")
                        else -> if (ch.code < 128) sb.append(ch) else sb.append("\\u").append(ch.code).append('?')
                    }
                }
                if (run.underline) sb.append("\\ulnone ")
                if (run.italic) sb.append("\\i0 ")
                if (run.bold) sb.append("\\b0 ")
            }
            sb.append("\\par\n")
        }
        sb.append('}')
        targetFile.writeText(sb.toString(), StandardCharsets.US_ASCII)
    }

    private fun writePptx(sourceFile: File, targetFile: File, slides: List<PresentationSlide>) {
        val replacements = hashMapOf<String, ByteArray>()
        ZipFile(sourceFile).use { zip ->
            for (slide in slides) {
                val slidePath = slide.slideZipPath ?: continue
                val slideXmlBytes = zip.getEntry(slidePath)?.let {
                    zip.getInputStream(it).use { s -> s.readBytes() }
                } ?: continue
                val textBoxes = slide.elements.filterIsInstance<SlideElement.TextBox>()
                var boxIdx = 0
                val spRegex = Regex("""<p:sp\b[\s\S]*?</p:sp>""")
                val txBodyRegex = Regex("""<p:txBody\b[\s\S]*?</p:txBody>""")
                val updatedSlideXml = spRegex.replace(String(slideXmlBytes, StandardCharsets.UTF_8)) { match ->
                    val spXml = match.value
                    if (!txBodyRegex.containsMatchIn(spXml) || boxIdx >= textBoxes.size) {
                        spXml
                    } else {
                        val box = textBoxes[boxIdx++]
                        val parasXml = buildString {
                            append("<p:txBody><a:bodyPr/><a:lstStyle/>")
                            for (para in box.paragraphs) {
                                append("<a:p>")
                                for (run in para) {
                                    append("<a:r><a:t>").append(escapeXml(run.text)).append("</a:t></a:r>")
                                }
                                append("</a:p>")
                            }
                            append("</p:txBody>")
                        }
                        txBodyRegex.replace(spXml) { Regex.escapeReplacement(parasXml) }
                    }
                }
                replacements[slidePath] = updatedSlideXml.toByteArray(StandardCharsets.UTF_8)

                val notesPath = slide.notesZipPath
                if (notesPath != null && slide.notes != null) {
                    val notesBytes = zip.getEntry(notesPath)?.let {
                        zip.getInputStream(it).use { s -> s.readBytes() }
                    }
                    if (notesBytes != null) {
                        val notesParas = slide.notes.orEmpty().split('\n').joinToString("") { line ->
                            "<a:p><a:r><a:t>${escapeXml(line)}</a:t></a:r></a:p>"
                        }
                        val updatedNotes = txBodyRegex.replace(String(notesBytes, StandardCharsets.UTF_8)) {
                            Regex.escapeReplacement("<p:txBody><a:bodyPr/><a:lstStyle/>$notesParas</p:txBody>")
                        }
                        replacements[notesPath] = updatedNotes.toByteArray(StandardCharsets.UTF_8)
                    }
                }
            }
        }
        rewriteZip(sourceFile, targetFile, replacements)
    }

    private fun rewriteZip(sourceFile: File, targetFile: File, replacements: Map<String, ByteArray>) {
        ZipFile(sourceFile).use { srcZip ->
            ZipOutputStream(FileOutputStream(targetFile)).use { zos ->
                val entries = srcZip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    val bytes = replacements[name]
                        ?: srcZip.getInputStream(entry).use { it.readBytes() }
                    val outEntry = ZipEntry(name)
                    if (name == "mimetype") {
                        outEntry.method = ZipEntry.STORED
                        outEntry.size = bytes.size.toLong()
                        outEntry.compressedSize = bytes.size.toLong()
                        val crc = CRC32().apply { update(bytes) }
                        outEntry.crc = crc.value
                    }
                    zos.putNextEntry(outEntry)
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
        }
    }

    private fun writeMarkdown(targetFile: File, blocks: List<WordBlock>) {
        fun runsToMd(runs: List<TextRun>): String = buildString {
            for (r in runs) {
                var t = r.text
                if (t.isEmpty()) continue
                if (r.bold && r.italic) t = "***$t***"
                else if (r.bold) t = "**$t**"
                else if (r.italic) t = "*$t*"
                append(t)
            }
        }
        val sb = StringBuilder()
        for (block in blocks) {
            when (block) {
                is WordBlock.Heading -> sb.append("#".repeat(block.level.coerceIn(1, 6)))
                    .append(' ').append(runsToMd(block.runs)).append("\n\n")
                is WordBlock.Paragraph -> sb.append(runsToMd(block.runs)).append("\n\n")
                is WordBlock.Bullet -> sb.append("  ".repeat(block.level.coerceAtLeast(0)))
                    .append("- ").append(runsToMd(block.runs)).append('\n')
                is WordBlock.Table -> {
                    val rows = block.rows
                    if (rows.isNotEmpty()) {
                        val cols = rows.maxOf { it.size }.coerceAtLeast(1)
                        fun rowLine(r: List<String>) = (0 until cols).joinToString(" | ", "| ", " |") {
                            r.getOrNull(it).orEmpty().replace("|", "\\|")
                        }
                        sb.append(rowLine(rows.first())).append('\n')
                        sb.append((0 until cols).joinToString(" | ", "| ", " |") { "---" }).append('\n')
                        for (r in rows.drop(1)) sb.append(rowLine(r)).append('\n')
                        sb.append('\n')
                    }
                }
                is WordBlock.Image -> Unit
            }
        }
        targetFile.writeText(sb.toString().trimEnd() + "\n", StandardCharsets.UTF_8)
    }

    private fun writeHtml(targetFile: File, blocks: List<WordBlock>) {
        fun runsToHtml(runs: List<TextRun>): String = buildString {
            for (r in runs) {
                var t = escapeXml(r.text)
                if (r.underline) t = "<u>$t</u>"
                if (r.italic) t = "<em>$t</em>"
                if (r.bold) t = "<strong>$t</strong>"
                append(t)
            }
        }
        val sb = StringBuilder(
            "<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">\n" +
                "<style>body{font-family:sans-serif;line-height:1.5;max-width:800px;margin:24px auto;padding:0 16px;}" +
                "table{border-collapse:collapse;margin:12px 0;}td,th{border:1px solid #ccc;padding:6px 10px;}</style>\n" +
                "</head>\n<body>\n"
        )
        var inList = false
        for (block in blocks) {
            if (block !is WordBlock.Bullet && inList) {
                sb.append("</ul>\n")
                inList = false
            }
            when (block) {
                is WordBlock.Heading -> {
                    val lvl = block.level.coerceIn(1, 6)
                    sb.append("<h$lvl>").append(runsToHtml(block.runs)).append("</h$lvl>\n")
                }
                is WordBlock.Paragraph -> sb.append("<p>").append(runsToHtml(block.runs)).append("</p>\n")
                is WordBlock.Bullet -> {
                    if (!inList) {
                        sb.append("<ul>\n")
                        inList = true
                    }
                    sb.append("<li>").append(runsToHtml(block.runs)).append("</li>\n")
                }
                is WordBlock.Table -> {
                    sb.append("<table>\n")
                    block.rows.forEachIndexed { rIdx, row ->
                        sb.append("<tr>")
                        val cellTag = if (rIdx == 0) "th" else "td"
                        for (cell in row) {
                            sb.append("<$cellTag>").append(escapeXml(cell)).append("</$cellTag>")
                        }
                        sb.append("</tr>\n")
                    }
                    sb.append("</table>\n")
                }
                is WordBlock.Image -> Unit
            }
        }
        if (inList) sb.append("</ul>\n")
        sb.append("</body>\n</html>\n")
        targetFile.writeText(sb.toString(), StandardCharsets.UTF_8)
    }

    private fun colName(index: Int): String {
        var n = index
        val sb = StringBuilder()
        while (n >= 0) {
            sb.insert(0, ('A' + (n % 26)))
            n = n / 26 - 1
        }
        return sb.toString()
    }

    private fun escapeXml(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}
