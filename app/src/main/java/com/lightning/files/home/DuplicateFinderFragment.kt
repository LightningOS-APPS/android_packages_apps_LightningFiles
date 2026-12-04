/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import com.lightning.files.databinding.DuplicateFinderFragmentBinding
import com.lightning.files.databinding.DuplicateFinderGroupHeaderBinding
import com.lightning.files.databinding.DuplicateFinderItemBinding
import com.lightning.files.file.asFileSize
import com.lightning.files.recyclebin.RecycleBinManager
import com.lightning.files.util.Failure
import com.lightning.files.util.Loading
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.showToast
import java8.nio.file.Paths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

class DuplicateFinderFragment : Fragment() {
    private lateinit var binding: DuplicateFinderFragmentBinding
    private lateinit var liveData: DuplicateFinderLiveData
    private lateinit var adapter: DuplicateAdapter

    private val selectedFiles = linkedSetOf<File>()
    private var currentGroups: List<DuplicateGroup> = emptyList()
    private val deleteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = DuplicateFinderFragmentBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val activity = requireActivity() as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        adapter = DuplicateAdapter(
            isSelected = { it in selectedFiles },
            onToggle = { file ->
                if (file in selectedFiles) {
                    selectedFiles.remove(file)
                } else {
                    selectedFiles.add(file)
                }
                updateDeleteFab()
                adapter.notifyDataSetChanged()
            }
        )
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter

        binding.keepNewestButton.setOnClickListener {
            it.performTickHaptic()
            selectedFiles.clear()
            for (group in currentGroups) {
                // Group files are sorted newest first; select all older copies
                group.files.drop(1).forEach { file -> selectedFiles.add(file) }
            }
            updateDeleteFab()
            adapter.notifyDataSetChanged()
        }

        binding.keepOldestButton.setOnClickListener {
            it.performTickHaptic()
            selectedFiles.clear()
            for (group in currentGroups) {
                // Group files are sorted newest first; keep the last (oldest) copy
                group.files.dropLast(1).forEach { file -> selectedFiles.add(file) }
            }
            updateDeleteFab()
            adapter.notifyDataSetChanged()
        }

        binding.clearSelectionButton.setOnClickListener {
            it.performTickHaptic()
            selectedFiles.clear()
            updateDeleteFab()
            adapter.notifyDataSetChanged()
        }

        binding.rescanButton.setOnClickListener {
            it.performTickHaptic()
            selectedFiles.clear()
            updateDeleteFab()
            liveData.scan()
        }

        binding.deleteFab.setOnClickListener {
            it.performConfirmHaptic()
            confirmDeleteSelected()
        }

        liveData = DuplicateFinderLiveData()
        liveData.observe(viewLifecycleOwner) { onResultChanged(it) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        if (this::liveData.isInitialized) {
            liveData.cancel()
        }
    }

    private fun onResultChanged(stateful: Stateful<DuplicateScanResult>) {
        when (stateful) {
            is Loading -> {
                binding.loadingContainer.isVisible = true
                binding.emptyContainer.isVisible = false
                binding.summaryCard.isVisible = false
                binding.recyclerView.isVisible = false
            }
            is Failure -> {
                binding.loadingContainer.isVisible = false
                showToast(stateful.throwable.toString())
            }
            is Success -> {
                binding.loadingContainer.isVisible = false
                val result = stateful.value
                currentGroups = result.groups
                selectedFiles.retainAll(currentGroups.flatMap { it.files }.toSet())

                val hasDuplicates = result.groups.isNotEmpty()
                binding.summaryCard.isVisible = hasDuplicates
                binding.recyclerView.isVisible = hasDuplicates
                binding.emptyContainer.isVisible = !hasDuplicates

                if (hasDuplicates) {
                    val reclaimableText = result.totalReclaimableBytes
                        .asFileSize().formatHumanReadable(requireContext())
                    binding.summaryText.text = getString(
                        R.string.duplicate_finder_summary_format,
                        result.groups.size,
                        reclaimableText
                    )
                    val rows = buildList {
                        for (group in result.groups) {
                            add(DuplicateRow.Header(group))
                            for (file in group.files) {
                                add(DuplicateRow.Item(file))
                            }
                        }
                    }
                    adapter.submitList(rows)
                } else {
                    adapter.submitList(emptyList())
                }
                updateDeleteFab()
            }
        }
    }

    private fun updateDeleteFab() {
        val count = selectedFiles.size
        binding.deleteFab.isVisible = count > 0
        if (count > 0) {
            val totalBytes = selectedFiles.sumOf { it.length() }
            val sizeText = totalBytes.asFileSize().formatHumanReadable(requireContext())
            binding.deleteFab.text = getString(
                R.string.duplicate_finder_delete_button_format,
                count,
                sizeText
            )
        }
    }

    private fun confirmDeleteSelected() {
        if (selectedFiles.isEmpty()) return
        val count = selectedFiles.size
        val sizeText = selectedFiles.sumOf { it.length() }
            .asFileSize().formatHumanReadable(requireContext())
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.duplicate_finder_delete_confirm_title)
            .setMessage(
                getString(R.string.duplicate_finder_delete_confirm_message_format, count, sizeText)
            )
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val toDelete = selectedFiles.toList()
                selectedFiles.clear()
                updateDeleteFab()
                binding.loadingContainer.isVisible = true
                binding.summaryCard.isVisible = false
                binding.recyclerView.isVisible = false
                binding.emptyContainer.isVisible = false
                deleteScope.launch {
                    for (file in toDelete) {
                        val path = Paths.get(file.absolutePath)
                        if (RecycleBinManager.canTrash(path)) {
                            val trashed = runCatching {
                                RecycleBinManager.moveToRecycleBin(path)
                            }.isSuccess
                            if (!trashed) {
                                file.delete()
                            }
                        } else {
                            file.delete()
                        }
                    }
                    withContext(Dispatchers.Main) {
                        if (isAdded && this@DuplicateFinderFragment::liveData.isInitialized) {
                            liveData.scan()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private sealed class DuplicateRow {
        data class Header(val group: DuplicateGroup) : DuplicateRow()
        data class Item(val file: File) : DuplicateRow()
    }

    private class DuplicateAdapter(
        private val isSelected: (File) -> Boolean,
        private val onToggle: (File) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val rows = mutableListOf<DuplicateRow>()
        private val rootPath = Environment.getExternalStorageDirectory().absolutePath
        private val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)

        fun submitList(newRows: List<DuplicateRow>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is DuplicateRow.Header -> TYPE_HEADER
            is DuplicateRow.Item -> TYPE_ITEM
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_HEADER -> HeaderViewHolder(
                    DuplicateFinderGroupHeaderBinding.inflate(
                        parent.context.layoutInflater, parent, false
                    )
                )
                else -> ItemViewHolder(
                    DuplicateFinderItemBinding.inflate(
                        parent.context.layoutInflater, parent, false
                    )
                )
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is DuplicateRow.Header -> {
                    val context = holder.itemView.context
                    val eachSize = row.group.fileSize.asFileSize().formatHumanReadable(context)
                    val reclaimable =
                        row.group.reclaimableBytes.asFileSize().formatHumanReadable(context)
                    (holder as HeaderViewHolder).binding.groupTitleText.text = context.getString(
                        R.string.duplicate_finder_group_header_format,
                        row.group.files.size,
                        eachSize,
                        reclaimable
                    )
                }
                is DuplicateRow.Item -> {
                    val binding = (holder as ItemViewHolder).binding
                    val file = row.file
                    binding.nameText.text = file.name
                    val parent = file.parent?.removePrefix(rootPath)?.trimStart('/') ?: ""
                    val date = dateFormat.format(Date(file.lastModified()))
                    binding.pathText.text = if (parent.isNotEmpty()) "$parent · $date" else date
                    binding.checkBox.isChecked = isSelected(file)
                    binding.cardView.setOnClickListener {
                        it.performTickHaptic()
                        onToggle(file)
                    }
                }
            }
        }

        override fun getItemCount(): Int = rows.size

        private class HeaderViewHolder(val binding: DuplicateFinderGroupHeaderBinding) :
            RecyclerView.ViewHolder(binding.root)

        private class ItemViewHolder(val binding: DuplicateFinderItemBinding) :
            RecyclerView.ViewHolder(binding.root)

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_ITEM = 1
        }
    }
}
