/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package com.lightning.files.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.annotation.XmlRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentTransaction
import androidx.fragment.app.commit
import com.lightning.files.R
import com.lightning.files.databinding.SettingsFragmentBinding
import com.lightning.files.util.getArgsOrNull
import com.lightning.files.util.putArgs

class SettingsFragment : Fragment(), SettingsPreferenceFragment.Host {
    private lateinit var binding: SettingsFragmentBinding

    private var currentSearchQuery: String = ""

    private val backPressedCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (currentSearchQuery.isNotBlank()) {
                binding.searchView.setQuery("", false)
                binding.searchView.clearFocus()
                applySearchQuery("")
                return
            }
            if (childFragmentManager.backStackEntryCount > 0) {
                childFragmentManager.popBackStack()
                return
            }
            isEnabled = false
            requireActivity().onBackPressedDispatcher.onBackPressed()
            isEnabled = true
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        SettingsFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val activity = requireActivity() as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        if (savedInstanceState == null) {
            val rootFragment = SettingsPreferenceFragment().putArgs(
                SettingsPreferenceFragment.Args(
                    xmlRes = R.xml.settings_root,
                    title = getString(R.string.settings_title)
                )
            )
            childFragmentManager.commit {
                add(R.id.preferenceContainer, rootFragment)
            }
            val activityArgs = activity.intent.extras?.getArgsOrNull<SettingsActivity.Args>()
            val categoryXmlRes = activityArgs?.openCategoryXmlRes ?: 0
            if (categoryXmlRes != 0) {
                val categoryTitle = activityArgs?.openCategoryTitle.orEmpty()
                val categoryFragment = SettingsPreferenceFragment().putArgs(
                    SettingsPreferenceFragment.Args(
                        xmlRes = categoryXmlRes,
                        title = categoryTitle,
                        highlightPreferenceKey = activityArgs?.highlightPreferenceKey
                    )
                )
                childFragmentManager.commit {
                    replace(R.id.preferenceContainer, categoryFragment)
                    addToBackStack(categoryTitle)
                }
            }
        } else {
            currentSearchQuery = savedInstanceState.getString(STATE_SEARCH_QUERY, "")
        }

        childFragmentManager.addOnBackStackChangedListener {
            updateToolbarTitle()
        }
        updateToolbarTitle()

        binding.searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                applySearchQuery(query.orEmpty())
                binding.searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                applySearchQuery(newText.orEmpty())
                return true
            }
        })

        if (currentSearchQuery.isNotBlank()) {
            binding.searchView.setQuery(currentSearchQuery, false)
            applySearchQuery(currentSearchQuery)
        }

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            backPressedCallback
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SEARCH_QUERY, currentSearchQuery)
    }

    override fun openCategory(@XmlRes xmlRes: Int, title: String) {
        val fragment = SettingsPreferenceFragment().putArgs(
            SettingsPreferenceFragment.Args(xmlRes = xmlRes, title = title)
        )
        childFragmentManager.commit {
            setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
            replace(R.id.preferenceContainer, fragment)
            addToBackStack(title)
        }
    }

    private fun applySearchQuery(rawQuery: String) {
        val query = rawQuery.trim()
        currentSearchQuery = query
        if (query.isEmpty()) {
            binding.searchContainer.isVisible = false
            binding.preferenceContainer.isVisible = true
            childFragmentManager.findFragmentById(R.id.searchContainer)?.let { existing ->
                childFragmentManager.commit { remove(existing) }
            }
        } else {
            binding.searchContainer.isVisible = true
            binding.preferenceContainer.isVisible = false
            val searchFragment = SettingsPreferenceFragment().putArgs(
                SettingsPreferenceFragment.Args(searchQuery = query)
            )
            childFragmentManager.commit {
                replace(R.id.searchContainer, searchFragment)
            }
        }
    }

    private fun updateToolbarTitle() {
        val current = childFragmentManager.findFragmentById(R.id.preferenceContainer)
            as? SettingsPreferenceFragment
        binding.toolbar.title = current?.pageTitle ?: getString(R.string.settings_title)
    }

    companion object {
        private const val STATE_SEARCH_QUERY = "search_query"
    }
}
