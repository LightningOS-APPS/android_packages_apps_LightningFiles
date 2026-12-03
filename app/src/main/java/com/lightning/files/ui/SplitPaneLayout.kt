/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.ui

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.annotation.AttrRes
import com.lightning.files.util.dpToDimensionPixelSize

/**
 * Splits two equal-weight panes separated by a 1dp divider, always measuring both panes with
 * [MeasureSpec.EXACTLY] so nested [androidx.drawerlayout.widget.DrawerLayout] roots never fail.
 */
class SplitPaneLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {
    private val orientation: Int
    private val dividerSizePx = context.dpToDimensionPixelSize(1).coerceAtLeast(1)

    init {
        val a = context.obtainStyledAttributes(attrs, intArrayOf(android.R.attr.orientation))
        orientation = a.getInt(0, LinearLayout.VERTICAL)
        a.recycle()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalWidth = MeasureSpec.getSize(widthMeasureSpec)
        val totalHeight = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(totalWidth, totalHeight)

        if (childCount < 3) {
            return
        }
        val pane0 = getChildAt(0)
        val divider = getChildAt(1)
        val pane1 = getChildAt(2)

        if (orientation == LinearLayout.HORIZONTAL) {
            val availableWidth = (totalWidth - dividerSizePx).coerceAtLeast(0)
            val pane0Width = availableWidth / 2
            val pane1Width = availableWidth - pane0Width
            val heightSpec = MeasureSpec.makeMeasureSpec(totalHeight, MeasureSpec.EXACTLY)
            pane0.measure(MeasureSpec.makeMeasureSpec(pane0Width, MeasureSpec.EXACTLY), heightSpec)
            divider.measure(
                MeasureSpec.makeMeasureSpec(dividerSizePx, MeasureSpec.EXACTLY), heightSpec
            )
            pane1.measure(MeasureSpec.makeMeasureSpec(pane1Width, MeasureSpec.EXACTLY), heightSpec)
        } else {
            val availableHeight = (totalHeight - dividerSizePx).coerceAtLeast(0)
            val pane0Height = availableHeight / 2
            val pane1Height = availableHeight - pane0Height
            val widthSpec = MeasureSpec.makeMeasureSpec(totalWidth, MeasureSpec.EXACTLY)
            pane0.measure(widthSpec, MeasureSpec.makeMeasureSpec(pane0Height, MeasureSpec.EXACTLY))
            divider.measure(
                widthSpec, MeasureSpec.makeMeasureSpec(dividerSizePx, MeasureSpec.EXACTLY)
            )
            pane1.measure(widthSpec, MeasureSpec.makeMeasureSpec(pane1Height, MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (childCount < 3) {
            return
        }
        val pane0 = getChildAt(0)
        val divider = getChildAt(1)
        val pane1 = getChildAt(2)
        val width = r - l
        val height = b - t

        if (orientation == LinearLayout.HORIZONTAL) {
            val w0 = pane0.measuredWidth
            pane0.layout(0, 0, w0, height)
            divider.layout(w0, 0, w0 + dividerSizePx, height)
            pane1.layout(w0 + dividerSizePx, 0, width, height)
        } else {
            val h0 = pane0.measuredHeight
            pane0.layout(0, 0, width, h0)
            divider.layout(0, h0, width, h0 + dividerSizePx)
            pane1.layout(0, h0 + dividerSizePx, width, height)
        }
    }
}
