/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.filelist

import android.app.Dialog
import android.os.Bundle
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.databinding.BulkRenameDialogBinding
import com.lightning.files.databinding.BulkRenamePreviewItemBinding
import com.lightning.files.file.FileItem
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.putArgs
import com.lightning.files.util.show

class BulkRenameDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    private val listener: Listener
        get() = parentFragment as Listener

    private lateinit var binding: BulkRenameDialogBinding
    private lateinit var previewAdapter: PreviewAdapter
    private var latestResult: BulkRenameResult? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        binding = BulkRenameDialogBinding.inflate(context.layoutInflater)
        binding.subtitleText.text = resources.getQuantityString(
            R.plurals.bulk_rename_selected_count_format,
            args.files.size,
            args.files.size
        )

        if (savedInstanceState == null) {
            binding.templateEdit.setText("{name}_{n}")
            binding.startEdit.setText("1")
            binding.paddingEdit.setText("3")
        }

        val hasAnyFile = args.files.any { !it.attributes.isDirectory }
        binding.keepExtensionChip.isVisible = hasAnyFile

        previewAdapter = PreviewAdapter()
        binding.previewRecyclerView.layoutManager = LinearLayoutManager(context)
        binding.previewRecyclerView.adapter = previewAdapter

        binding.modeChipGroup.setOnCheckedStateChangeListener { group, _ ->
            group.performTickHaptic()
            updateModeUi()
            updatePreview()
        }
        binding.matchCaseChip.setOnCheckedChangeListener { button, _ ->
            button.performTickHaptic()
            updatePreview()
        }
        binding.keepExtensionChip.setOnCheckedChangeListener { button, _ ->
            button.performTickHaptic()
            updatePreview()
        }

        binding.findEdit.doAfterTextChanged { updatePreview() }
        binding.replaceEdit.doAfterTextChanged { updatePreview() }
        binding.templateEdit.doAfterTextChanged { updatePreview() }
        binding.startEdit.doAfterTextChanged { updatePreview() }
        binding.paddingEdit.doAfterTextChanged { updatePreview() }

        updateModeUi()

        val dialog = MaterialAlertDialogBuilder(context, theme)
            .setView(binding.root)
            .setPositiveButton(R.string.rename) { _, _ ->
                binding.root.performConfirmHaptic()
                applyRenames()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            updatePreview()
        }
        return dialog
    }

    private val currentMode: BulkRenameMode
        get() = when (binding.modeChipGroup.checkedChipId) {
            R.id.regexChip -> BulkRenameMode.REGEX
            R.id.numberingChip -> BulkRenameMode.NUMBERING
            else -> BulkRenameMode.FIND_REPLACE
        }

    private fun updateModeUi() {
        val mode = currentMode
        val isNumbering = mode == BulkRenameMode.NUMBERING
        binding.findReplaceContainer.isVisible = !isNumbering
        binding.numberingContainer.isVisible = isNumbering
        binding.matchCaseChip.isVisible = !isNumbering
        binding.findLayout.hint = getString(
            if (mode == BulkRenameMode.REGEX) {
                R.string.bulk_rename_regex_hint
            } else {
                R.string.bulk_rename_find_hint
            }
        )
    }

    private fun updatePreview() {
        val config = BulkRenameConfig(
            mode = currentMode,
            find = binding.findEdit.text?.toString().orEmpty(),
            replace = binding.replaceEdit.text?.toString().orEmpty(),
            matchCase = binding.matchCaseChip.isChecked,
            template = binding.templateEdit.text?.toString().orEmpty(),
            startNumber = binding.startEdit.text?.toString()?.toIntOrNull()?.coerceAtLeast(0) ?: 1,
            paddingDigits = binding.paddingEdit.text?.toString()?.toIntOrNull()?.coerceIn(1, 8) ?: 3,
            keepExtension = binding.keepExtensionChip.isChecked
        )
        val result = BulkRenameEngine.evaluate(
            args.files,
            config,
            args.existingUnselectedNames.toSet()
        )
        latestResult = result

        binding.findLayout.error = result.regexError

        val context = requireContext()
        val hasDuplicates = result.items.any { it.errorType == BulkRenameErrorType.DUPLICATE }
        val hasConflicts = result.items.any { it.errorType == BulkRenameErrorType.CONFLICT_EXISTING }
        val hasInvalid = result.items.any {
            it.errorType == BulkRenameErrorType.EMPTY ||
                it.errorType == BulkRenameErrorType.INVALID_CHARS
        }
        when {
            result.regexError != null -> {
                binding.previewSummaryText.text = getString(R.string.bulk_rename_error_regex)
                binding.previewSummaryText.setTextColor(
                    context.getColorByAttr(androidx.appcompat.R.attr.colorError)
                )
            }
            hasDuplicates -> {
                binding.previewSummaryText.text = getString(R.string.bulk_rename_error_duplicate)
                binding.previewSummaryText.setTextColor(
                    context.getColorByAttr(androidx.appcompat.R.attr.colorError)
                )
            }
            hasConflicts -> {
                binding.previewSummaryText.text = getString(R.string.bulk_rename_error_conflict)
                binding.previewSummaryText.setTextColor(
                    context.getColorByAttr(androidx.appcompat.R.attr.colorError)
                )
            }
            hasInvalid -> {
                binding.previewSummaryText.text = getString(R.string.bulk_rename_error_invalid)
                binding.previewSummaryText.setTextColor(
                    context.getColorByAttr(androidx.appcompat.R.attr.colorError)
                )
            }
            else -> {
                binding.previewSummaryText.text = getString(
                    R.string.bulk_rename_summary_format,
                    result.changedCount,
                    result.items.size
                )
                binding.previewSummaryText.setTextColor(
                    context.getColorByAttr(
                        if (result.changedCount > 0) {
                            androidx.appcompat.R.attr.colorPrimary
                        } else {
                            com.google.android.material.R.attr.colorOnSurfaceVariant
                        }
                    )
                )
            }
        }

        previewAdapter.submitList(result.items)
        (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
            result.changedCount > 0 && !result.hasErrors
    }

    private fun applyRenames() {
        val result = latestResult ?: return
        if (result.hasErrors || result.changedCount == 0) {
            return
        }
        val renames = result.items
            .filter { it.isChanged }
            .map { it.file.path to it.newName }
        listener.bulkRenameFiles(renames)
    }

    private class PreviewAdapter : RecyclerView.Adapter<PreviewAdapter.ViewHolder>() {
        private var items: List<BulkRenamePreviewItem> = emptyList()

        fun submitList(newItems: List<BulkRenamePreviewItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(
                BulkRenamePreviewItemBinding.inflate(parent.context.layoutInflater, parent, false)
            )

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val binding = holder.binding
            val context = binding.root.context
            binding.originalNameText.text = item.originalName
            binding.newNameText.text = if (!item.isValid) {
                when (item.errorType) {
                    BulkRenameErrorType.EMPTY ->
                        context.getString(R.string.bulk_rename_error_empty_name)
                    BulkRenameErrorType.INVALID_CHARS ->
                        context.getString(R.string.bulk_rename_error_invalid_chars, item.newName)
                    BulkRenameErrorType.DUPLICATE ->
                        context.getString(R.string.bulk_rename_error_duplicate_name, item.newName)
                    BulkRenameErrorType.CONFLICT_EXISTING ->
                        context.getString(R.string.bulk_rename_error_conflict_name, item.newName)
                    null -> item.newName
                }
            } else {
                "→ ${item.newName}"
            }
            val colorAttr = when {
                !item.isValid -> androidx.appcompat.R.attr.colorError
                item.isChanged -> androidx.appcompat.R.attr.colorPrimary
                else -> com.google.android.material.R.attr.colorOnSurfaceVariant
            }
            binding.newNameText.setTextColor(context.getColorByAttr(colorAttr))
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(val binding: BulkRenamePreviewItemBinding) :
            RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        fun show(
            files: Collection<FileItem>,
            existingUnselectedNames: Collection<String>,
            fragment: Fragment
        ) {
            BulkRenameDialogFragment()
                .putArgs(Args(files.toList(), existingUnselectedNames.toList()))
                .show(fragment)
        }
    }

    @Parcelize
    class Args(
        val files: List<FileItem>,
        val existingUnselectedNames: List<String>
    ) : ParcelableArgs

    interface Listener {
        fun bulkRenameFiles(renames: List<Pair<Path, String>>)
    }
}
