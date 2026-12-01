/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package me.zhanghai.android.files.theme

import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import me.zhanghai.android.files.R

enum class ThemeMode(
    val nightMode: Int,
    @StringRes val labelRes: Int
) {
    SYSTEM(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, R.string.theme_mode_system),
    LIGHT(AppCompatDelegate.MODE_NIGHT_NO, R.string.theme_mode_light),
    DARK(AppCompatDelegate.MODE_NIGHT_YES, R.string.theme_mode_dark),
    AMOLED(AppCompatDelegate.MODE_NIGHT_YES, R.string.theme_mode_amoled)
}
