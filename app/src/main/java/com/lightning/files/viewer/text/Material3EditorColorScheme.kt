/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.viewer.text

import android.content.Context
import androidx.appcompat.R as AppCompatR
import androidx.core.graphics.ColorUtils
import com.google.android.material.R as MaterialR
import com.lightning.files.util.getColorByAttr
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme

class Material3EditorColorScheme(context: Context) : EditorColorScheme() {
    init {
        val surfaceContainerLow = context.getColorByAttr(MaterialR.attr.colorSurfaceContainerLow)
        val onSurface = context.getColorByAttr(MaterialR.attr.colorOnSurface)
        val onSurfaceVariant = context.getColorByAttr(MaterialR.attr.colorOnSurfaceVariant)
        val primary = context.getColorByAttr(AppCompatR.attr.colorPrimary)
        val primaryContainer = context.getColorByAttr(MaterialR.attr.colorPrimaryContainer)
        val secondary = context.getColorByAttr(MaterialR.attr.colorSecondary)
        val tertiary = context.getColorByAttr(MaterialR.attr.colorTertiary)
        val outlineVariant = context.getColorByAttr(MaterialR.attr.colorOutlineVariant)

        val currentLineColor = ColorUtils.setAlphaComponent(primaryContainer, 72)
        val selectionBgColor = ColorUtils.setAlphaComponent(primaryContainer, 170)
        val matchBgColor = ColorUtils.setAlphaComponent(primaryContainer, 210)
        val commentColor = ColorUtils.setAlphaComponent(onSurfaceVariant, 190)

        setColor(WHOLE_BACKGROUND, surfaceContainerLow)
        setColor(LINE_NUMBER_BACKGROUND, surfaceContainerLow)
        setColor(LINE_DIVIDER, outlineVariant)
        setColor(TEXT_NORMAL, onSurface)
        setColor(LINE_NUMBER, onSurfaceVariant)
        setColor(LINE_NUMBER_CURRENT, primary)
        setColor(CURRENT_LINE, currentLineColor)
        setColor(SELECTION_INSERT, primary)
        setColor(SELECTION_HANDLE, primary)
        setColor(SELECTED_TEXT_BACKGROUND, selectionBgColor)
        setColor(MATCHED_TEXT_BACKGROUND, matchBgColor)
        setColor(SCROLL_BAR_THUMB, outlineVariant)
        setColor(SCROLL_BAR_THUMB_PRESSED, primary)
        setColor(SCROLL_BAR_TRACK, surfaceContainerLow)
        setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, primary)
        setColor(HIGHLIGHTED_DELIMITERS_BACKGROUND, currentLineColor)

        // Syntax tokens mapped to M3 dynamic roles
        setColor(KEYWORD, primary)
        setColor(OPERATOR, secondary)
        setColor(LITERAL, tertiary)
        setColor(COMMENT, commentColor)
        setColor(IDENTIFIER_NAME, onSurface)
        setColor(IDENTIFIER_VAR, secondary)
        setColor(FUNCTION_NAME, primary)
        setColor(ATTRIBUTE_NAME, secondary)
        setColor(ATTRIBUTE_VALUE, tertiary)
        setColor(HTML_TAG, primary)
        setColor(ANNOTATION, tertiary)
    }
}
