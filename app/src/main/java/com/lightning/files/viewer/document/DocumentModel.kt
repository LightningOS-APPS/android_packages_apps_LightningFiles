/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.viewer.document

import java.io.File

enum class DocumentKind(val badge: String) {
    PDF("PDF"),
    SPREADSHEET("SHEET"),
    WORD("DOC"),
    PRESENTATION("SLIDES")
}

data class TextRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val colorRgb: Int? = null
)

sealed class WordBlock {
    data class Heading(val level: Int, val runs: List<TextRun>) : WordBlock()
    data class Paragraph(val runs: List<TextRun>) : WordBlock()
    data class Bullet(val level: Int, val runs: List<TextRun>) : WordBlock()
    data class Table(val rows: List<List<String>>) : WordBlock()
    data class Image(val bytes: ByteArray) : WordBlock()
}

data class SpreadsheetSheet(
    val name: String,
    val rows: MutableList<MutableList<String>>,
    var columnCount: Int,
    val zipEntryPath: String? = null
)

sealed class SlideElement {
    data class TextBox(
        val paragraphs: MutableList<MutableList<TextRun>>,
        val isTitle: Boolean = false
    ) : SlideElement()

    data class Table(val rows: MutableList<MutableList<String>>) : SlideElement()
    data class Image(val bytes: ByteArray) : SlideElement()
}

data class PresentationSlide(
    val index: Int,
    val title: String?,
    val elements: MutableList<SlideElement>,
    var notes: String?,
    val slideZipPath: String? = null,
    val notesZipPath: String? = null
)

sealed class DocumentContent {
    abstract val kind: DocumentKind
    abstract val formatBadge: String
    abstract val isEditable: Boolean

    data class Pdf(
        val file: File,
        val pageCount: Int,
        override val formatBadge: String = "PDF",
        override val isEditable: Boolean = false
    ) : DocumentContent() {
        override val kind: DocumentKind = DocumentKind.PDF
    }

    data class Spreadsheet(
        val sheets: MutableList<SpreadsheetSheet>,
        override val formatBadge: String,
        override val isEditable: Boolean
    ) : DocumentContent() {
        override val kind: DocumentKind = DocumentKind.SPREADSHEET
    }

    data class Word(
        val blocks: MutableList<WordBlock>,
        override val formatBadge: String,
        override val isEditable: Boolean
    ) : DocumentContent() {
        override val kind: DocumentKind = DocumentKind.WORD
    }

    data class Presentation(
        val slides: MutableList<PresentationSlide>,
        override val formatBadge: String = "PPTX",
        override val isEditable: Boolean = true
    ) : DocumentContent() {
        override val kind: DocumentKind = DocumentKind.PRESENTATION
    }
}
