/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.about

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.lightning.files.databinding.AboutFragmentBinding
import com.lightning.files.ui.LicensesDialogFragment
import com.lightning.files.util.createViewIntent
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.startActivitySafe

class AboutFragment : Fragment() {
    private lateinit var binding: AboutFragmentBinding

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        AboutFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val activity = requireActivity() as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        binding.gitHubLayout.setOnClickListener {
            it.performConfirmHaptic()
            startActivitySafe(GITHUB_URI.createViewIntent())
        }
        binding.soraEditorLayout.setOnClickListener {
            it.performConfirmHaptic()
            startActivitySafe(SORA_EDITOR_URI.createViewIntent())
        }
        binding.licensesLayout.setOnClickListener {
            it.performConfirmHaptic()
            LicensesDialogFragment.show(this)
        }
        binding.privacyPolicyLayout.setOnClickListener {
            it.performConfirmHaptic()
            PrivacyPolicyDialogFragment.show(this)
        }
    }

    companion object {
        private val GITHUB_URI = Uri.parse("https://github.com/zhanghai/MaterialFiles")
        private val SORA_EDITOR_URI = Uri.parse("https://github.com/Rosemoe/sora-editor")
    }
}
