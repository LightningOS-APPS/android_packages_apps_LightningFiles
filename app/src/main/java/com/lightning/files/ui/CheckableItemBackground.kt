/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import androidx.annotation.AttrRes
import androidx.annotation.Dimension
import androidx.appcompat.graphics.drawable.AnimatedStateListDrawableCompat
import com.lightning.files.R
import com.lightning.files.util.asColor
import com.lightning.files.util.dpToDimension
import com.lightning.files.util.dpToDimensionPixelOffset
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.getDimensionPixelSizeByAttr
import com.lightning.files.util.shortAnimTime
import com.lightning.files.util.withModulatedAlpha

object CheckableItemBackground {
    @SuppressLint("RestrictedApi")
    fun create(
        @Dimension(unit = Dimension.DP) insetDp: Float,
        @Dimension(unit = Dimension.DP) cornerSizeDp: Float,
        context: Context
    ): Drawable = createCard(
        insetDp,
        cornerSizeDp,
        com.google.android.material.R.attr.colorSurfaceContainerLow,
        context
    )

    @SuppressLint("RestrictedApi")
    fun createCard(
        @Dimension(unit = Dimension.DP) insetDp: Float,
        @Dimension(unit = Dimension.DP) cornerSizeDp: Float,
        @AttrRes surfaceColorAttr: Int,
        context: Context
    ): Drawable =
        AnimatedStateListDrawableCompat().apply {
            val shortAnimTime = context.shortAnimTime
            setEnterFadeDuration(shortAnimTime)
            setExitFadeDuration(shortAnimTime)

            val cornerRadius = context.dpToDimension(cornerSizeDp)
            val insetPx = context.dpToDimensionPixelOffset(insetDp)
            val primaryColor = context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
            val surfaceColor = context.getColorByAttr(surfaceColorAttr)
            val strokeWidth = context.getDimensionPixelSizeByAttr(R.attr.cardStrokeWidth)
            val strokeColor = context.getColorByAttr(R.attr.colorCardStroke)
            val selectedStrokeWidth = context.dpToDimensionPixelSize(1.5f)

            val checkedShape = GradientDrawable().apply {
                this.cornerRadius = cornerRadius
                setColor(primaryColor.asColor().withModulatedAlpha(0.16f).value)
                setStroke(selectedStrokeWidth, primaryColor)
            }
            val defaultShape = GradientDrawable().apply {
                this.cornerRadius = cornerRadius
                setColor(surfaceColor)
                if (strokeWidth > 0) {
                    setStroke(strokeWidth, strokeColor)
                } else {
                    setStroke(0, Color.TRANSPARENT)
                }
            }

            val checkedDrawable = if (insetPx > 0) {
                InsetDrawable(checkedShape, insetPx)
            } else {
                checkedShape
            }
            val defaultDrawable = if (insetPx > 0) {
                InsetDrawable(defaultShape, insetPx)
            } else {
                defaultShape
            }

            addState(intArrayOf(android.R.attr.state_checked), checkedDrawable)
            addState(intArrayOf(), defaultDrawable)
        }
}
