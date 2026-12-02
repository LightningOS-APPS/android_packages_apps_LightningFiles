/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.filelist

import com.lightning.files.file.FileItem
import java.util.regex.PatternSyntaxException

enum class BulkRenameMode {
    FIND_REPLACE,
    REGEX,
    NUMBERING
}

data class BulkRenameConfig(
    val mode: BulkRenameMode = BulkRenameMode.FIND_REPLACE,
    val find: String = "",
    val replace: String = "",
    val matchCase: Boolean = false,
    val template: String = "{name}_{n}",
    val startNumber: Int = 1,
    val paddingDigits: Int = 3,
    val keepExtension: Boolean = true
)

enum class BulkRenameErrorType {
    EMPTY,
    INVALID_CHARS,
    DUPLICATE,
    CONFLICT_EXISTING
}

data class BulkRenamePreviewItem(
    val file: FileItem,
    val originalName: String,
    val newName: String,
    val isChanged: Boolean,
    val errorType: BulkRenameErrorType? = null
) {
    val isValid: Boolean
        get() = errorType == null
}

data class BulkRenameResult(
    val items: List<BulkRenamePreviewItem>,
    val changedCount: Int,
    val hasErrors: Boolean,
    val regexError: String? = null
)

object BulkRenameEngine {
    fun evaluate(
        files: List<FileItem>,
        config: BulkRenameConfig,
        existingUnselectedNames: Set<String> = emptySet()
    ): BulkRenameResult {
        val compiledRegex: Regex? = if (config.mode == BulkRenameMode.REGEX && config.find.isNotEmpty()) {
            try {
                val options = if (config.matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE)
                Regex(config.find, options)
            } catch (e: PatternSyntaxException) {
                return BulkRenameResult(
                    items = files.map { file ->
                        BulkRenamePreviewItem(
                            file = file,
                            originalName = file.name,
                            newName = file.name,
                            isChanged = false
                        )
                    },
                    changedCount = 0,
                    hasErrors = true,
                    regexError = e.description ?: e.message
                )
            }
        } else {
            null
        }

        val rawNewNames = mutableListOf<String>()
        for ((index, file) in files.withIndex()) {
            val originalName = file.name
            val splitExtension = config.keepExtension &&
                !file.attributes.isDirectory &&
                file.extension.isNotEmpty()
            val stem = if (splitExtension) file.baseName else originalName
            val suffix = if (splitExtension) ".${file.extension}" else ""

            val transformedStem = try {
                when (config.mode) {
                    BulkRenameMode.FIND_REPLACE -> {
                        if (config.find.isEmpty()) {
                            stem
                        } else {
                            stem.replace(
                                config.find,
                                config.replace,
                                ignoreCase = !config.matchCase
                            )
                        }
                    }
                    BulkRenameMode.REGEX -> {
                        if (compiledRegex == null) {
                            stem
                        } else {
                            compiledRegex.replace(stem, config.replace)
                        }
                    }
                    BulkRenameMode.NUMBERING -> {
                        val number = (config.startNumber + index)
                            .coerceAtLeast(0)
                            .toString()
                            .padStart(config.paddingDigits.coerceIn(1, 8), '0')
                        val template = config.template
                        if (template.isEmpty()) {
                            "${stem}_$number"
                        } else {
                            var result = template
                                .replace("{name}", stem)
                                .replace("{n}", number)
                            if (!template.contains("{n}")) {
                                result = "${result}_$number"
                            }
                            result
                        }
                    }
                }
            } catch (e: RuntimeException) {
                return BulkRenameResult(
                    items = files.map { f ->
                        BulkRenamePreviewItem(
                            file = f,
                            originalName = f.name,
                            newName = f.name,
                            isChanged = false
                        )
                    },
                    changedCount = 0,
                    hasErrors = true,
                    regexError = e.message
                )
            }

            rawNewNames += transformedStem + suffix
        }

        // Group by parent path + target name to detect duplicate target names in the same folder.
        val targetCounts = mutableMapOf<Pair<String, String>, Int>()
        for (i in files.indices) {
            val parentKey = files[i].path.parent?.toString().orEmpty()
            val key = parentKey to rawNewNames[i]
            targetCounts[key] = (targetCounts[key] ?: 0) + 1
        }

        val items = files.indices.map { i ->
            val file = files[i]
            val originalName = file.name
            val newName = rawNewNames[i]
            val parentKey = file.path.parent?.toString().orEmpty()
            val errorType = when {
                newName.isEmpty() || newName == "." || newName == ".." -> BulkRenameErrorType.EMPTY
                newName.contains('/') || newName.contains('\u0000') ->
                    BulkRenameErrorType.INVALID_CHARS
                (targetCounts[parentKey to newName] ?: 0) > 1 -> BulkRenameErrorType.DUPLICATE
                newName != originalName && newName in existingUnselectedNames ->
                    BulkRenameErrorType.CONFLICT_EXISTING
                else -> null
            }
            BulkRenamePreviewItem(
                file = file,
                originalName = originalName,
                newName = newName,
                isChanged = newName != originalName,
                errorType = errorType
            )
        }

        val changedCount = items.count { it.isChanged }
        val hasErrors = items.any { !it.isValid }
        return BulkRenameResult(
            items = items,
            changedCount = changedCount,
            hasErrors = hasErrors
        )
    }
}
