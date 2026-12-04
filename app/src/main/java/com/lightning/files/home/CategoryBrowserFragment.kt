/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.lightning.files.R
import com.lightning.files.databinding.CategoryBrowserFragmentBinding
import com.lightning.files.databinding.DuplicateFinderGroupHeaderBinding
import com.lightning.files.databinding.HomeRecentItemBinding
import com.lightning.files.file.FileItem
import com.lightning.files.file.MimeType
import com.lightning.files.file.asFileSize
import com.lightning.files.file.asMimeType
import com.lightning.files.file.fileProviderUri
import com.lightning.files.file.iconRes
import com.lightning.files.file.isApk
import com.lightning.files.file.loadFileItem
import com.lightning.files.filejob.FileJobService
import com.lightning.files.filejob.SplitApkInstaller
import com.lightning.files.filelist.ConfirmDeleteFilesDialogFragment
import com.lightning.files.filelist.FileListActivity
import com.lightning.files.filelist.FileListViewModel
import com.lightning.files.filelist.fileItemSetOf
import com.lightning.files.util.Failure
import com.lightning.files.util.Loading
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import com.lightning.files.util.args
import com.lightning.files.util.createInstallPackageIntent
import com.lightning.files.util.createSendStreamIntent
import com.lightning.files.util.createViewIntent
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe
import com.lightning.files.util.withChooser
import java8.nio.file.Paths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import java.text.DateFormat
import java.util.Date

class CategoryBrowserFragment : Fragment(), ConfirmDeleteFilesDialogFragment.Listener {
    private val args by args<Args>()
    private lateinit var binding: CategoryBrowserFragmentBinding
    private lateinit var liveData: CategoryFilesLiveData
    private lateinit var adapter: CategoryFileAdapter

    private var currentResult: CategoryScanResult? = null
    private var selectedSubFormat: String? = null
    private var selectedStorageId: String? = null
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = CategoryBrowserFragmentBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val activity = requireActivity() as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setTitle(args.category.labelRes)
        binding.toolbar.setNavigationOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        adapter = CategoryFileAdapter(
            onClick = { entry -> openEntry(entry) },
            onOpenWith = { entry -> openEntryWithChooser(entry) },
            onCopy = { entry -> queuePasteAction(entry, copy = true) },
            onCut = { entry -> queuePasteAction(entry, copy = false) },
            onShowInFolder = { entry ->
                val parent = entry.file.parentFile ?: return@CategoryFileAdapter
                startActivitySafe(FileListActivity.createViewIntent(Paths.get(parent.absolutePath)))
            },
            onShare = { entry ->
                val path = Paths.get(entry.file.absolutePath)
                val mime = (entry.mimeType ?: "*/*").asMimeType()
                startActivitySafe(path.fileProviderUri.createSendStreamIntent(mime).withChooser())
            },
            onDelete = { entry ->
                ioScope.launch {
                    val fileItem = runCatching {
                        Paths.get(entry.file.absolutePath).loadFileItem()
                    }.getOrNull() ?: return@launch
                    withContext(Dispatchers.Main) {
                        if (isAdded) {
                            ConfirmDeleteFilesDialogFragment.show(
                                fileItemSetOf(fileItem), this@CategoryBrowserFragment
                            )
                        }
                    }
                }
            }
        )
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter

        liveData = CategoryFilesLiveData(args.category)
        liveData.observe(viewLifecycleOwner) { onResultChanged(it) }
    }

    private fun onResultChanged(stateful: Stateful<CategoryScanResult>) {
        when (stateful) {
            is Loading -> {
                binding.progress.isVisible = currentResult == null
                binding.emptyText.isVisible = false
            }
            is Failure -> {
                binding.progress.isVisible = false
                showToast(stateful.throwable.toString())
            }
            is Success -> {
                binding.progress.isVisible = false
                currentResult = stateful.value
                rebuildFilterPills()
                updateDisplayedRows()
            }
        }
    }

    private fun rebuildFilterPills() {
        val result = currentResult ?: return
        val context = requireContext()
        val selectedBg = context.getColorByAttr(com.google.android.material.R.attr.colorPrimaryContainer)
        val selectedFg = context.getColorByAttr(com.google.android.material.R.attr.colorOnPrimaryContainer)
        val normalBg = context.getColorByAttr(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val normalFg = context.getColorByAttr(com.google.android.material.R.attr.colorOnSurface)

        // Sub-format pills
        binding.formatFilterContainer.removeAllViews()
        val totalCount = result.entries.size
        addPill(
            container = binding.formatFilterContainer,
            label = "${getString(R.string.category_filter_all)} ($totalCount)",
            isSelected = selectedSubFormat == null,
            selectedBg = selectedBg,
            selectedFg = selectedFg,
            normalBg = normalBg,
            normalFg = normalFg
        ) {
            selectedSubFormat = null
            rebuildFilterPills()
            updateDisplayedRows()
        }
        for ((format, count) in result.subFormatCounts) {
            val formatLabel = if (format == HomeFileCategory.FORMAT_OTHERS) {
                getString(R.string.category_filter_others)
            } else {
                format
            }
            addPill(
                container = binding.formatFilterContainer,
                label = "$formatLabel ($count)",
                isSelected = selectedSubFormat == format,
                selectedBg = selectedBg,
                selectedFg = selectedFg,
                normalBg = normalBg,
                normalFg = normalFg
            ) {
                selectedSubFormat = format
                rebuildFilterPills()
                updateDisplayedRows()
            }
        }

        // Storage source pills (only when 2+ storages contain files in this category)
        binding.storageFilterContainer.removeAllViews()
        val hasMultipleStorages = result.storages.size > 1
        binding.storageFilterScroll.isVisible = hasMultipleStorages
        if (hasMultipleStorages) {
            addPill(
                container = binding.storageFilterContainer,
                label = getString(R.string.category_storage_all),
                isSelected = selectedStorageId == null,
                selectedBg = selectedBg,
                selectedFg = selectedFg,
                normalBg = normalBg,
                normalFg = normalFg
            ) {
                selectedStorageId = null
                rebuildFilterPills()
                updateDisplayedRows()
            }
            for (storage in result.storages) {
                addPill(
                    container = binding.storageFilterContainer,
                    label = storage.label,
                    isSelected = selectedStorageId == storage.id,
                    selectedBg = selectedBg,
                    selectedFg = selectedFg,
                    normalBg = normalBg,
                    normalFg = normalFg
                ) {
                    selectedStorageId = storage.id
                    rebuildFilterPills()
                    updateDisplayedRows()
                }
            }
        }
    }

    private fun addPill(
        container: ViewGroup,
        label: String,
        isSelected: Boolean,
        selectedBg: Int,
        selectedFg: Int,
        normalBg: Int,
        normalFg: Int,
        onClick: () -> Unit
    ) {
        val pill = layoutInflater.inflate(
            R.layout.category_filter_pill, container, false
        ) as TextView
        pill.text = label
        pill.backgroundTintList = ColorStateList.valueOf(if (isSelected) selectedBg else normalBg)
        pill.setTextColor(if (isSelected) selectedFg else normalFg)
        pill.setOnClickListener {
            it.performTickHaptic()
            onClick()
        }
        container.addView(pill)
    }

    private fun updateDisplayedRows() {
        val result = currentResult ?: return
        val filtered = result.entries.filter { entry ->
            (selectedSubFormat == null || entry.subFormat == selectedSubFormat) &&
                (selectedStorageId == null || entry.storage.id == selectedStorageId)
        }

        binding.emptyText.isVisible = filtered.isEmpty()
        binding.recyclerView.isVisible = filtered.isNotEmpty()

        val groupByStorage = selectedStorageId == null && result.storages.size > 1
        val rows = if (groupByStorage) {
            buildList<CategoryRow> {
                val byStorage = filtered.groupBy { it.storage }
                val orderedBuckets = byStorage.keys.sortedWith(
                    compareByDescending<CategoryStorageBucket> { it.isPrimary }
                        .thenBy { it.label.lowercase() }
                )
                for (bucket in orderedBuckets) {
                    val items = byStorage[bucket].orEmpty()
                    if (items.isNotEmpty()) {
                        add(CategoryRow.StorageHeader(bucket.label, items.size))
                        items.forEach { add(CategoryRow.FileRow(it)) }
                    }
                }
            }
        } else {
            filtered.map { CategoryRow.FileRow(it) }
        }
        adapter.submitList(rows)
    }

    private fun openEntry(entry: CategoryFileEntry) {
        val path = Paths.get(entry.file.absolutePath)
        if (SplitApkInstaller.isSplitApkBundle(entry.file.name)) {
            SplitApkInstaller.install(path, requireContext())
            return
        }
        val mime = (entry.mimeType ?: "*/*").asMimeType()
        if (mime.isApk) {
            startActivitySafe(path.fileProviderUri.createInstallPackageIntent())
            return
        }
        startActivitySafe(path.fileProviderUri.createViewIntent(mime))
    }

    private fun openEntryWithChooser(entry: CategoryFileEntry) {
        val path = Paths.get(entry.file.absolutePath)
        val mime = (entry.mimeType ?: "*/*").asMimeType()
        startActivitySafe(path.fileProviderUri.createViewIntent(mime).withChooser())
    }

    override fun deleteFiles(files: com.lightning.files.filelist.FileItemSet) {
        performDelete(files, permanent = false)
    }

    override fun deleteFilesPermanently(files: com.lightning.files.filelist.FileItemSet) {
        performDelete(files, permanent = true)
    }

    private fun queuePasteAction(entry: CategoryFileEntry, copy: Boolean) {
        ioScope.launch {
            val fileItem = runCatching {
                Paths.get(entry.file.absolutePath).loadFileItem()
            }.getOrNull() ?: return@launch
            withContext(Dispatchers.Main) {
                if (!isAdded) {
                    return@withContext
                }
                FileListViewModel.addToPasteState(copy, fileItemSetOf(fileItem))
                showToast(
                    if (copy) R.string.category_browser_copied_hint
                    else R.string.category_browser_cut_hint
                )
            }
        }
    }

    private fun performDelete(files: com.lightning.files.filelist.FileItemSet, permanent: Boolean) {
        val paths = files.map { it.path }.sortedBy { it.toUri() }
        FileJobService.delete(paths, requireContext(), permanent = permanent)
        binding.recyclerView.postDelayed({
            if (isAdded && this::liveData.isInitialized) {
                liveData.reload()
            }
        }, 700)
    }

    @Parcelize
    class Args(val category: HomeFileCategory) : ParcelableArgs

    private sealed class CategoryRow {
        data class StorageHeader(val label: String, val count: Int) : CategoryRow()
        data class FileRow(val entry: CategoryFileEntry) : CategoryRow()
    }

    private class CategoryFileAdapter(
        private val onClick: (CategoryFileEntry) -> Unit,
        private val onOpenWith: (CategoryFileEntry) -> Unit,
        private val onCopy: (CategoryFileEntry) -> Unit,
        private val onCut: (CategoryFileEntry) -> Unit,
        private val onShowInFolder: (CategoryFileEntry) -> Unit,
        private val onShare: (CategoryFileEntry) -> Unit,
        private val onDelete: (CategoryFileEntry) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val rows = mutableListOf<CategoryRow>()
        private val dateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM)

        fun submitList(newRows: List<CategoryRow>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is CategoryRow.StorageHeader -> TYPE_HEADER
            is CategoryRow.FileRow -> TYPE_FILE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_HEADER -> HeaderViewHolder(
                    DuplicateFinderGroupHeaderBinding.inflate(
                        parent.context.layoutInflater, parent, false
                    )
                )
                else -> FileViewHolder(
                    HomeRecentItemBinding.inflate(
                        parent.context.layoutInflater, parent, false
                    )
                )
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is CategoryRow.StorageHeader -> {
                    (holder as HeaderViewHolder).binding.groupTitleText.text =
                        "${row.label} (${row.count})"
                }
                is CategoryRow.FileRow -> {
                    val binding = (holder as FileViewHolder).binding
                    val entry = row.entry
                    val context = binding.root.context
                    binding.nameText.text = entry.file.name
                    val sizeText = entry.sizeBytes.asFileSize().formatHumanReadable(context)
                    val dateText = dateFormat.format(Date(entry.lastModifiedMillis))
                    val parentName = entry.file.parentFile?.name.orEmpty()
                    binding.subtitleText.text = listOfNotNull(
                        sizeText,
                        dateText,
                        parentName.takeIf { it.isNotEmpty() }
                    ).joinToString(" · ")

                    val mime = (entry.mimeType ?: "*/*").asMimeType()
                    binding.iconImage.setImageResource(mime.iconRes)
                    val isMedia = mime.value.startsWith("image/") || mime.value.startsWith("video/")
                    if (entry.file.exists() && isMedia) {
                        binding.thumbnailImage.isVisible = true
                        binding.iconImage.isVisible = false
                        binding.thumbnailImage.load(entry.file) {
                            crossfade(true)
                            error(mime.iconRes)
                        }
                    } else {
                        binding.thumbnailImage.isVisible = false
                        binding.iconImage.isVisible = true
                    }

                    binding.cardView.setOnClickListener {
                        it.performTickHaptic()
                        onClick(entry)
                    }
                    binding.menuButton.setOnClickListener { view ->
                        view.performTickHaptic()
                        PopupMenu(context, view).apply {
                            inflate(R.menu.storage_analysis_file_item)
                            setOnMenuItemClickListener { menuItem ->
                                when (menuItem.itemId) {
                                    R.id.action_open_with -> {
                                        onOpenWith(entry)
                                        true
                                    }
                                    R.id.action_copy -> {
                                        onCopy(entry)
                                        true
                                    }
                                    R.id.action_cut -> {
                                        onCut(entry)
                                        true
                                    }
                                    R.id.action_show_in_folder -> {
                                        onShowInFolder(entry)
                                        true
                                    }
                                    R.id.action_share -> {
                                        onShare(entry)
                                        true
                                    }
                                    R.id.action_delete -> {
                                        onDelete(entry)
                                        true
                                    }
                                    else -> false
                                }
                            }
                        }.show()
                    }
                }
            }
        }

        override fun getItemCount(): Int = rows.size

        private class HeaderViewHolder(val binding: DuplicateFinderGroupHeaderBinding) :
            RecyclerView.ViewHolder(binding.root)

        private class FileViewHolder(val binding: HomeRecentItemBinding) :
            RecyclerView.ViewHolder(binding.root)

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_FILE = 1
        }
    }
}
