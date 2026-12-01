/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.View
import androidx.annotation.AttrRes
import androidx.appcompat.widget.SearchView
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import com.lightning.files.R
import com.lightning.files.compat.requireViewByIdCompat
import com.lightning.files.util.dpToDimension
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.getDimensionPixelSizeByAttr
import com.lightning.files.util.getDrawableByAttr

open class FixLayoutSearchView : SearchView {
    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, @AttrRes defStyleAttr: Int) : super(
        context, attrs, defStyleAttr
    )

    init {
        // A negative value won't work here because SearchView will use its preferred width as max
        // width instead.
        maxWidth = Int.MAX_VALUE
        setIconifiedByDefault(false)
        val searchEditFrame = requireViewByIdCompat<View>(androidx.appcompat.R.id.search_edit_frame)
        val verticalMargin = context.dpToDimensionPixelSize(6)
        searchEditFrame.updateLayoutParams<MarginLayoutParams> {
            leftMargin = 0
            rightMargin = context.dpToDimensionPixelSize(8)
            topMargin = verticalMargin
            bottomMargin = verticalMargin
        }
        val pillPaddingStart = context.dpToDimensionPixelSize(16)
        val pillPaddingEnd = context.dpToDimensionPixelSize(4)
        searchEditFrame.updatePaddingRelative(start = pillPaddingStart, end = pillPaddingEnd)
        searchEditFrame.background = GradientDrawable().apply {
            cornerRadius = context.dpToDimension(999)
            setColor(context.getColorByAttr(R.attr.colorSearchPill))
            val strokeWidth = context.getDimensionPixelSizeByAttr(R.attr.cardStrokeWidth)
            if (strokeWidth > 0) {
                setStroke(strokeWidth, context.getColorByAttr(R.attr.colorCardStroke))
            }
        }
        val searchPlate = requireViewByIdCompat<View>(androidx.appcompat.R.id.search_plate)
        searchPlate.background = null
        val searchMagIcon = findViewById<android.widget.ImageView>(androidx.appcompat.R.id.search_mag_icon)
        searchMagIcon?.apply {
            setImageDrawable(null)
            visibility = View.GONE
            updateLayoutParams {
                width = 0
                height = 0
            }
        }
        val searchSrcText = requireViewByIdCompat<View>(androidx.appcompat.R.id.search_src_text)
        searchSrcText.updatePaddingRelative(start = 0, end = 0)
        val searchCloseBtn = requireViewByIdCompat<View>(androidx.appcompat.R.id.search_close_btn)
        val searchCloseBtnPaddingHorizontal = searchCloseBtn.context.dpToDimensionPixelSize(12)
        searchCloseBtn.updatePaddingRelative(
            start = searchCloseBtnPaddingHorizontal, end = searchCloseBtnPaddingHorizontal
        )
        searchCloseBtn.background = searchCloseBtn.context
            .getDrawableByAttr(androidx.appcompat.R.attr.actionBarItemBackground)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val searchMagIcon = findViewById<android.widget.ImageView>(androidx.appcompat.R.id.search_mag_icon)
        if (searchMagIcon != null && searchMagIcon.visibility != View.GONE) {
            searchMagIcon.setImageDrawable(null)
            searchMagIcon.visibility = View.GONE
        }
    }
}
