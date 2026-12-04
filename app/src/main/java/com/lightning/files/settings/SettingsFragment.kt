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
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentTransaction
import androidx.fragment.app.commit
import com.lightning.files.R
import com.lightning.files.databinding.SettingsFragmentBinding
import com.lightning.files.util.putArgs

class SettingsFragment : Fragment(), SettingsPreferenceFragment.Host {
    private lateinit var binding: SettingsFragmentBinding

    private val backPressedCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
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
        }

        childFragmentManager.addOnBackStackChangedListener {
            updateToolbarTitle()
        }
        updateToolbarTitle()

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            backPressedCallback
        )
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

    private fun updateToolbarTitle() {
        val current = childFragmentManager.findFragmentById(R.id.preferenceContainer)
            as? SettingsPreferenceFragment
        binding.toolbar.title = current?.pageTitle ?: getString(R.string.settings_title)
    }
}
