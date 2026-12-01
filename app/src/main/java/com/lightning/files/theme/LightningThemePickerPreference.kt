/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.theme

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.TypedArray
import android.graphics.Color
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.StyleRes
import androidx.core.graphics.ColorUtils
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.card.MaterialCardView
import com.lightning.files.R
import com.lightning.files.compat.getColorCompat
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.performTickHaptic

class LightningThemePickerPreference : Preference {
    private var selectedMode: ThemeMode = ThemeMode.SYSTEM

    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, @AttrRes defStyleAttr: Int) : super(
        context, attrs, defStyleAttr
    )

    constructor(
        context: Context,
        attrs: AttributeSet?,
        @AttrRes defStyleAttr: Int,
        @StyleRes defStyleRes: Int
    ) : super(context, attrs, defStyleAttr, defStyleRes)

    init {
        layoutResource = R.layout.preference_lightning_theme_picker
        isSelectable = false
    }

    override fun onGetDefaultValue(a: TypedArray, index: Int): Any? = a.getString(index)

    override fun onSetInitialValue(defaultValue: Any?) {
        val raw = getPersistedString(defaultValue as String?)?.toIntOrNull() ?: 0
        selectedMode = ThemeMode.entries.getOrElse(raw) { ThemeMode.SYSTEM }
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        val context = holder.itemView.context
        val primaryColor = context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
        val onPrimaryColor = context.getColorByAttr(com.google.android.material.R.attr.colorOnPrimary)
        val onSurfaceVariantColor =
            context.getColorByAttr(com.google.android.material.R.attr.colorOnSurfaceVariant)

        val modeButtons = listOf(
            ThemeMode.SYSTEM to holder.findViewById(R.id.themeSystemButton) as TextView,
            ThemeMode.LIGHT to holder.findViewById(R.id.themeLightButton) as TextView,
            ThemeMode.DARK to holder.findViewById(R.id.themeDarkButton) as TextView,
            ThemeMode.AMOLED to holder.findViewById(R.id.themeAmoledButton) as TextView
        )

        for ((mode, button) in modeButtons) {
            val isSelected = mode == selectedMode
            button.backgroundTintList = ColorStateList.valueOf(
                if (isSelected) primaryColor else Color.TRANSPARENT
            )
            button.setTextColor(if (isSelected) onPrimaryColor else onSurfaceVariantColor)
            button.setOnClickListener {
                if (mode != selectedMode) {
                    it.performTickHaptic()
                    selectedMode = mode
                    persistString(mode.ordinal.toString())
                    notifyChanged()
                }
            }
        }

        bindPreviewCard(holder, context)
    }

    private fun bindPreviewCard(holder: PreferenceViewHolder, context: Context) {
        val systemDark = (context.resources.configuration.uiMode
            and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val effectiveMode = when (selectedMode) {
            ThemeMode.SYSTEM -> if (systemDark) ThemeMode.DARK else ThemeMode.LIGHT
            else -> selectedMode
        }

        val surfaceColor: Int
        val containerColor: Int
        val containerHighColor: Int
        val onSurfaceColor: Int
        val primaryColor: Int
        val primaryContainerColor: Int
        val onPrimaryContainerColor: Int
        val secondaryContainerColor: Int
        val onSecondaryContainerColor: Int
        val tertiaryContainerColor: Int
        val onTertiaryContainerColor: Int
        val outlineColor: Int

        when (effectiveMode) {
            ThemeMode.LIGHT -> {
                surfaceColor = context.getColorCompat(R.color.lightning_light_surface)
                containerColor = context.getColorCompat(R.color.lightning_light_surface_container)
                containerHighColor =
                    context.getColorCompat(R.color.lightning_light_surface_container_high)
                onSurfaceColor = context.getColorCompat(R.color.lightning_light_on_surface)
                primaryColor = context.getColorCompat(R.color.lightning_light_primary)
                primaryContainerColor =
                    context.getColorCompat(R.color.lightning_light_primary_container)
                onPrimaryContainerColor =
                    context.getColorCompat(R.color.lightning_light_on_primary_container)
                secondaryContainerColor =
                    context.getColorCompat(R.color.lightning_light_secondary_container)
                onSecondaryContainerColor =
                    context.getColorCompat(R.color.lightning_light_on_secondary_container)
                tertiaryContainerColor =
                    context.getColorCompat(R.color.lightning_light_tertiary_container)
                onTertiaryContainerColor =
                    context.getColorCompat(R.color.lightning_light_on_tertiary_container)
                outlineColor = context.getColorCompat(R.color.lightning_light_outline_variant)
            }
            ThemeMode.AMOLED -> {
                surfaceColor = context.getColorCompat(R.color.lightning_amoled_surface)
                containerColor = context.getColorCompat(R.color.lightning_amoled_surface_container)
                containerHighColor =
                    context.getColorCompat(R.color.lightning_amoled_surface_container_high)
                onSurfaceColor = context.getColorCompat(R.color.lightning_amoled_on_surface)
                primaryColor = context.getColorCompat(R.color.lightning_amoled_primary)
                primaryContainerColor =
                    context.getColorCompat(R.color.lightning_amoled_primary_container)
                onPrimaryContainerColor =
                    context.getColorCompat(R.color.lightning_amoled_on_primary_container)
                secondaryContainerColor =
                    context.getColorCompat(R.color.lightning_amoled_secondary_container)
                onSecondaryContainerColor =
                    context.getColorCompat(R.color.lightning_amoled_on_secondary_container)
                tertiaryContainerColor =
                    context.getColorCompat(R.color.lightning_amoled_tertiary_container)
                onTertiaryContainerColor =
                    context.getColorCompat(R.color.lightning_amoled_on_tertiary_container)
                outlineColor = context.getColorCompat(R.color.lightning_amoled_outline_variant)
            }
            else -> {
                surfaceColor = context.getColorCompat(R.color.lightning_dark_surface)
                containerColor = context.getColorCompat(R.color.lightning_dark_surface_container)
                containerHighColor =
                    context.getColorCompat(R.color.lightning_dark_surface_container_high)
                onSurfaceColor = context.getColorCompat(R.color.lightning_dark_on_surface)
                primaryColor = context.getColorCompat(R.color.lightning_dark_primary)
                primaryContainerColor =
                    context.getColorCompat(R.color.lightning_dark_primary_container)
                onPrimaryContainerColor =
                    context.getColorCompat(R.color.lightning_dark_on_primary_container)
                secondaryContainerColor =
                    context.getColorCompat(R.color.lightning_dark_secondary_container)
                onSecondaryContainerColor =
                    context.getColorCompat(R.color.lightning_dark_on_secondary_container)
                tertiaryContainerColor =
                    context.getColorCompat(R.color.lightning_dark_tertiary_container)
                onTertiaryContainerColor =
                    context.getColorCompat(R.color.lightning_dark_on_tertiary_container)
                outlineColor = context.getColorCompat(R.color.lightning_dark_outline_variant)
            }
        }

        val previewCard = holder.findViewById(R.id.previewCard) as MaterialCardView
        previewCard.setCardBackgroundColor(surfaceColor)
        previewCard.strokeColor = outlineColor
        previewCard.strokeWidth = context.dpToDimensionPixelSize(1)

        (holder.findViewById(R.id.previewAccentDot) as View).backgroundTintList =
            ColorStateList.valueOf(primaryColor)
        (holder.findViewById(R.id.previewTitleText) as TextView).setTextColor(onSurfaceColor)
        (holder.findViewById(R.id.previewModeBadge) as TextView).apply {
            setText(selectedMode.labelRes)
            setTextColor(onPrimaryContainerColor)
            backgroundTintList = ColorStateList.valueOf(primaryContainerColor)
        }
        (holder.findViewById(R.id.previewSearchPill) as View).backgroundTintList =
            ColorStateList.valueOf(containerHighColor)

        (holder.findViewById(R.id.previewTilePrimary) as View).backgroundTintList =
            ColorStateList.valueOf(containerColor)
        (holder.findViewById(R.id.previewTilePrimaryDot) as View).backgroundTintList =
            ColorStateList.valueOf(primaryColor)
        (holder.findViewById(R.id.previewTilePrimaryBar) as View).backgroundTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(primaryColor, 110))

        (holder.findViewById(R.id.previewTileSecondary) as View).backgroundTintList =
            ColorStateList.valueOf(secondaryContainerColor)
        (holder.findViewById(R.id.previewTileSecondaryDot) as View).backgroundTintList =
            ColorStateList.valueOf(onSecondaryContainerColor)
        (holder.findViewById(R.id.previewTileSecondaryBar) as View).backgroundTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(onSecondaryContainerColor, 110))

        (holder.findViewById(R.id.previewTileTertiary) as View).backgroundTintList =
            ColorStateList.valueOf(tertiaryContainerColor)
        (holder.findViewById(R.id.previewTileTertiaryDot) as View).backgroundTintList =
            ColorStateList.valueOf(onTertiaryContainerColor)
        (holder.findViewById(R.id.previewTileTertiaryBar) as View).backgroundTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(onTertiaryContainerColor, 110))
    }
}
