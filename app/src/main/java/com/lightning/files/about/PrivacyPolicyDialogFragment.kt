/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.about

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.databinding.PrivacyPolicyDialogBinding
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.show

class PrivacyPolicyDialogFragment : AppCompatDialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        MaterialAlertDialogBuilder(requireContext(), theme)
            .setView(PrivacyPolicyDialogBinding.inflate(requireContext().layoutInflater).root)
            .setPositiveButton(android.R.string.ok, null)
            .create()

    companion object {
        fun show(fragment: Fragment) {
            PrivacyPolicyDialogFragment().show(fragment)
        }
    }
}
