/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.viewer.text

import android.os.Bundle
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.SimpleAnalyzeManager
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.format.Formatter
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandler
import io.github.rosemoe.sora.lang.styling.MappedSpans
import io.github.rosemoe.sora.lang.styling.SpanFactory
import io.github.rosemoe.sora.lang.styling.Styles
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import java.util.Locale

enum class EditorSyntaxKind {
    PLAIN,
    JSON,
    XML,
    SHELL,
    KOTLIN,
    JAVA,
    PYTHON,
    MARKDOWN,
    INI
}

object EditorLanguageFactory {
    fun detectKind(fileName: String): EditorSyntaxKind {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "json", "json5", "geojson" -> EditorSyntaxKind.JSON
            "xml", "svg", "html", "htm", "xhtml", "plist" -> EditorSyntaxKind.XML
            "sh", "bash", "zsh", "mksh" -> EditorSyntaxKind.SHELL
            "kt", "kts" -> EditorSyntaxKind.KOTLIN
            "java" -> EditorSyntaxKind.JAVA
            "py", "pyw" -> EditorSyntaxKind.PYTHON
            "md", "markdown" -> EditorSyntaxKind.MARKDOWN
            "ini", "conf", "cfg", "prop", "properties", "toml", "env" -> EditorSyntaxKind.INI
            else -> EditorSyntaxKind.PLAIN
        }
    }

    fun create(kind: EditorSyntaxKind): Language =
        if (kind == EditorSyntaxKind.PLAIN) {
            EmptyLanguage()
        } else {
            LightweightCodeLanguage(kind)
        }
}

class LightweightCodeLanguage(
    private val kind: EditorSyntaxKind
) : Language {
    private val analyzer = LightweightAnalyzeManager(kind)

    override fun getAnalyzeManager(): AnalyzeManager = analyzer

    override fun getInterruptionLevel(): Int = Language.INTERRUPTION_LEVEL_STRONG

    override fun requireAutoComplete(
        content: ContentReference,
        position: CharPosition,
        publisher: CompletionPublisher,
        extraArguments: Bundle
    ) {
        // No heavy autocomplete needed
    }

    override fun getIndentAdvance(content: ContentReference, line: Int, column: Int): Int = 0

    override fun useTab(): Boolean = false

    override fun getFormatter(): Formatter = EmptyLanguage.EmptyFormatter.INSTANCE

    override fun getSymbolPairs(): io.github.rosemoe.sora.widget.SymbolPairMatch =
        io.github.rosemoe.sora.widget.SymbolPairMatch.DefaultSymbolPairs()

    override fun getNewlineHandlers(): Array<NewlineHandler> = emptyArray()

    override fun destroy() {
        analyzer.destroy()
    }
}

private class LightweightAnalyzeManager(
    private val kind: EditorSyntaxKind
) : SimpleAnalyzeManager<Unit>() {
    override fun analyze(text: StringBuilder, delegate: Delegate<Unit>): Styles {
        val styles = Styles()
        val colors = MappedSpans.Builder()
        val lines = text.toString().split('\n')
        val keywords = keywordsFor(kind)

        for (lineIdx in lines.indices) {
            if (delegate.isCancelled) break
            val line = lines[lineIdx]
            tokenizeLine(lineIdx, line, kind, keywords, colors)
        }

        styles.spans = colors.build()
        return styles
    }

    private fun tokenizeLine(
        lineIdx: Int,
        line: String,
        kind: EditorSyntaxKind,
        keywords: Set<String>,
        colors: MappedSpans.Builder
    ) {
        if (line.isEmpty()) {
            colors.addNormalIfNull()
            return
        }

        when (kind) {
            EditorSyntaxKind.MARKDOWN -> {
                val trimmed = line.trimStart()
                if (trimmed.startsWith("#")) {
                    addSpan(colors, lineIdx, 0, EditorColorScheme.KEYWORD, bold = true)
                    return
                }
                if (trimmed.startsWith("```") || trimmed.startsWith(">")) {
                    addSpan(colors, lineIdx, 0, EditorColorScheme.COMMENT)
                    return
                }
            }
            EditorSyntaxKind.INI -> {
                val trimmed = line.trimStart()
                if (trimmed.startsWith("#") || trimmed.startsWith(";")) {
                    addSpan(colors, lineIdx, 0, EditorColorScheme.COMMENT)
                    return
                }
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    addSpan(colors, lineIdx, 0, EditorColorScheme.KEYWORD, bold = true)
                    return
                }
                val eq = line.indexOf('=')
                if (eq > 0) {
                    addSpan(colors, lineIdx, 0, EditorColorScheme.ATTRIBUTE_NAME)
                    addSpan(colors, lineIdx, eq, EditorColorScheme.OPERATOR)
                    addSpan(colors, lineIdx, eq + 1, EditorColorScheme.LITERAL)
                    return
                }
            }
            else -> Unit
        }

        var i = 0
        val len = line.length
        while (i < len) {
            val ch = line[i]

            // Line comments
            if ((kind == EditorSyntaxKind.KOTLIN || kind == EditorSyntaxKind.JAVA ||
                    kind == EditorSyntaxKind.JSON) &&
                ch == '/' && i + 1 < len && line[i + 1] == '/'
            ) {
                addSpan(colors, lineIdx, i, EditorColorScheme.COMMENT)
                return
            }
            if ((kind == EditorSyntaxKind.SHELL || kind == EditorSyntaxKind.PYTHON) && ch == '#') {
                addSpan(colors, lineIdx, i, EditorColorScheme.COMMENT)
                return
            }
            if (kind == EditorSyntaxKind.XML && line.startsWith("<!--", i)) {
                val end = line.indexOf("-->", i + 4)
                addSpan(colors, lineIdx, i, EditorColorScheme.COMMENT)
                if (end >= 0) {
                    i = end + 3
                    addSpan(colors, lineIdx, i, EditorColorScheme.TEXT_NORMAL)
                    continue
                }
                return
            }

            // Strings
            if (ch == '"' || ch == '\'') {
                val start = i
                i++
                while (i < len) {
                    if (line[i] == '\\' && i + 1 < len) {
                        i += 2
                        continue
                    }
                    if (line[i] == ch) {
                        i++
                        break
                    }
                    i++
                }
                val colorId = if (kind == EditorSyntaxKind.JSON && i < len &&
                    line.substring(i).trimStart().startsWith(":")
                ) {
                    EditorColorScheme.ATTRIBUTE_NAME
                } else {
                    EditorColorScheme.LITERAL
                }
                addSpan(colors, lineIdx, start, colorId)
                addSpan(colors, lineIdx, i, EditorColorScheme.TEXT_NORMAL)
                continue
            }

            // XML tags
            if (kind == EditorSyntaxKind.XML && ch == '<') {
                val start = i
                i++
                if (i < len && line[i] == '/') i++
                while (i < len && (line[i].isLetterOrDigit() || line[i] in ":_.-")) i++
                addSpan(colors, lineIdx, start, EditorColorScheme.HTML_TAG)
                addSpan(colors, lineIdx, i, EditorColorScheme.TEXT_NORMAL)
                continue
            }

            // Numbers
            if (ch.isDigit()) {
                val start = i
                while (i < len && (line[i].isLetterOrDigit() || line[i] == '.' || line[i] == '_')) {
                    i++
                }
                addSpan(colors, lineIdx, start, EditorColorScheme.LITERAL)
                addSpan(colors, lineIdx, i, EditorColorScheme.TEXT_NORMAL)
                continue
            }

            // Identifiers / Keywords
            if (ch.isLetter() || ch == '_' || ch == '@') {
                val start = i
                i++
                while (i < len && (line[i].isLetterOrDigit() || line[i] == '_')) {
                    i++
                }
                val word = line.substring(start, i)
                val colorId = when {
                    word.startsWith("@") && (kind == EditorSyntaxKind.KOTLIN ||
                        kind == EditorSyntaxKind.JAVA || kind == EditorSyntaxKind.PYTHON) ->
                        EditorColorScheme.ANNOTATION
                    word in keywords -> EditorColorScheme.KEYWORD
                    else -> EditorColorScheme.TEXT_NORMAL
                }
                if (colorId != EditorColorScheme.TEXT_NORMAL) {
                    addSpan(colors, lineIdx, start, colorId)
                    addSpan(colors, lineIdx, i, EditorColorScheme.TEXT_NORMAL)
                }
                continue
            }

            i++
        }
        colors.addNormalIfNull()
    }

    private fun addSpan(
        colors: MappedSpans.Builder,
        line: Int,
        column: Int,
        colorId: Int,
        bold: Boolean = false
    ) {
        val style = TextStyle.makeStyle(colorId, 0, bold, false, false)
        colors.addIfNeeded(line, column, style)
    }

    companion object {
        private val JSON_KEYWORDS = setOf("true", "false", "null")
        private val SHELL_KEYWORDS = setOf(
            "if", "then", "else", "elif", "fi", "for", "while", "until", "do", "done",
            "case", "esac", "in", "function", "return", "exit", "export", "local", "echo",
            "true", "false"
        )
        private val KOTLIN_KEYWORDS = setOf(
            "package", "import", "class", "interface", "object", "fun", "val", "var",
            "if", "else", "when", "for", "while", "do", "return", "break", "continue",
            "try", "catch", "finally", "throw", "private", "public", "protected", "internal",
            "override", "open", "abstract", "sealed", "data", "enum", "companion", "suspend",
            "true", "false", "null", "this", "super", "is", "as", "in", "out"
        )
        private val JAVA_KEYWORDS = setOf(
            "package", "import", "class", "interface", "enum", "extends", "implements",
            "public", "private", "protected", "static", "final", "abstract", "void",
            "int", "long", "double", "float", "boolean", "char", "byte", "short",
            "if", "else", "switch", "case", "default", "for", "while", "do", "return",
            "break", "continue", "try", "catch", "finally", "throw", "throws", "new",
            "true", "false", "null", "this", "super"
        )
        private val PYTHON_KEYWORDS = setOf(
            "def", "class", "import", "from", "as", "if", "elif", "else", "for", "while",
            "break", "continue", "return", "yield", "try", "except", "finally", "raise",
            "with", "pass", "lambda", "async", "await", "in", "is", "not", "and", "or",
            "True", "False", "None", "self"
        )

        private fun keywordsFor(kind: EditorSyntaxKind): Set<String> = when (kind) {
            EditorSyntaxKind.JSON -> JSON_KEYWORDS
            EditorSyntaxKind.SHELL -> SHELL_KEYWORDS
            EditorSyntaxKind.KOTLIN -> KOTLIN_KEYWORDS
            EditorSyntaxKind.JAVA -> JAVA_KEYWORDS
            EditorSyntaxKind.PYTHON -> PYTHON_KEYWORDS
            else -> emptySet()
        }
    }
}
