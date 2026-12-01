/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.ViewOutlineProvider
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.TwoStatePreference
import androidx.recyclerview.widget.RecyclerView
import com.takisoft.preferencex.PreferenceFragmentCompat as TakisoftPreferenceFragmentCompat
import com.lightning.files.R
import com.lightning.files.theme.LightningThemePickerPreference
import com.lightning.files.util.dpToDimension
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.getDimensionByAttr
import com.lightning.files.util.performToggleHaptic

abstract class PreferenceFragmentCompat : TakisoftPreferenceFragmentCompat() {
    // @see https://github.com/Gericop/Android-Support-Preference-V7-Fix/issues/201
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        if (preferenceScreen == null) {
            val preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
            setPreferenceScreen(preferenceScreen)
        }

        super.onViewCreated(view, savedInstanceState)

        listView?.apply {
            setDivider(null)
            setDividerHeight(0)
            clipToPadding = false
            val bottomPadding = context.dpToDimensionPixelSize(16)
            setPaddingRelative(paddingStart, paddingTop, paddingEnd, paddingBottom + bottomPadding)
            addItemDecoration(LightningPreferenceCardDecoration(context) { preferenceScreen })
        }
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        if (preference is TwoStatePreference) {
            listView?.performToggleHaptic(preference.isChecked)
        }
        return super.onPreferenceTreeClick(preference)
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (parentFragmentManager.findFragmentByTag(DIALOG_FRAGMENT_TAG) == null
            && preference is ListPreference) {
            displayPreferenceDialog(MaterialListPreferenceDialogFragmentCompat(), preference.key)
        } else {
            super.onDisplayPreferenceDialog(preference)
        }
    }

    private class LightningPreferenceCardDecoration(
        context: Context,
        private val preferenceScreenProvider: () -> PreferenceGroup?
    ) : RecyclerView.ItemDecoration() {
        private val horizontalMargin = context.dpToDimensionPixelSize(12)
        private val groupBottomMargin = context.dpToDimensionPixelSize(8)
        private val cornerRadius = context.dpToDimension(20)
        private val dividerInset = context.dpToDimension(16)
        private val strokeWidth = context.getDimensionByAttr(R.attr.cardStrokeWidth)
        private val strokeColor = context.getColorByAttr(R.attr.colorCardStroke)

        private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainer)
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = this@LightningPreferenceCardDecoration.strokeWidth
            color = strokeColor
        }
        private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = context.getColorByAttr(com.google.android.material.R.attr.colorOutlineVariant)
            alpha = 90
        }
        private val dividerHeight = context.dpToDimension(1).coerceAtLeast(1f)
        private val rectF = RectF()
        private val clipPath = Path()

        private fun flattenVisiblePreferences(): List<Preference> {
            val screen = preferenceScreenProvider() ?: return emptyList()
            val list = mutableListOf<Preference>()
            fun collect(group: PreferenceGroup) {
                for (i in 0 until group.preferenceCount) {
                    val pref = group.getPreference(i)
                    if (!pref.isVisible) continue
                    list.add(pref)
                    if (pref is PreferenceGroup && pref !is PreferenceCategory) {
                        collect(pref)
                    } else if (pref is PreferenceCategory) {
                        for (j in 0 until pref.preferenceCount) {
                            val child = pref.getPreference(j)
                            if (child.isVisible) {
                                list.add(child)
                            }
                        }
                    }
                }
            }
            collect(screen)
            return list
        }

        private fun isCardItem(preference: Preference?): Boolean =
            preference != null &&
                preference !is PreferenceCategory &&
                preference !is LightningThemePickerPreference

        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State
        ) {
            val pos = parent.getChildAdapterPosition(view)
            if (pos == RecyclerView.NO_POSITION) return
            val items = flattenVisiblePreferences()
            val pref = items.getOrNull(pos) ?: return
            if (!isCardItem(pref)) return
            val nextPref = items.getOrNull(pos + 1)
            val isLastInCard = !isCardItem(nextPref)
            outRect.set(
                horizontalMargin,
                0,
                horizontalMargin,
                if (isLastInCard) groupBottomMargin else 0
            )
        }

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            val childCount = parent.childCount
            if (childCount == 0) return
            val items = flattenVisiblePreferences()
            val cardLeft = horizontalMargin.toFloat()
            val cardRight = (parent.width - horizontalMargin).toFloat()
            if (cardRight <= cardLeft) return

            var i = 0
            while (i < childCount) {
                val child = parent.getChildAt(i)
                val pos = parent.getChildAdapterPosition(child)
                val pref = if (pos != RecyclerView.NO_POSITION) items.getOrNull(pos) else null
                if (!isCardItem(pref)) {
                    i++
                    continue
                }
                val startIndex = i
                var endIndex = i
                while (endIndex + 1 < childCount) {
                    val nextChild = parent.getChildAt(endIndex + 1)
                    val nextPos = parent.getChildAdapterPosition(nextChild)
                    val nextPref = if (nextPos != RecyclerView.NO_POSITION) {
                        items.getOrNull(nextPos)
                    } else {
                        null
                    }
                    if (!isCardItem(nextPref)) break
                    endIndex++
                }

                val firstChild = parent.getChildAt(startIndex)
                val lastChild = parent.getChildAt(endIndex)
                val firstPos = parent.getChildAdapterPosition(firstChild)
                val lastPos = parent.getChildAdapterPosition(lastChild)
                val isFirstInGroup = firstPos == 0 || !isCardItem(items.getOrNull(firstPos - 1))
                val isLastInGroup = !isCardItem(items.getOrNull(lastPos + 1))

                val top = firstChild.top.toFloat() + firstChild.translationY
                val bottom = lastChild.bottom.toFloat() + lastChild.translationY
                rectF.set(cardLeft, top, cardRight, bottom)

                val topRadius = if (isFirstInGroup) cornerRadius else 0f
                val bottomRadius = if (isLastInGroup) cornerRadius else 0f
                val radii = floatArrayOf(
                    topRadius, topRadius,
                    topRadius, topRadius,
                    bottomRadius, bottomRadius,
                    bottomRadius, bottomRadius
                )
                clipPath.reset()
                clipPath.addRoundRect(rectF, radii, Path.Direction.CW)
                c.drawPath(clipPath, cardPaint)

                // Draw inset hairline dividers between items inside the same card
                for (j in startIndex until endIndex) {
                    val itemView = parent.getChildAt(j)
                    val dividerTop = itemView.bottom.toFloat() + itemView.translationY - dividerHeight / 2f
                    c.drawRect(
                        cardLeft + dividerInset,
                        dividerTop,
                        cardRight - dividerInset,
                        dividerTop + dividerHeight,
                        dividerPaint
                    )
                }

                if (strokeWidth > 0f) {
                    val halfStroke = strokeWidth / 2f
                    rectF.inset(halfStroke, halfStroke)
                    clipPath.reset()
                    clipPath.addRoundRect(rectF, radii, Path.Direction.CW)
                    c.drawPath(clipPath, strokePaint)
                }

                // Clip card items' ripple to the card corners
                for (j in startIndex..endIndex) {
                    val itemView = parent.getChildAt(j)
                    val itemPos = parent.getChildAdapterPosition(itemView)
                    val itemIsFirst = itemPos == 0 || !isCardItem(items.getOrNull(itemPos - 1))
                    val itemIsLast = !isCardItem(items.getOrNull(itemPos + 1))
                    applyRoundedOutline(itemView, itemIsFirst, itemIsLast)
                }

                i = endIndex + 1
            }
        }

        private fun applyRoundedOutline(view: View, isFirst: Boolean, isLast: Boolean) {
            if (!isFirst && !isLast) {
                if (view.clipToOutline) {
                    view.clipToOutline = false
                    view.outlineProvider = ViewOutlineProvider.BACKGROUND
                }
                return
            }
            view.clipToOutline = true
            view.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    val r = cornerRadius.toInt()
                    val topOffset = if (isFirst) 0 else -r
                    val bottomOffset = if (isLast) v.height else v.height + r
                    outline.setRoundRect(0, topOffset, v.width, bottomOffset, cornerRadius)
                }
            }
        }
    }

    companion object {
        // @see PreferenceFragmentCompat.DIALOG_FRAGMENT_TAG
        private const val DIALOG_FRAGMENT_TAG = "androidx.preference.PreferenceFragment.DIALOG"
    }
}
