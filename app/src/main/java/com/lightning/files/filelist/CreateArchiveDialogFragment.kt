/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.filelist

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.RadioGroup
import androidx.annotation.StringRes
import androidx.core.view.isGone
import androidx.fragment.app.Fragment
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.databinding.CreateArchiveDialogBinding
import com.lightning.files.databinding.NameDialogNameIncludeBinding
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.putArgs
import com.lightning.files.util.setTextWithSelection
import com.lightning.files.util.show
import com.lightning.files.util.takeIfNotEmpty
import me.zhanghai.android.libarchive.Archive

class CreateArchiveDialogFragment : FileNameDialogFragment() {
    private val args by args<Args>()

    override val binding: Binding
        get() = super.binding as Binding

    override val listener: Listener
        get() = super.listener as Listener

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)

        if (savedInstanceState == null) {
            val files = args.files
            var name: String? = null
            if (files.size == 1) {
                name = files.single().path.fileName.toString()
            } else {
                val parent = files.mapTo(mutableSetOf()) { it.path.parent }.singleOrNull()
                if (parent != null && parent.nameCount > 0) {
                    name = parent.fileName.toString()
                }
            }
            name?.let { binding.nameEdit.setTextWithSelection(it) }
        }
        binding.typeGroup.setOnCheckedChangeListener { _, _ -> updatePasswordLayoutVisibility() }
        updatePasswordLayoutVisibility()

        val levelLabels = COMPRESSION_LEVEL_RES_IDS.map { getString(it) }
        val levelAdapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_list_item_1,
            levelLabels
        )
        binding.compressionLevelAutoComplete.setAdapter(levelAdapter)
        selectedCompressionLevelIndex = savedInstanceState?.getInt(
            STATE_COMPRESSION_LEVEL_INDEX, DEFAULT_COMPRESSION_LEVEL_INDEX
        ) ?: DEFAULT_COMPRESSION_LEVEL_INDEX
        binding.compressionLevelAutoComplete.setText(
            levelLabels[selectedCompressionLevelIndex], false
        )
        binding.compressionLevelAutoComplete.setOnItemClickListener { _, _, position, _ ->
            selectedCompressionLevelIndex = position
        }
        return dialog
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_COMPRESSION_LEVEL_INDEX, selectedCompressionLevelIndex)
    }

    private var selectedCompressionLevelIndex: Int = DEFAULT_COMPRESSION_LEVEL_INDEX

    @StringRes
    override val titleRes: Int = R.string.file_create_archive_title

    override fun onInflateBinding(inflater: LayoutInflater): NameDialogFragment.Binding =
        Binding.inflate(inflater)

    override val name: String
        get() {
            val extension = when (val checkedId = binding.typeGroup.checkedRadioButtonId) {
                R.id.zipRadio -> "zip"
                R.id.tarXzRadio -> "tar.xz"
                R.id.sevenZRadio -> "7z"
                else -> throw AssertionError(checkedId)
            }
            return "${super.name}.$extension"
        }

    private val isPasswordSupported: Boolean
        get() = when (val checkedId = binding.typeGroup.checkedRadioButtonId) {
            R.id.zipRadio, R.id.sevenZRadio -> true
            R.id.tarXzRadio -> false
            else -> throw AssertionError(checkedId)
        }

    private fun updatePasswordLayoutVisibility() {
        binding.passwordLayout.isGone = !isPasswordSupported
    }

    override fun onOk(name: String) {
        val (format, filter) = when (val checkedId = binding.typeGroup.checkedRadioButtonId) {
            R.id.zipRadio -> Archive.FORMAT_ZIP to Archive.FILTER_NONE
            R.id.tarXzRadio -> Archive.FORMAT_TAR to Archive.FILTER_XZ
            R.id.sevenZRadio -> Archive.FORMAT_7ZIP to Archive.FILTER_NONE
            else -> throw AssertionError(checkedId)
        }
        val password = if (isPasswordSupported) {
            binding.passwordEdit.text!!.toString().takeIfNotEmpty()
        } else {
            null
        }
        val levelLabels = COMPRESSION_LEVEL_RES_IDS.map { getString(it) }
        val textIndex = levelLabels.indexOf(
            binding.compressionLevelAutoComplete.text?.toString()
        )
        val resolvedIndex = if (textIndex >= 0) textIndex else selectedCompressionLevelIndex
        val compressionLevel = COMPRESSION_LEVEL_VALUES.getOrElse(resolvedIndex) {
            COMPRESSION_LEVEL_VALUES[DEFAULT_COMPRESSION_LEVEL_INDEX]
        }
        listener.archive(args.files, name, format, filter, password, compressionLevel)
    }

    companion object {
        private const val STATE_COMPRESSION_LEVEL_INDEX = "compression_level_index"
        private const val DEFAULT_COMPRESSION_LEVEL_INDEX = 2
        private val COMPRESSION_LEVEL_RES_IDS = intArrayOf(
            R.string.file_create_archive_compression_store,
            R.string.file_create_archive_compression_fast,
            R.string.file_create_archive_compression_normal,
            R.string.file_create_archive_compression_maximum,
            R.string.file_create_archive_compression_ultra
        )
        private val COMPRESSION_LEVEL_VALUES = intArrayOf(0, 1, 5, 7, 9)

        fun show(files: FileItemSet, fragment: Fragment) {
            CreateArchiveDialogFragment().putArgs(Args(files)).show(fragment)
        }
    }

    @Parcelize
    class Args(val files: FileItemSet) : ParcelableArgs

    protected class Binding private constructor(
        root: View,
        nameLayout: TextInputLayout,
        nameEdit: EditText,
        val typeGroup: RadioGroup,
        val compressionLevelAutoComplete: MaterialAutoCompleteTextView,
        val passwordLayout: TextInputLayout,
        val passwordEdit: TextInputEditText
    ) : NameDialogFragment.Binding(root, nameLayout, nameEdit) {
        companion object {
            fun inflate(inflater: LayoutInflater): Binding {
                val binding = CreateArchiveDialogBinding.inflate(inflater)
                val bindingRoot = binding.root
                val nameBinding = NameDialogNameIncludeBinding.bind(bindingRoot)
                return Binding(
                    bindingRoot, nameBinding.nameLayout, nameBinding.nameEdit, binding.typeGroup,
                    binding.compressionLevelAutoComplete, binding.passwordLayout,
                    binding.passwordEdit
                )
            }
        }
    }

    interface Listener : FileNameDialogFragment.Listener {
        fun archive(
            files: FileItemSet,
            name: String,
            format: Int,
            filter: Int,
            password: String?,
            compressionLevel: Int
        )
    }
}
