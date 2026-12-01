/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Parcelable
import android.util.AttributeSet
import android.util.Property
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import androidx.core.view.setMargins
import androidx.core.view.updateLayoutParams
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.leinardi.android.speeddial.FabWithLabelView
import com.leinardi.android.speeddial.SpeedDialActionItem
import com.leinardi.android.speeddial.SpeedDialView
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.compat.setTextAppearanceCompat
import com.lightning.files.util.ParcelableState
import com.lightning.files.util.asColor
import com.lightning.files.util.dpToDimension
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.getDimensionPixelSizeByAttr
import com.lightning.files.util.getParcelableSafe
import com.lightning.files.util.getResourceIdByAttr
import com.lightning.files.util.isMaterial3Theme
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.shortAnimTime
import com.lightning.files.util.withModulatedAlpha

class ThemedSpeedDialView : SpeedDialView {
    private var onChangeListener: OnChangeListener? = null

    private var mainFabAnimator: Animator? = null

    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, @AttrRes defStyleAttr: Int) : super(
        context, attrs, defStyleAttr
    )

    init {
        // Work around ripple bug on Android 12 when useCompatPadding = true.
        // @see https://github.com/material-components/material-components-android/issues/2617
        mainFab.apply {
            updateLayoutParams<MarginLayoutParams> {
                setMargins(context.dpToDimensionPixelSize(16))
            }
            useCompatPadding = false
        }
        val context = context
        if (context.isMaterial3Theme) {
            mainFabClosedBackgroundColor =
                context.getColorByAttr(com.google.android.material.R.attr.colorPrimaryContainer)
            mainFabClosedIconColor =
                context.getColorByAttr(com.google.android.material.R.attr.colorOnPrimaryContainer)
            mainFabOpenedBackgroundColor =
                context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
            mainFabOpenedIconColor =
                context.getColorByAttr(com.google.android.material.R.attr.colorOnPrimary)
        } else {
            mainFabClosedBackgroundColor =
                context.getColorByAttr(com.google.android.material.R.attr.colorSecondary)
            mainFabClosedIconColor =
                context.getColorByAttr(com.google.android.material.R.attr.colorOnSecondary)
            mainFabOpenedBackgroundColor = mainFabClosedBackgroundColor
            mainFabOpenedIconColor = mainFabClosedIconColor
        }
        // Always use our own animation to fix the library issue that ripple is rotated as well,
        // and to smoothly crossfade + rotate between the Lightning icon and close (X) icon.
        val closedDrawable = mainFab.drawable.mutate()
        val openedDrawable =
            ContextCompat.getDrawable(context, R.drawable.close_icon_white_24dp)!!.mutate()
        val mainFabDrawable = MorphIconDrawable(closedDrawable, openedDrawable)
        mainFabAnimationRotateAngle = 0f
        setMainFabClosedDrawable(mainFabDrawable)
        super.setOnChangeListener(object : OnChangeListener {
            override fun onMainActionSelected(): Boolean =
                onChangeListener?.onMainActionSelected() ?: false

            override fun onToggleChanged(isOpen: Boolean) {
                performTickHaptic()
                mainFabAnimator?.cancel()
                mainFabAnimator = createMainFabAnimator(isOpen).apply {
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            mainFabAnimator = null
                        }
                    })
                    start()
                }
                onChangeListener?.onToggleChanged(isOpen)
            }
        })
    }

    override fun setOnChangeListener(onChangeListener: OnChangeListener?) {
        this.onChangeListener = onChangeListener
    }

    private fun createMainFabAnimator(isOpen: Boolean): Animator =
        AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofArgb(
                    mainFab, VIEW_PROPERTY_BACKGROUND_TINT,
                    if (isOpen) mainFabOpenedBackgroundColor else mainFabClosedBackgroundColor
                ),
                ObjectAnimator.ofArgb(
                    mainFab, IMAGE_VIEW_PROPERTY_IMAGE_TINT,
                    if (isOpen) mainFabOpenedIconColor else mainFabClosedIconColor
                ),
                ObjectAnimator.ofInt(
                    mainFab.drawable, DRAWABLE_PROPERTY_LEVEL, if (isOpen) 10000 else 0
                )
            )
            duration = context.shortAnimTime.toLong()
            interpolator = FastOutSlowInInterpolator()
        }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()

        val overlayLayout = overlayLayout
        if (overlayLayout != null) {
            val surfaceColor =
                context.getColorByAttr(com.google.android.material.R.attr.colorSurface)
            val overlayColor = surfaceColor.asColor().withModulatedAlpha(0.87f).value
            overlayLayout.setBackgroundColor(overlayColor)
        }
    }

    override fun addActionItem(
        actionItem: SpeedDialActionItem,
        position: Int,
        animate: Boolean
    ): FabWithLabelView? {
        val context = context
        val isMaterial3Theme = context.isMaterial3Theme
        val fabImageTintColor = if (isMaterial3Theme) {
            context.getColorByAttr(com.google.android.material.R.attr.colorOnSecondaryContainer)
        } else {
            context.getColorByAttr(com.google.android.material.R.attr.colorSecondary)
        }
        val fabBackgroundColor = if (isMaterial3Theme) {
            context.getColorByAttr(com.google.android.material.R.attr.colorSecondaryContainer)
        } else {
            context.getColorByAttr(com.google.android.material.R.attr.colorSurface)
        }
        val labelColor = context.getColorByAttr(com.google.android.material.R.attr.colorOnSurface)
        val labelBackgroundColor = if (isMaterial3Theme) {
            context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        } else {
            // Label view doesn't have enough elevation (only 1dp) for elevation overlay to work
            // well.
            context.getColorByAttr(androidx.appcompat.R.attr.colorBackgroundFloating)
        }
        val actionItem = SpeedDialActionItem.Builder(
            actionItem.id,
            // Should not be a resource, pass null to fail fast.
            actionItem.getFabImageDrawable(null)
        )
            .setLabel(actionItem.getLabel(context))
            .setFabImageTintColor(fabImageTintColor)
            .setFabBackgroundColor(fabBackgroundColor)
            .setLabelColor(labelColor)
            .setLabelBackgroundColor(labelBackgroundColor)
            .setLabelClickable(actionItem.isLabelClickable)
            .setTheme(actionItem.theme)
            .create()
        return super.addActionItem(actionItem, position, animate)?.apply {
            fab.apply {
                updateLayoutParams<MarginLayoutParams> {
                    val horizontalMargin = context.dpToDimensionPixelSize(20)
                    setMargins(horizontalMargin, 0, horizontalMargin, 0)
                }
                useCompatPadding = false
            }
            if (isMaterial3Theme) {
                labelBackground.apply {
                    useCompatPadding = false
                    radius = context.dpToDimension(16)
                    cardElevation = 0f
                    val strokeW = context.getDimensionPixelSizeByAttr(R.attr.cardStrokeWidth)
                    if (strokeW > 0) {
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpToDimension(16)
                            setColor(labelBackgroundColor)
                            setStroke(strokeW, context.getColorByAttr(R.attr.colorCardStroke))
                        }
                    }
                    val padH = context.dpToDimensionPixelSize(12)
                    val padV = context.dpToDimensionPixelSize(6)
                    setContentPadding(padH, padV, padH, padV)
                    (getChildAt(0) as TextView).apply {
                        setTextAppearanceCompat(
                            context.getResourceIdByAttr(
                                com.google.android.material.R.attr.textAppearanceLabelLarge
                            )
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(): Parcelable {
        val superState = (super.onSaveInstanceState() as Bundle)
            .getParcelableSafe<Parcelable>("superState")
        return State(superState, isOpen)
    }

    override fun onRestoreInstanceState(state: Parcelable) {
        state as State
        super.onRestoreInstanceState(state.superState)
        if (state.isOpen) {
            toggle(false)
        }
    }

    companion object {
        private val VIEW_PROPERTY_BACKGROUND_TINT =
            object : Property<View, Int>(Int::class.java, "backgroundTint") {
                override fun get(view: View): Int? = view.backgroundTintList!!.defaultColor

                override fun set(view: View, value: Int?) {
                    view.backgroundTintList = ColorStateList.valueOf(value!!)
                }
            }

        private val IMAGE_VIEW_PROPERTY_IMAGE_TINT =
            object : Property<ImageView, Int>(Int::class.java, "imageTint") {
                override fun get(view: ImageView): Int? = view.imageTintList!!.defaultColor

                override fun set(view: ImageView, value: Int?) {
                    view.imageTintList = ColorStateList.valueOf(value!!)
                }
            }

        private val DRAWABLE_PROPERTY_LEVEL =
            object : Property<Drawable, Int>(Int::class.java, "level") {
                override fun get(drawable: Drawable): Int? = drawable.level

                override fun set(drawable: Drawable, value: Int?) {
                    drawable.level = value!!
                }
            }
    }

    private class MorphIconDrawable(
        private val closedDrawable: Drawable,
        private val openedDrawable: Drawable
    ) : Drawable() {
        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            closedDrawable.bounds = bounds
            openedDrawable.bounds = bounds
        }

        override fun onLevelChange(level: Int): Boolean {
            invalidateSelf()
            return true
        }

        override fun draw(canvas: Canvas) {
            val fraction = (level / 10000f).coerceIn(0f, 1f)
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()

            if (fraction < 1f) {
                val closedAlpha = ((1f - fraction) * 255f).toInt().coerceIn(0, 255)
                val closedScale = 1f - 0.25f * fraction
                val closedRotation = 90f * fraction
                val saveCount = canvas.save()
                canvas.rotate(closedRotation, cx, cy)
                canvas.scale(closedScale, closedScale, cx, cy)
                closedDrawable.alpha = closedAlpha
                closedDrawable.draw(canvas)
                canvas.restoreToCount(saveCount)
            }

            if (fraction > 0f) {
                val openedAlpha = (fraction * 255f).toInt().coerceIn(0, 255)
                val openedScale = 0.75f + 0.25f * fraction
                val openedRotation = -90f * (1f - fraction)
                val saveCount = canvas.save()
                canvas.rotate(openedRotation, cx, cy)
                canvas.scale(openedScale, openedScale, cx, cy)
                openedDrawable.alpha = openedAlpha
                openedDrawable.draw(canvas)
                canvas.restoreToCount(saveCount)
            }
        }

        override fun setAlpha(alpha: Int) {
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            closedDrawable.colorFilter = colorFilter
            openedDrawable.colorFilter = colorFilter
            invalidateSelf()
        }

        override fun setTintList(tint: ColorStateList?) {
            closedDrawable.setTintList(tint)
            openedDrawable.setTintList(tint)
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun getIntrinsicWidth(): Int =
            maxOf(closedDrawable.intrinsicWidth, openedDrawable.intrinsicWidth)

        override fun getIntrinsicHeight(): Int =
            maxOf(closedDrawable.intrinsicHeight, openedDrawable.intrinsicHeight)
    }

    @Parcelize
    private class State(val superState: Parcelable?, val isOpen: Boolean) : ParcelableState
}
