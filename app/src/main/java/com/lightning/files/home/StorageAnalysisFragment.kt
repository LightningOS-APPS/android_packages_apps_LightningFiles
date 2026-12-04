/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import coil.dispose
import coil.load
import com.lightning.files.R
import com.lightning.files.databinding.HomeRecentItemBinding
import com.lightning.files.databinding.StorageAnalysisCategoryItemBinding
import com.lightning.files.databinding.StorageAnalysisFragmentBinding
import com.lightning.files.file.FileItem
import com.lightning.files.file.asFileSize
import com.lightning.files.file.fileProviderUri
import com.lightning.files.file.fileSize
import com.lightning.files.file.iconRes
import com.lightning.files.filejob.FileJobService
import com.lightning.files.filelist.ConfirmDeleteFilesDialogFragment
import com.lightning.files.filelist.EditFileActivity
import com.lightning.files.filelist.FileListActivity
import com.lightning.files.filelist.OpenFileAsDialogActivity
import com.lightning.files.filelist.OpenFileAsDialogFragment
import com.lightning.files.filelist.FileItemSet
import com.lightning.files.filelist.fileItemSetOf
import com.lightning.files.filelist.name
import com.lightning.files.filelist.supportsThumbnail
import com.lightning.files.util.Loading
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import com.lightning.files.util.createIntent
import com.lightning.files.util.createSendStreamIntent
import com.lightning.files.util.createViewIntent
import com.lightning.files.util.extraPath
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.putArgs
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe
import com.lightning.files.util.withChooser

class StorageAnalysisFragment : Fragment(), ConfirmDeleteFilesDialogFragment.Listener {
    private lateinit var binding: StorageAnalysisFragmentBinding
    private lateinit var analysisLiveData: StorageAnalysisLiveData
    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var fileAdapter: LargestFilesAdapter

    private var currentData: StorageAnalysisData? = null
    private var selectedCategory: FormatCategory? = null
    private var categoryRequestToken: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        StorageAnalysisFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val activity = requireActivity() as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        categoryAdapter = CategoryAdapter { stat ->
            if (!stat.category.isFilterable) return@CategoryAdapter
            selectedCategory = if (selectedCategory == stat.category) null else stat.category
            updateFilesList()
        }
        binding.categoriesRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.categoriesRecyclerView.adapter = categoryAdapter

        fileAdapter = LargestFilesAdapter(
            onClick = { file -> openFile(file) },
            onOpenWith = { file -> openFileWith(file) },
            onCopy = { file ->
                com.lightning.files.filelist.FileListViewModel.addToPasteState(
                    true, fileItemSetOf(file)
                )
                showToast(R.string.category_browser_copied_hint)
            },
            onCut = { file ->
                com.lightning.files.filelist.FileListViewModel.addToPasteState(
                    false, fileItemSetOf(file)
                )
                showToast(R.string.category_browser_cut_hint)
            },
            onShowInFolder = { file ->
                file.path.parent?.let { parent ->
                    startActivitySafe(FileListActivity.createViewIntent(parent))
                }
            },
            onShare = { file ->
                val intent = file.path.fileProviderUri.createSendStreamIntent(file.mimeType)
                    .withChooser()
                startActivitySafe(intent)
            },
            onDelete = { file ->
                ConfirmDeleteFilesDialogFragment.show(fileItemSetOf(file), this)
            }
        )
        binding.largestRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.largestRecyclerView.adapter = fileAdapter

        binding.filterChipText.setOnClickListener {
            it.performTickHaptic()
            selectedCategory = null
            updateFilesList()
        }

        binding.duplicateFinderCard.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(DuplicateFinderActivity::class.createIntent())
        }

        analysisLiveData = StorageAnalysisLiveData()
        analysisLiveData.observe(viewLifecycleOwner) { onAnalysisChanged(it) }
    }

    private fun onAnalysisChanged(stateful: Stateful<StorageAnalysisData>) {
        binding.loadingProgress.isVisible = stateful is Loading && stateful.value == null
        val data = stateful.value ?: return
        currentData = data
        val context = requireContext()

        val usedText = data.usedBytes.asFileSize().formatHumanReadable(context)
        val totalText = data.totalBytes.asFileSize().formatHumanReadable(context)
        val freeText = data.freeBytes.asFileSize().formatHumanReadable(context)
        binding.usedText.text = getString(R.string.home_storage_used_format, usedText)
        binding.summaryText.text = getString(R.string.home_storage_summary_format, totalText, freeText)
        binding.storageProgress.progress = data.usedPercent

        categoryAdapter.submitList(data.categories, selectedCategory)
        updateFilesList()
    }

    private fun updateFilesList() {
        val data = currentData ?: return
        val filter = selectedCategory
        binding.filterChipText.text = if (filter != null) {
            getString(filter.labelRes)
        } else {
            getString(R.string.storage_analysis_all_formats)
        }
        binding.filesSectionTitleText.setText(
            filter?.labelRes ?: R.string.storage_analysis_largest_files
        )
        categoryAdapter.submitList(data.categories, filter)

        TransitionManager.beginDelayedTransition(
            binding.contentContainer,
            AutoTransition().apply { duration = 220 }
        )

        if (filter == null) {
            categoryRequestToken++
            val largest = data.largestFiles.map { it.second }
            fileAdapter.submitList(largest)
            binding.largestEmptyText.isVisible = largest.isEmpty()
            return
        }

        val token = ++categoryRequestToken
        binding.loadingProgress.isVisible = true
        analysisLiveData.loadFilesForCategory(filter) { files ->
            if (!isAdded || token != categoryRequestToken) return@loadFilesForCategory
            TransitionManager.beginDelayedTransition(
                binding.contentContainer,
                AutoTransition().apply { duration = 220 }
            )
            binding.loadingProgress.isVisible = false
            fileAdapter.submitList(files)
            binding.largestEmptyText.isVisible = files.isEmpty()
        }
    }

    override fun deleteFiles(files: FileItemSet) {
        performDelete(files, permanent = false)
    }

    override fun deleteFilesPermanently(files: FileItemSet) {
        performDelete(files, permanent = true)
    }

    private fun performDelete(files: FileItemSet, permanent: Boolean) {
        val paths = files.map { it.path }.sortedBy { it.toUri() }
        FileJobService.delete(paths, requireContext(), permanent = permanent)
        binding.scrollView.postDelayed({
            if (isAdded && this::analysisLiveData.isInitialized) {
                analysisLiveData.reload()
            }
        }, 600)
    }

    private fun openFile(file: FileItem) {
        val intent = file.path.fileProviderUri.createViewIntent(file.mimeType)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            .apply { extraPath = file.path }
        startActivitySafe(intent)
    }

    private fun openFileWith(file: FileItem) {
        val path = file.path
        val mimeType = file.mimeType
        val intent = path.fileProviderUri.createViewIntent(mimeType)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            .apply { extraPath = path }
            .withChooser(
                EditFileActivity::class.createIntent().putArgs(EditFileActivity.Args(path, mimeType)),
                OpenFileAsDialogActivity::class.createIntent()
                    .putArgs(OpenFileAsDialogFragment.Args(path))
            )
        startActivitySafe(intent)
    }

    private class CategoryAdapter(
        private val onClick: (FormatCategoryStat) -> Unit
    ) : RecyclerView.Adapter<CategoryAdapter.ViewHolder>() {
        private var items: List<FormatCategoryStat> = emptyList()
        private var selected: FormatCategory? = null

        fun submitList(newItems: List<FormatCategoryStat>, selectedCategory: FormatCategory?) {
            val sameStructure = items == newItems
            items = newItems
            selected = selectedCategory
            if (sameStructure) {
                notifyItemRangeChanged(0, items.size, PAYLOAD_SELECTION)
            } else {
                notifyDataSetChanged()
            }
        }

        override fun onBindViewHolder(
            holder: ViewHolder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            if (PAYLOAD_SELECTION in payloads) {
                val item = items[position]
                holder.binding.cardView.animate()
                    .alpha(if (selected == null || selected == item.category) 1.0f else 0.55f)
                    .setDuration(180)
                    .start()
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(
                StorageAnalysisCategoryItemBinding.inflate(parent.context.layoutInflater, parent, false)
            )

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val binding = holder.binding
            val context = binding.root.context

            binding.iconImage.setImageResource(item.category.iconRes)
            binding.titleText.text = context.getString(item.category.labelRes)
            binding.sizeText.text = item.totalBytes.asFileSize().formatHumanReadable(context)
            val countStr = if (item.fileCount > 0) {
                context.resources.getQuantityString(
                    R.plurals.storage_analysis_file_count_format, item.fileCount, item.fileCount
                ) + " · "
            } else {
                ""
            }
            binding.subtitleText.text = "$countStr${item.percent}%"
            binding.categoryProgress.progress = item.percent
            binding.cardView.alpha = if (selected == null || selected == item.category) 1.0f else 0.55f
            binding.cardView.setOnClickListener {
                if (item.category.isFilterable) {
                    it.performTickHaptic()
                }
                onClick(item)
            }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(val binding: StorageAnalysisCategoryItemBinding) :
            RecyclerView.ViewHolder(binding.root)

        companion object {
            private val PAYLOAD_SELECTION = Any()
        }
    }

    private class LargestFilesAdapter(
        private val onClick: (FileItem) -> Unit,
        private val onOpenWith: (FileItem) -> Unit,
        private val onCopy: (FileItem) -> Unit,
        private val onCut: (FileItem) -> Unit,
        private val onShowInFolder: (FileItem) -> Unit,
        private val onShare: (FileItem) -> Unit,
        private val onDelete: (FileItem) -> Unit
    ) : RecyclerView.Adapter<LargestFilesAdapter.ViewHolder>() {
        private var items: List<FileItem> = emptyList()

        fun submitList(newItems: List<FileItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(HomeRecentItemBinding.inflate(parent.context.layoutInflater, parent, false))

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val file = items[position]
            val binding = holder.binding
            val context = binding.root.context

            binding.nameText.text = file.name
            val size = file.attributes.fileSize.formatHumanReadable(context)
            val parentName = file.path.parent?.fileName?.toString().orEmpty()
            binding.subtitleText.text = listOf(size, parentName)
                .filter { it.isNotEmpty() }
                .joinToString(" · ")

            binding.iconImage.isVisible = true
            binding.iconImage.setImageResource(file.mimeType.iconRes)
            binding.thumbnailImage.apply {
                dispose()
                setImageDrawable(null)
                val supportsThumbnail = file.supportsThumbnail
                isVisible = supportsThumbnail
                if (supportsThumbnail) {
                    load(file.path to file.attributes) {
                        listener { _, _ -> binding.iconImage.isVisible = false }
                    }
                }
            }

            binding.cardView.setOnClickListener {
                it.performTickHaptic()
                onClick(file)
            }
            binding.menuButton.setOnClickListener { view ->
                view.performTickHaptic()
                PopupMenu(context, view).apply {
                    inflate(R.menu.storage_analysis_file_item)
                    setOnMenuItemClickListener { menuItem ->
                        when (menuItem.itemId) {
                            R.id.action_open_with -> {
                                onOpenWith(file)
                                true
                            }
                            R.id.action_copy -> {
                                onCopy(file)
                                true
                            }
                            R.id.action_cut -> {
                                onCut(file)
                                true
                            }
                            R.id.action_show_in_folder -> {
                                onShowInFolder(file)
                                true
                            }
                            R.id.action_share -> {
                                onShare(file)
                                true
                            }
                            R.id.action_delete -> {
                                onDelete(file)
                                true
                            }
                            else -> false
                        }
                    }
                }.show()
            }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(val binding: HomeRecentItemBinding) :
            RecyclerView.ViewHolder(binding.root)
    }
}
