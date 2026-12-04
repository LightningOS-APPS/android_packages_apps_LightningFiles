/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import com.google.android.material.R as MaterialR
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.getColorByAttr
import me.zhanghai.android.fastscroll.FastScroller
import me.zhanghai.android.fastscroll.FastScrollerBuilder

object ThemedFastScroller {
    fun create(view: ViewGroup): FastScroller =
        FastScrollerBuilder(view)
            .useMd2Style()
            .setPopupStyle { popupView ->
                val context = popupView.context
                val height = context.dpToDimensionPixelSize(36)
                val horizontalPadding = context.dpToDimensionPixelSize(14)
                val marginEnd = context.dpToDimensionPixelSize(20)
                val cornerRadius = height / 2f
                val strokeWidth = context.dpToDimensionPixelSize(1)

                popupView.layoutParams = (popupView.layoutParams as? FrameLayout.LayoutParams
                    ?: FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        height
                    )).apply {
                    width = ViewGroup.LayoutParams.WRAP_CONTENT
                    this.height = height
                    gravity = Gravity.CENTER_VERTICAL or Gravity.END
                    this.marginEnd = marginEnd
                }
                popupView.minimumWidth = context.dpToDimensionPixelSize(48)
                popupView.minimumHeight = height
                popupView.setPaddingRelative(horizontalPadding, 0, horizontalPadding, 0)
                popupView.gravity = Gravity.CENTER
                popupView.maxLines = 1
                popupView.ellipsize = TextUtils.TruncateAt.END
                popupView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                popupView.setTypeface(popupView.typeface, Typeface.BOLD)
                popupView.setTextColor(context.getColorByAttr(MaterialR.attr.colorOnSecondaryContainer))
                popupView.elevation = context.dpToDimensionPixelSize(4).toFloat()
                popupView.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    this.cornerRadius = cornerRadius
                    setColor(context.getColorByAttr(MaterialR.attr.colorSecondaryContainer))
                    setStroke(strokeWidth, context.getColorByAttr(MaterialR.attr.colorOutlineVariant))
                }
            }
            .build()
}
