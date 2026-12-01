/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.util.AttributeSet
import android.widget.FrameLayout
import androidx.annotation.AttrRes
import androidx.annotation.StyleRes
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.MaterialShapeUtils
import com.google.android.material.shape.ShapeAppearanceModel
import com.lightning.files.R
import com.lightning.files.util.dpToDimension
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.getDimensionByAttr

class BottomBarLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = 0,
    @StyleRes defStyleRes: Int = 0
) : FrameLayout(context, attrs, defStyleAttr, defStyleRes) {
    init {
        val background = background
        val fillColorInt = if (background is ColorDrawable) {
            background.color
        } else {
            context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        }
        val cornerRadius = context.dpToDimension(24)
        val shapeModel = ShapeAppearanceModel.builder()
            .setTopLeftCornerSize(cornerRadius)
            .setTopRightCornerSize(cornerRadius)
            .build()
        this.background = MaterialShapeDrawable(shapeModel).apply {
            fillColor = ColorStateList.valueOf(fillColorInt)
            val strokeWidth = context.getDimensionByAttr(R.attr.cardStrokeWidth)
            if (strokeWidth > 0f) {
                setStroke(strokeWidth, context.getColorByAttr(R.attr.colorCardStroke))
            }
            elevation = this@BottomBarLayout.elevation
        }
        clipToOutline = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()

        MaterialShapeUtils.setParentAbsoluteElevation(this)
    }

    override fun setElevation(elevation: Float) {
        super.setElevation(elevation)

        MaterialShapeUtils.setElevation(this, elevation)
    }
}
