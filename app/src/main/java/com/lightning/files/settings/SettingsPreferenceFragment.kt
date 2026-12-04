/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.settings

import android.os.Build
import android.os.Bundle
import androidx.annotation.XmlRes
import androidx.preference.Preference
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.theme.ThemeMode
import com.lightning.files.theme.custom.CustomThemeHelper
import com.lightning.files.theme.custom.ThemeColor
import com.lightning.files.theme.night.NightMode
import com.lightning.files.theme.night.NightModeHelper
import com.lightning.files.ui.PreferenceFragmentCompat
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args

class SettingsPreferenceFragment : PreferenceFragmentCompat() {
    private val args by args<Args>()
    private var localePreference: LocalePreference? = null

    val pageTitle: String?
        get() = args.title

    override fun onCreatePreferencesFix(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(args.xmlRes)
        if (args.xmlRes == R.xml.settings_root) {
            bindRootCategoryClicks()
        }

        localePreference = preferenceScreen.findPreference(getString(R.string.pref_key_locale))
        localePreference?.let { localePref ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                localePref.setApplicationLocalesPre33 = { locales ->
                    val activity = requireActivity() as SettingsActivity
                    activity.setApplicationLocalesPre33(locales)
                }
            }
        }
    }

    private fun bindRootCategoryClicks() {
        val mapping = listOf(
            "cat_appearance" to R.xml.settings_appearance,
            "cat_home" to R.xml.settings_home,
            "cat_storage_browsing" to R.xml.settings_storage_browsing,
            "cat_files_previews" to R.xml.settings_files_previews
        )
        for ((key, xmlRes) in mapping) {
            findPreference<Preference>(key)?.setOnPreferenceClickListener { pref ->
                (parentFragment as? Host)?.openCategory(xmlRes, pref.title?.toString().orEmpty())
                true
            }
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val viewLifecycleOwner = viewLifecycleOwner
        Settings.THEME_MODE.observe(viewLifecycleOwner, this::onThemeModeChanged)
        Settings.THEME_COLOR.observe(viewLifecycleOwner, this::onThemeColorChanged)
        Settings.NIGHT_MODE.observe(viewLifecycleOwner, this::onNightModeChanged)
        Settings.BLACK_NIGHT_MODE.observe(viewLifecycleOwner, this::onBlackNightModeChanged)
    }

    private fun onThemeModeChanged(themeMode: ThemeMode) {
        NightModeHelper.sync()
        CustomThemeHelper.sync()
    }

    private fun onThemeColorChanged(themeColor: ThemeColor) {
        CustomThemeHelper.sync()
    }

    private fun onNightModeChanged(nightMode: NightMode) {
        NightModeHelper.sync()
    }

    private fun onBlackNightModeChanged(blackNightMode: Boolean) {
        CustomThemeHelper.sync()
    }

    override fun onResume() {
        super.onResume()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            localePreference?.notifyChanged()
        }
    }

    @Parcelize
    class Args(
        @XmlRes val xmlRes: Int = R.xml.settings_root,
        val title: String? = null
    ) : ParcelableArgs

    interface Host {
        fun openCategory(@XmlRes xmlRes: Int, title: String)
    }
}
