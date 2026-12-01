/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.annotation.AttrRes
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withRotation
import androidx.core.graphics.withScale
import androidx.core.graphics.withTranslation
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.performTickHaptic
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Animated Material 3 Expressive empty-folder illustration for LightningOS:
 * a curious Lightning spark character peeking out of an open folder with a
 * magnifying glass, scanning around for files.
 */
class LightningEmptyFolderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val colorPrimary = context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
    private val colorOnPrimary =
        context.getColorByAttr(com.google.android.material.R.attr.colorOnPrimary)
    private val colorPrimaryContainer =
        context.getColorByAttr(com.google.android.material.R.attr.colorPrimaryContainer)
    private val colorOnPrimaryContainer =
        context.getColorByAttr(com.google.android.material.R.attr.colorOnPrimaryContainer)
    private val colorSecondary =
        context.getColorByAttr(com.google.android.material.R.attr.colorSecondary)
    private val colorSecondaryContainer =
        context.getColorByAttr(com.google.android.material.R.attr.colorSecondaryContainer)
    private val colorTertiary =
        context.getColorByAttr(com.google.android.material.R.attr.colorTertiary)
    private val colorTertiaryContainer =
        context.getColorByAttr(com.google.android.material.R.attr.colorTertiaryContainer)
    private val colorSurfaceContainerHigh =
        context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh)
    private val colorSurfaceContainerHighest =
        context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerHighest)
    private val colorOnSurfaceVariant =
        context.getColorByAttr(com.google.android.material.R.attr.colorOnSurfaceVariant)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val backdropPath = Path()
    private val folderBackPath = Path()
    private val folderFrontPath = Path()
    private val boltPath = Path()
    private val sparkPath = Path()
    private val tempRect = RectF()

    private var phase = 0f
    private var tapBoost = 0f

    private val loopAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 4200L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    private var tapAnimator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = false
        setOnClickListener {
            it.performTickHaptic()
            triggerTapBounce()
        }
    }

    private fun triggerTapBounce() {
        tapAnimator?.cancel()
        tapAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 520L
            addUpdateListener {
                tapBoost = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimationState()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loopAnimator.cancel()
        tapAnimator?.cancel()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimationState()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimationState()
    }

    private fun updateAnimationState() {
        val animatorsEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            true
        }
        val shouldRun = isAttachedToWindow && isShown && animatorsEnabled
        if (shouldRun) {
            if (!loopAnimator.isStarted) {
                loopAnimator.start()
            }
        } else {
            loopAnimator.cancel()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultSize = (168f * resources.displayMetrics.density).toInt()
        setMeasuredDimension(
            resolveSize(defaultSize, widthMeasureSpec),
            resolveSize(defaultSize, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return

        val scale = size / 168f
        canvas.save()
        canvas.translate((width - size) / 2f, (height - size) / 2f)
        canvas.scale(scale, scale)

        val t = phase * 2f * PI.toFloat()
        val hoverY = sin(t * 2f) * 3.2f - tapBoost * 8f * sin(tapBoost * PI.toFloat())
        val lookSweep = sin(t) // -1 (left) .. +1 (right)
        val headTilt = lookSweep * 7f
        val blink = computeBlinkAmount(phase)

        // 1. Expressive M3 Scalloped Backdrop (gently breathing & rotating)
        canvas.withRotation(sin(t) * 3.5f, 84f, 84f) {
            val bgScale = 1f + sin(t * 2f) * 0.02f
            canvas.withScale(bgScale, bgScale, 84f, 84f) {
                buildScallopedBackdrop(backdropPath)
                fillPaint.color = colorSurfaceContainerHigh
                canvas.drawPath(backdropPath, fillPaint)
            }
        }

        // 2. Subtle floating accent pill inside the backdrop
        val orb2Y = 112f + cos(t + 0.4f) * 3.5f
        fillPaint.color = ColorUtils.setAlphaComponent(colorSecondaryContainer, 190)
        tempRect.set(116f, orb2Y - 5f, 136f, orb2Y + 5f)
        canvas.drawRoundRect(tempRect, 5f, 5f, fillPaint)

        // 3. Folder Back & Interior Shadow
        buildFolderBack(folderBackPath)
        fillPaint.color = ColorUtils.blendARGB(colorPrimaryContainer, colorSurfaceContainerHighest, 0.32f)
        canvas.drawPath(folderBackPath, fillPaint)

        // Subtle rim on folder back tab so the folder silhouette reads clearly
        strokePaint.color = ColorUtils.setAlphaComponent(colorPrimary, 95)
        strokePaint.strokeWidth = 1.6f
        canvas.drawLine(39f, 59f, 64f, 59f, strokePaint)

        // Soft interior pocket behind the peeking character
        fillPaint.color = ColorUtils.blendARGB(colorSurfaceContainerHighest, colorOnPrimaryContainer, 0.14f)
        tempRect.set(38f, 74f, 130f, 118f)
        canvas.drawRoundRect(tempRect, 8f, 8f, fillPaint)

        // 4. Curious Lightning Spark Character peeking out of the folder
        canvas.withTranslation(0f, hoverY) {
            canvas.withRotation(headTilt, 84f, 82f) {
                // Character body: expressive rounded lightning bolt silhouette
                buildCharacterBolt(boltPath)
                fillPaint.color = colorPrimary
                canvas.drawPath(boltPath, fillPaint)

                // Expressive eyes looking left/right & blinking
                val eyeOffsetX = lookSweep * 3.2f
                val eyeOffsetY = cos(t * 2f) * 1.0f
                val eyeRadiusX = 2.4f
                val eyeRadiusY = 3.1f * (1f - blink * 0.85f)

                fillPaint.color = colorOnPrimary
                // Left eye
                tempRect.set(
                    76f + eyeOffsetX - eyeRadiusX,
                    57f + eyeOffsetY - eyeRadiusY,
                    76f + eyeOffsetX + eyeRadiusX,
                    57f + eyeOffsetY + eyeRadiusY
                )
                canvas.drawOval(tempRect, fillPaint)

                // Right eye
                tempRect.set(
                    88f + eyeOffsetX - eyeRadiusX,
                    57f + eyeOffsetY - eyeRadiusY,
                    88f + eyeOffsetX + eyeRadiusX,
                    57f + eyeOffsetY + eyeRadiusY
                )
                canvas.drawOval(tempRect, fillPaint)

                // Tiny curious mouth ('o' when scanning, smile on tap)
                if (tapBoost > 0.1f) {
                    strokePaint.color = colorOnPrimary
                    strokePaint.strokeWidth = 2f
                    tempRect.set(79f + eyeOffsetX, 63f, 85f + eyeOffsetX, 68f)
                    canvas.drawArc(tempRect, 15f, 150f, false, strokePaint)
                } else {
                    fillPaint.color = colorOnPrimary
                    canvas.drawCircle(82f + eyeOffsetX, 65.5f, 1.5f, fillPaint)
                }
            }
        }

        // 5. Folder Front Flap (slightly opens/tilts with hover)
        val flapSquash = 1f - sin(t * 2f) * 0.015f
        canvas.withScale(1f, flapSquash, 84f, 126f) {
            buildFolderFront(folderFrontPath)
            fillPaint.color = colorPrimaryContainer
            canvas.drawPath(folderFrontPath, fillPaint)

            // Crisp top rim highlight on front flap
            strokePaint.color = ColorUtils.setAlphaComponent(colorPrimary, 135)
            strokePaint.strokeWidth = 2f
            canvas.drawLine(36f, 83f, 132f, 83f, strokePaint)
        }

        // 6. Sweeping Magnifying Glass (checking the empty folder!)
        val glassX = 104f + lookSweep * 13f
        val glassY = 82f + sin(t * 2f + 1.2f) * 3f - tapBoost * 5f
        val glassRot = -18f + lookSweep * 14f
        canvas.withTranslation(glassX, glassY) {
            canvas.withRotation(glassRot) {
                // Handle
                strokePaint.color = colorOnSurfaceVariant
                strokePaint.strokeWidth = 4.2f
                canvas.drawLine(7f, 7f, 16f, 16f, strokePaint)

                // Lens fill
                fillPaint.color = ColorUtils.setAlphaComponent(colorSurfaceContainerHighest, 215)
                canvas.drawCircle(0f, 0f, 10.5f, fillPaint)

                // Lens glint
                strokePaint.color = ColorUtils.setAlphaComponent(colorOnPrimary, 190)
                strokePaint.strokeWidth = 1.8f
                tempRect.set(-6f, -6f, 6f, 6f)
                canvas.drawArc(tempRect, 200f, 75f, false, strokePaint)

                // Lens rim
                strokePaint.color = colorSecondary
                strokePaint.strokeWidth = 3f
                canvas.drawCircle(0f, 0f, 10.5f, strokePaint)
            }
        }

        // 7. Animated Electric Sparkles
        drawSparkle(canvas, 126f, 44f, 6.5f, phase, 0.0f, colorPrimary)
        drawSparkle(canvas, 44f, 66f, 5.0f, phase, 0.35f, colorSecondary)
        drawSparkle(canvas, 118f, 66f, 4.5f, phase, 0.68f, colorPrimary)
        if (tapBoost > 0.05f) {
            drawSparkle(canvas, 62f, 34f, 7f * tapBoost, 0.25f, 0f, colorPrimary)
            drawSparkle(canvas, 106f, 32f, 6f * tapBoost, 0.25f, 0f, colorSecondary)
        }

        canvas.restore()
    }

    private fun computeBlinkAmount(p: Float): Float {
        // Quick double-blink around p = 0.22 and single blink around p = 0.74
        return when {
            p in 0.20f..0.24f -> sin(((p - 0.20f) / 0.04f) * PI.toFloat())
            p in 0.72f..0.76f -> sin(((p - 0.72f) / 0.04f) * PI.toFloat())
            else -> 0f
        }
    }

    private fun drawSparkle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        maxRadius: Float,
        phase: Float,
        offset: Float,
        color: Int
    ) {
        val local = (phase + offset) % 1f
        val pulse = sin(local * PI.toFloat())
        val r = maxRadius * (0.4f + 0.6f * pulse)
        val alpha = (110 + 145 * pulse).toInt().coerceIn(0, 255)
        fillPaint.color = ColorUtils.setAlphaComponent(color, alpha)
        sparkPath.reset()
        sparkPath.moveTo(cx, cy - r)
        sparkPath.quadTo(cx, cy, cx + r, cy)
        sparkPath.quadTo(cx, cy, cx, cy + r)
        sparkPath.quadTo(cx, cy, cx - r, cy)
        sparkPath.quadTo(cx, cy, cx, cy - r)
        sparkPath.close()
        canvas.drawPath(sparkPath, fillPaint)
    }

    private fun buildScallopedBackdrop(path: Path) {
        path.reset()
        path.moveTo(84f, 16f)
        path.cubicTo(101f, 16f, 113f, 23f, 125f, 33f)
        path.cubicTo(137f, 43f, 152f, 57f, 152f, 84f)
        path.cubicTo(152f, 111f, 137f, 125f, 125f, 135f)
        path.cubicTo(113f, 145f, 101f, 152f, 84f, 152f)
        path.cubicTo(67f, 152f, 55f, 145f, 43f, 135f)
        path.cubicTo(31f, 125f, 16f, 111f, 16f, 84f)
        path.cubicTo(16f, 57f, 31f, 43f, 43f, 33f)
        path.cubicTo(55f, 23f, 67f, 16f, 84f, 16f)
        path.close()
    }

    private fun buildFolderBack(path: Path) {
        path.reset()
        path.moveTo(40f, 58f)
        path.lineTo(64f, 58f)
        path.cubicTo(67f, 58f, 69f, 60f, 71f, 63f)
        path.lineTo(76f, 70f)
        path.lineTo(126f, 70f)
        path.cubicTo(131.5f, 70f, 136f, 74.5f, 136f, 80f)
        path.lineTo(136f, 116f)
        path.cubicTo(136f, 121.5f, 131.5f, 126f, 126f, 126f)
        path.lineTo(42f, 126f)
        path.cubicTo(36.5f, 126f, 32f, 121.5f, 32f, 116f)
        path.lineTo(32f, 66f)
        path.cubicTo(32f, 61.5f, 35.5f, 58f, 40f, 58f)
        path.close()
    }

    private fun buildFolderFront(path: Path) {
        path.reset()
        path.moveTo(28f, 92f)
        path.cubicTo(27.5f, 86.5f, 31.5f, 82f, 37f, 82f)
        path.lineTo(131f, 82f)
        path.cubicTo(136.5f, 82f, 140.5f, 86.5f, 140f, 92f)
        path.lineTo(136f, 117f)
        path.cubicTo(135.5f, 122f, 131f, 126f, 126f, 126f)
        path.lineTo(42f, 126f)
        path.cubicTo(37f, 126f, 32.5f, 122f, 32f, 117f)
        path.close()
    }

    private fun buildCharacterBolt(path: Path) {
        path.reset()
        // Expressive rounded lightning-spark character torso + bolt crest
        path.moveTo(89f, 30f)
        path.cubicTo(92f, 27f, 97f, 30f, 95f, 35f)
        path.lineTo(90f, 45f)
        path.lineTo(99f, 45f)
        path.cubicTo(104f, 45f, 106f, 51f, 103f, 56f)
        path.lineTo(98f, 65f)
        path.cubicTo(100f, 72f, 99f, 81f, 97f, 88f)
        path.lineTo(71f, 88f)
        path.cubicTo(68f, 80f, 67f, 72f, 68f, 65f)
        path.lineTo(64f, 65f)
        path.cubicTo(59f, 65f, 57f, 59f, 61f, 55f)
        path.lineTo(89f, 30f)
        path.close()
    }
}
