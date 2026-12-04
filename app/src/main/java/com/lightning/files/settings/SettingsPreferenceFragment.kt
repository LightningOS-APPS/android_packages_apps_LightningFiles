/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.settings

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.annotation.XmlRes
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.provider.common.PosixFileStore
import com.lightning.files.provider.common.getFileStore
import com.lightning.files.theme.ThemeMode
import com.lightning.files.theme.custom.CustomThemeHelper
import com.lightning.files.theme.custom.ThemeColor
import com.lightning.files.theme.night.NightMode
import com.lightning.files.theme.night.NightModeHelper
import com.lightning.files.ui.PreferenceFragmentCompat
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.showToast
import java8.nio.file.Paths

class SettingsPreferenceFragment : PreferenceFragmentCompat() {
    private val args by args<Args>()
    private var localePreference: LocalePreference? = null

    val pageTitle: String?
        get() = args.title

    override fun onCreatePreferencesFix(savedInstanceState: Bundle?, rootKey: String?) {
        val query = args.searchQuery?.trim().orEmpty()
        if (query.isNotEmpty()) {
            buildSearchResultsScreen(query)
        } else {
            addPreferencesFromResource(args.xmlRes)
            if (args.xmlRes == R.xml.settings_root) {
                bindRootCategoryClicks()
            }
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

        findPreference<SwitchPreferenceCompat>(getString(R.string.pref_key_mount_root_read_write))
            ?.setOnPreferenceChangeListener { _, newValue ->
                if (newValue == true) {
                    remountRootReadWrite()
                }
                true
            }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val highlightKey = args.highlightPreferenceKey ?: return
        val pref = findPreference<Preference>(highlightKey) ?: return
        scrollToPreference(pref)
        listView?.postDelayed({
            val adapter = listView?.adapter as? PreferenceGroupAdapter ?: return@postDelayed
            val position = adapter.getPreferenceAdapterPosition(pref)
            if (position < 0) return@postDelayed
            val holder = listView?.findViewHolderForAdapterPosition(position)
            val targetView = holder?.itemView ?: return@postDelayed
            val highlightColor = requireContext().getColorByAttr(
                com.google.android.material.R.attr.colorSecondaryContainer
            )
            ValueAnimator.ofObject(ArgbEvaluator(), Color.TRANSPARENT, highlightColor, Color.TRANSPARENT)
                .apply {
                    duration = 1600
                    repeatCount = 1
                    addUpdateListener { anim ->
                        targetView.setBackgroundColor(anim.animatedValue as Int)
                    }
                    start()
                }
        }, 250)
    }

    private fun remountRootReadWrite() {
        viewLifecycleOwner.lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    val fileStore = Paths.get("/").getFileStore() as? PosixFileStore
                    if (fileStore != null && fileStore.isReadOnly) {
                        fileStore.isReadOnly = false
                    }
                    null
                } catch (e: Exception) {
                    e
                }
            }
            if (error != null && isAdded) {
                showToast(getString(R.string.settings_mount_root_read_write_failed))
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

    @SuppressLint("RestrictedApi")
    private fun buildSearchResultsScreen(query: String) {
        val context = requireContext()
        val screen = preferenceManager.createPreferenceScreen(context)
        preferenceScreen = screen

        val categories = listOf(
            R.xml.settings_appearance to getString(R.string.settings_category_appearance),
            R.xml.settings_home to getString(R.string.settings_category_home),
            R.xml.settings_storage_browsing to getString(R.string.settings_category_storage_browsing),
            R.xml.settings_files_previews to getString(R.string.settings_category_files_previews)
        )

        var totalMatches = 0
        for ((xmlRes, categoryTitle) in categories) {
            val inflated = preferenceManager.inflateFromResource(context, xmlRes, null)
            val categoryMatches = mutableListOf<Pair<PreferenceGroup, Preference>>()
            collectMatchingPreferences(inflated, categoryTitle, query, categoryMatches)
            if (categoryMatches.isNotEmpty()) {
                val categoryHeader = PreferenceCategory(context).apply {
                    title = categoryTitle
                }
                screen.addPreference(categoryHeader)
                for ((parentGroup, pref) in categoryMatches) {
                    parentGroup.removePreference(pref)
                    categoryHeader.addPreference(pref)
                    totalMatches++
                }
            }
        }

        if (totalMatches == 0) {
            screen.addPreference(
                Preference(context).apply {
                    title = getString(R.string.settings_search_empty)
                    isSelectable = false
                }
            )
        }
    }

    private fun collectMatchingPreferences(
        group: PreferenceGroup,
        categoryTitle: String,
        query: String,
        out: MutableList<Pair<PreferenceGroup, Preference>>
    ) {
        for (i in 0 until group.preferenceCount) {
            val pref = group.getPreference(i)
            if (!pref.isVisible) {
                continue
            }
            if (pref is PreferenceGroup) {
                collectMatchingPreferences(pref, categoryTitle, query, out)
            } else {
                val titleMatch = pref.title?.toString()?.contains(query, ignoreCase = true) == true
                val summaryMatch =
                    pref.summary?.toString()?.contains(query, ignoreCase = true) == true
                val categoryMatch = categoryTitle.contains(query, ignoreCase = true)
                if (titleMatch || summaryMatch || categoryMatch) {
                    out += group to pref
                }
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
        val title: String? = null,
        val searchQuery: String? = null,
        val highlightPreferenceKey: String? = null
    ) : ParcelableArgs

    interface Host {
        fun openCategory(@XmlRes xmlRes: Int, title: String)
    }
}
