/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.animation.ObjectAnimator
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.dispose
import coil.load
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.lightning.files.R
import com.lightning.files.about.AboutActivity
import com.lightning.files.app.clipboardManager
import com.lightning.files.databinding.HomeCategoryItemBinding
import com.lightning.files.databinding.HomeFragmentBinding
import com.lightning.files.databinding.HomePinnedItemBinding
import com.lightning.files.databinding.HomeRecentItemBinding
import com.lightning.files.databinding.HomeStorageCardItemBinding
import com.lightning.files.file.FileItem
import com.lightning.files.file.asFileSize
import com.lightning.files.file.fileProviderUri
import com.lightning.files.file.fileSize
import com.lightning.files.file.iconRes
import com.lightning.files.file.isApk
import com.lightning.files.file.storageVolume
import com.lightning.files.filelist.EditFileActivity
import com.lightning.files.filelist.OpenFileAsDialogActivity
import com.lightning.files.filelist.OpenFileAsDialogFragment
import com.lightning.files.filelist.name
import com.lightning.files.filelist.supportsThumbnail
import com.lightning.files.fileproperties.FilePropertiesDialogFragment
import com.lightning.files.ftpserver.FtpServerActivity
import com.lightning.files.navigation.PinnedDirectories
import com.lightning.files.navigation.getExternalStorageDirectory
import com.lightning.files.provider.common.AndroidFileTypeDetector
import com.lightning.files.provider.root.RootAccessLiveData
import com.lightning.files.settings.Settings
import com.lightning.files.settings.SettingsActivity
import com.lightning.files.storage.AddStorageDialogActivity
import com.lightning.files.storage.CloudQuotaHelper
import com.lightning.files.storage.DocumentTree
import com.lightning.files.storage.DropboxStorage
import com.lightning.files.storage.FileSystemRoot
import com.lightning.files.storage.GoogleDriveStorage
import com.lightning.files.storage.OneDriveStorage
import com.lightning.files.storage.PrimaryStorageVolume
import com.lightning.files.storage.Storage
import com.lightning.files.storage.StorageVolumeEjectHelper
import com.lightning.files.storage.StorageVolumeListLiveData
import com.lightning.files.util.Stateful
import com.lightning.files.util.Success
import com.lightning.files.util.copyText
import com.lightning.files.util.createIntent
import com.lightning.files.util.createSendStreamIntent
import com.lightning.files.util.createViewIntent
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.extraPath
import com.lightning.files.util.getColorByAttr
import com.lightning.files.util.isMounted
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.putArgs
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe
import com.lightning.files.util.withChooser

class HomeFragment : Fragment() {
    private lateinit var binding: HomeFragmentBinding
    private lateinit var storageStatsLiveData: StorageStatsLiveData
    private val privateFolderAuthHelper = PrivateFolderAuthHelper(this) { path ->
        host?.openBrowseAt(path)
    }
    private lateinit var recentFilesLiveData: RecentFilesLiveData
    private lateinit var categoryCountsLiveData: HomeCategoryCountsLiveData
    private lateinit var categoryAdapter: CategoryGridAdapter
    private lateinit var storageCardAdapter: StorageCardAdapter
    private lateinit var pinnedAdapter: PinnedAdapter
    private lateinit var recentAdapter: RecentAdapter

    private var primaryStoragePath: Path? = null
    private var latestStats: HomeStorageStats? = null
    private var isRecentExpanded: Boolean = false
    private var allRecentFiles: List<FileItem> = emptyList()

    private val host: Host?
        get() = (parentFragment as? Host) ?: (activity as? Host)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        HomeFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val context = requireContext()
        val initialPaddingTop = binding.contentContainer.paddingTop
        val initialPaddingBottom = binding.contentContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.scrollView) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.contentContainer.updatePadding(
                top = initialPaddingTop + systemBars.top,
                bottom = initialPaddingBottom + systemBars.bottom
            )
            insets
        }

        binding.dateText.text = DateUtils.formatDateTime(
            context,
            System.currentTimeMillis(),
            DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
        )

        binding.menuButton.setOnClickListener {
            it.performTickHaptic()
            host?.openDrawer()
        }
        binding.searchButton.setOnClickListener {
            it.performTickHaptic()
            host?.openBrowseAt(
                primaryStoragePath ?: Settings.FILE_LIST_DEFAULT_DIRECTORY.value ?: Paths.get("/"),
                expandSearch = true
            )
        }
        binding.moreButton.setOnClickListener { view ->
            view.performTickHaptic()
            PopupMenu(context, view).apply {
                inflate(R.menu.home_overflow)
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        R.id.action_ftp_server -> {
                            startActivitySafe(FtpServerActivity::class.createIntent())
                            true
                        }
                        R.id.action_settings -> {
                            startActivitySafe(SettingsActivity::class.createIntent())
                            true
                        }
                        R.id.action_about -> {
                            startActivitySafe(AboutActivity::class.createIntent())
                            true
                        }
                        else -> false
                    }
                }
            }.show()
        }

        binding.quickDualPanelButton.setOnClickListener {
            it.performConfirmHaptic()
            host?.openDualPanel(primaryStoragePath)
        }
        binding.quickRecycleBinButton.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(com.lightning.files.recyclebin.RecycleBinActivity::class.createIntent())
        }
        binding.quickPrivateFolderButton.setOnClickListener {
            it.performTickHaptic()
            privateFolderAuthHelper.authenticateAndOpen()
        }
        binding.quickPrivateFolderButton.setOnLongClickListener { view ->
            view.performTickHaptic()
            PopupMenu(context, view).apply {
                menu.add(R.string.private_folder_hide_action).setOnMenuItemClickListener {
                    Settings.PRIVATE_FOLDER_HIDDEN.putValue(true)
                    context.showToast(R.string.private_folder_hidden_hint)
                    true
                }
            }.show()
            true
        }
        binding.homeTitleText.setOnLongClickListener {
            it.performConfirmHaptic()
            privateFolderAuthHelper.authenticateAndOpen()
            true
        }
        binding.quickRootButton.setOnClickListener {
            it.performTickHaptic()
            host?.openBrowseAt(Paths.get("/"))
        }

        storageCardAdapter = StorageCardAdapter(
            onPrimaryClick = {
                startActivitySafe(StorageAnalysisActivity::class.createIntent())
            },
            onRootClick = {
                host?.openBrowseAt(Paths.get("/"))
            },
            onSecondaryVolumeClick = { volume ->
                host?.openBrowseAt(Paths.get(volume.path))
            },
            onSecondaryVolumeEject = { volume ->
                volume.storageVolume?.let { StorageVolumeEjectHelper.eject(it, requireContext()) }
            },
            onConfiguredStorageClick = { storage ->
                val path = storage.path
                if (path != null) {
                    host?.openBrowseAt(path)
                } else {
                    storage.createIntent()?.let { startActivitySafe(it) }
                }
            }
        )
        binding.storageViewPager.adapter = storageCardAdapter
        binding.storageViewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateStorageDots(position)
            }
        })

        binding.pinnedSeeAllButton.setOnClickListener {
            it.performTickHaptic()
            PinnedDirectories.clear()
            context.showToast(R.string.file_unpin_from_home_success)
        }
        binding.recentSeeAllButton.setOnClickListener {
            it.performTickHaptic()
            isRecentExpanded = !isRecentExpanded
            updateRecentFilesDisplay()
        }

        val gridSpanCount = resources.getInteger(R.integer.home_grid_span_count)
        categoryAdapter = CategoryGridAdapter { category ->
            startActivitySafe(CategoryBrowserActivity.createIntent(requireContext(), category))
        }
        binding.categoriesRecyclerView.layoutManager = GridLayoutManager(context, gridSpanCount)
        binding.categoriesRecyclerView.adapter = categoryAdapter

        pinnedAdapter = PinnedAdapter(
            onClick = { item -> host?.openBrowseAt(item.path) },
            onLongClick = { anchor, item -> showPinnedItemMenu(anchor, item) }
        )
        binding.pinnedRecyclerView.layoutManager = GridLayoutManager(context, gridSpanCount)
        binding.pinnedRecyclerView.adapter = pinnedAdapter

        recentAdapter = RecentAdapter(
            onClick = { file -> openRecentFile(file) },
            onOpenWith = { file -> openRecentFileWith(file) },
            onShowInFolder = { file ->
                file.path.parent?.let { parent -> host?.openBrowseAt(parent) }
            },
            onShare = { file ->
                val intent = file.path.fileProviderUri.createSendStreamIntent(file.mimeType)
                    .withChooser()
                startActivitySafe(intent)
            },
            onCopyPath = { file ->
                clipboardManager.copyText(file.path.toString(), context)
            },
            onProperties = { file ->
                FilePropertiesDialogFragment.show(file, this)
            }
        )
        binding.recentRecyclerView.layoutManager = LinearLayoutManager(context)
        binding.recentRecyclerView.adapter = recentAdapter

        storageStatsLiveData = StorageStatsLiveData()
        recentFilesLiveData = RecentFilesLiveData(limit = 50)
        categoryCountsLiveData = HomeCategoryCountsLiveData()

        storageStatsLiveData.observe(viewLifecycleOwner) { onStorageStatsChanged(it) }
        recentFilesLiveData.observe(viewLifecycleOwner) { onRecentFilesChanged(it) }
        categoryCountsLiveData.observe(viewLifecycleOwner) { categoryAdapter.updateCounts(it) }
        Settings.STORAGES.observe(viewLifecycleOwner) { updateStorageCards() }
        RootAccessLiveData.observe(viewLifecycleOwner) { isRootAvailable ->
            val available = isRootAvailable == true
            binding.quickRootButton.isVisible = available
            storageCardAdapter.setRootAvailable(available)
        }
        Settings.PINNED_DIRECTORIES.observe(viewLifecycleOwner) { updatePinnedItems() }
        Settings.HOME_SHOW_RECENT_FILES.observe(viewLifecycleOwner) { showRecent ->
            updateRecentSectionVisibility(showRecent)
        }
        Settings.PRIVATE_FOLDER_HIDDEN.observe(viewLifecycleOwner) { hidden ->
            binding.quickPrivateFolderButton.isVisible = hidden != true
        }
    }

    override fun onResume() {
        super.onResume()
        RootAccessLiveData.refresh()
        refreshFromHost()
        val count = com.lightning.files.recyclebin.RecycleBinManager.countItems(requireContext())
        binding.quickRecycleBinButton.text = if (count > 0) {
            "${getString(R.string.recycle_bin_title)} ($count)"
        } else {
            getString(R.string.recycle_bin_title)
        }
    }

    fun refreshFromHost() {
        if (!isAdded) {
            return
        }
        StorageVolumeListLiveData.refresh()
        if (this::storageStatsLiveData.isInitialized) {
            storageStatsLiveData.reload()
        }
        if (this::recentFilesLiveData.isInitialized &&
            Settings.HOME_SHOW_RECENT_FILES.value != false) {
            recentFilesLiveData.reload()
        }
        if (this::categoryCountsLiveData.isInitialized) {
            categoryCountsLiveData.reload()
        }
    }

    private fun onStorageStatsChanged(stats: HomeStorageStats) {
        latestStats = stats
        stats.primary?.let { primary ->
            primaryStoragePath = Paths.get(primary.path)
        }
        updateStorageCards()
    }

    private fun updateStorageCards() {
        val stats = latestStats
        val cards = mutableListOf<StorageCardItem>()
        cards += StorageCardItem.Primary(stats?.primary)

        val secondaryVolumes = stats?.secondaryVolumes.orEmpty()
        for (volume in secondaryVolumes) {
            cards += StorageCardItem.SecondaryVolume(volume)
        }

        val secondaryPaths = secondaryVolumes.mapTo(mutableSetOf()) { it.path }
        val configuredStorages = Settings.STORAGES.value.orEmpty()
            .filter { storage ->
                if (!storage.isVisible || storage is PrimaryStorageVolume || storage is FileSystemRoot) {
                    return@filter false
                }
                if (storage is DocumentTree &&
                    storage.uri.value.authority == "com.android.externalstorage.documents" &&
                    !storage.uri.value.lastPathSegment.orEmpty().startsWith("primary:")
                ) {
                    val vol = storage.uri.storageVolume
                    if (vol == null || !vol.isMounted) {
                        return@filter false
                    }
                }
                storage.linuxPath == null || storage.linuxPath !in secondaryPaths
            }
        for (storage in configuredStorages) {
            cards += StorageCardItem.ConfiguredStorage(storage)
        }

        storageCardAdapter.submitList(cards)
        updateStorageDots(binding.storageViewPager.currentItem.coerceIn(0, (cards.size - 1).coerceAtLeast(0)))

        val cloudStorages = configuredStorages.filter {
            CloudQuotaHelper.isQuotaSupported(it)
        }
        if (cloudStorages.isNotEmpty()) {
            val ctx = requireContext().applicationContext
            val cached = mutableMapOf<Long, Pair<Long, Long>>()
            for (storage in cloudStorages) {
                CloudQuotaHelper.getCachedQuota(ctx, storage.id)?.let { cached[storage.id] = it }
            }
            if (cached.isNotEmpty()) {
                storageCardAdapter.updateCloudQuotas(cached)
            }
            viewLifecycleOwner.lifecycleScope.launch {
                val updated = withContext(Dispatchers.IO) {
                    buildMap {
                        for (storage in cloudStorages) {
                            CloudQuotaHelper.getOrFetchQuota(ctx, storage)?.let { put(storage.id, it) }
                        }
                    }
                }
                if (isAdded && updated.isNotEmpty()) {
                    storageCardAdapter.updateCloudQuotas(updated)
                }
            }
        }
    }

    private fun updateStorageDots(selectedIndex: Int) {
        val count = storageCardAdapter.itemCount
        binding.storageDotsContainer.removeAllViews()
        binding.storageDotsContainer.isVisible = count > 1
        if (count <= 1) return
        val context = requireContext()
        val dotSize = context.dpToDimensionPixelSize(6)
        val dotMargin = context.dpToDimensionPixelSize(4)
        for (i in 0 until count) {
            val dot = View(context).apply {
                setBackgroundResource(R.drawable.lightning_pill_container)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    context.getColorByAttr(
                        if (i == selectedIndex) {
                            androidx.appcompat.R.attr.colorPrimary
                        } else {
                            com.google.android.material.R.attr.colorOutlineVariant
                        }
                    )
                )
            }
            val width = if (i == selectedIndex) dotSize * 3 else dotSize
            binding.storageDotsContainer.addView(
                dot,
                ViewGroup.MarginLayoutParams(width, dotSize).apply {
                    marginStart = dotMargin
                    marginEnd = dotMargin
                }
            )
        }
    }

    private fun updatePinnedItems() {
        val pinned = Settings.PINNED_DIRECTORIES.value.orEmpty()
        val hasPinned = pinned.isNotEmpty()
        binding.pinnedHeaderRow.isVisible = hasPinned
        binding.pinnedRecyclerView.isVisible = hasPinned
        if (!hasPinned) {
            pinnedAdapter.submitList(emptyList())
            return
        }
        val items = pinned.map { bookmark ->
            PinnedFolderItem(
                title = bookmark.name,
                iconRes = iconForPinnedPath(bookmark.path),
                path = bookmark.path
            )
        }
        pinnedAdapter.submitList(items)
    }

    private fun iconForPinnedPath(path: Path): Int {
        val pathStr = path.toString()
        return when (pathStr) {
            getExternalStorageDirectory(Environment.DIRECTORY_DOWNLOADS) ->
                R.drawable.download_icon_white_24dp
            getExternalStorageDirectory(Environment.DIRECTORY_DCIM) ->
                R.drawable.camera_icon_white_24dp
            getExternalStorageDirectory(Environment.DIRECTORY_PICTURES) ->
                R.drawable.image_icon_white_24dp
            getExternalStorageDirectory(Environment.DIRECTORY_MUSIC) ->
                R.drawable.audio_icon_white_24dp
            getExternalStorageDirectory(Environment.DIRECTORY_DOCUMENTS) ->
                R.drawable.document_icon_white_24dp
            getExternalStorageDirectory(Environment.DIRECTORY_MOVIES) ->
                R.drawable.video_icon_white_24dp
            else -> R.drawable.directory_icon_white_24dp
        }
    }

    private fun showPinnedItemMenu(anchor: View, item: PinnedFolderItem) {
        val context = requireContext()
        PopupMenu(context, anchor).apply {
            inflate(R.menu.home_pinned_item)
            setOnMenuItemClickListener { menuItem ->
                when (menuItem.itemId) {
                    R.id.action_open_dual_panel -> {
                        host?.openDualPanel(item.path)
                        true
                    }
                    R.id.action_unpin -> {
                        PinnedDirectories.unpin(item.path)
                        context.showToast(R.string.file_unpin_from_home_success)
                        true
                    }
                    else -> false
                }
            }
        }.show()
    }

    private var lastRecentStateful: Stateful<List<FileItem>>? = null

    private fun onRecentFilesChanged(stateful: Stateful<List<FileItem>>) {
        lastRecentStateful = stateful
        allRecentFiles = stateful.value.orEmpty()
        updateRecentSectionVisibility(Settings.HOME_SHOW_RECENT_FILES.value != false)
    }

    private fun updateRecentSectionVisibility(showRecent: Boolean) {
        binding.recentHeaderRow.isVisible = showRecent
        binding.recentRecyclerView.isVisible = showRecent
        if (!showRecent) {
            binding.recentEmptyText.isVisible = false
            return
        }
        binding.recentEmptyText.isVisible =
            lastRecentStateful is Success && allRecentFiles.isEmpty()
        updateRecentFilesDisplay()
    }

    private fun updateRecentFilesDisplay() {
        val hasMore = allRecentFiles.size > RECENT_COLLAPSED_LIMIT
        binding.recentSeeAllButton.isVisible = hasMore
        binding.recentSeeAllButton.setText(
            if (isRecentExpanded) R.string.home_show_less else R.string.home_see_all
        )
        val displayed = if (isRecentExpanded) {
            allRecentFiles
        } else {
            allRecentFiles.take(RECENT_COLLAPSED_LIMIT)
        }
        recentAdapter.submitList(displayed)
    }

    private fun openRecentFile(file: FileItem) {
        val intent = file.path.fileProviderUri.createViewIntent(file.mimeType)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            .apply { extraPath = file.path }
        startActivitySafe(intent)
    }

    private fun openRecentFileWith(file: FileItem) {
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

    sealed class StorageCardItem {
        data class Primary(val volume: VolumeStats?) : StorageCardItem()
        data class SecondaryVolume(val volume: VolumeStats) : StorageCardItem()
        data class ConfiguredStorage(val storage: Storage) : StorageCardItem()
    }

    private class StorageCardAdapter(
        private val onPrimaryClick: () -> Unit,
        private val onRootClick: () -> Unit,
        private val onSecondaryVolumeClick: (VolumeStats) -> Unit,
        private val onSecondaryVolumeEject: (VolumeStats) -> Unit,
        private val onConfiguredStorageClick: (Storage) -> Unit
    ) : RecyclerView.Adapter<StorageCardAdapter.ViewHolder>() {
        private var items: List<StorageCardItem> = emptyList()
        private var isRootAvailable: Boolean = false
        private val cloudQuotas = mutableMapOf<Long, Pair<Long, Long>>()

        fun submitList(newItems: List<StorageCardItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun updateCloudQuotas(quotas: Map<Long, Pair<Long, Long>>) {
            if (quotas.isEmpty()) return
            var changed = false
            for ((id, quota) in quotas) {
                if (cloudQuotas[id] != quota) {
                    cloudQuotas[id] = quota
                    changed = true
                }
            }
            if (changed) {
                notifyDataSetChanged()
            }
        }

        fun setRootAvailable(available: Boolean) {
            if (isRootAvailable != available) {
                isRootAvailable = available
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(
                HomeStorageCardItemBinding.inflate(parent.context.layoutInflater, parent, false)
            )

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val binding = holder.binding
            val context = binding.root.context

            when (item) {
                is StorageCardItem.Primary -> {
                    binding.storageTitleText.setText(R.string.home_storage_title)
                    binding.rootButton.isVisible = isRootAvailable
                    binding.rootButton.setOnClickListener {
                        it.performTickHaptic()
                        onRootClick()
                    }
                    binding.ejectButton.isVisible = false
                    androidx.core.widget.TextViewCompat.setTextAppearance(
                        binding.storageUsedText,
                        com.google.android.material.R.style.TextAppearance_Material3_HeadlineLarge
                    )
                    binding.storageUsedText.setTypeface(null, android.graphics.Typeface.BOLD)
                    binding.storageUsedText.maxLines = 1
                    binding.storageUsedText.ellipsize = android.text.TextUtils.TruncateAt.END
                    binding.storageSummaryText.maxLines = 1
                    binding.storageSummaryText.ellipsize = android.text.TextUtils.TruncateAt.END
                    val primary = item.volume
                    if (primary != null) {
                        val usedText = primary.usedBytes.asFileSize().formatHumanReadable(context)
                        val totalText = primary.totalBytes.asFileSize().formatHumanReadable(context)
                        val freeText = primary.freeBytes.asFileSize().formatHumanReadable(context)
                        binding.storageUsedText.text =
                            context.getString(R.string.home_storage_used_format, usedText)
                        binding.storageSummaryText.text = context.getString(
                            R.string.home_storage_summary_format, totalText, freeText
                        )
                        binding.storageProgress.isVisible = true
                        ObjectAnimator.ofInt(
                            binding.storageProgress, "progress", primary.usedPercent
                        ).apply {
                            duration = 400
                            interpolator = DecelerateInterpolator()
                            start()
                        }
                    } else {
                        binding.storageUsedText.text = context.getString(R.string.loading)
                        binding.storageSummaryText.text = ""
                        binding.storageProgress.isVisible = false
                    }
                    binding.storageCard.setOnClickListener {
                        it.performTickHaptic()
                        onPrimaryClick()
                    }
                }
                is StorageCardItem.SecondaryVolume -> {
                    val vol = item.volume
                    binding.storageTitleText.text = vol.name
                    binding.rootButton.isVisible = false
                    binding.ejectButton.isVisible = vol.storageVolume != null
                    androidx.core.widget.TextViewCompat.setTextAppearance(
                        binding.storageUsedText,
                        com.google.android.material.R.style.TextAppearance_Material3_HeadlineLarge
                    )
                    binding.storageUsedText.setTypeface(null, android.graphics.Typeface.BOLD)
                    binding.storageUsedText.maxLines = 1
                    binding.storageUsedText.ellipsize = android.text.TextUtils.TruncateAt.END
                    binding.storageSummaryText.maxLines = 1
                    binding.storageSummaryText.ellipsize = android.text.TextUtils.TruncateAt.END
                    binding.ejectButton.setOnClickListener {
                        it.performConfirmHaptic()
                        onSecondaryVolumeEject(vol)
                    }
                    if (vol.totalBytes > 0L) {
                        val usedText = vol.usedBytes.asFileSize().formatHumanReadable(context)
                        val totalText = vol.totalBytes.asFileSize().formatHumanReadable(context)
                        val freeText = vol.freeBytes.asFileSize().formatHumanReadable(context)
                        binding.storageUsedText.text =
                            context.getString(R.string.home_storage_used_format, usedText)
                        binding.storageSummaryText.text = context.getString(
                            R.string.home_storage_summary_format, totalText, freeText
                        )
                        binding.storageProgress.isVisible = true
                        ObjectAnimator.ofInt(binding.storageProgress, "progress", vol.usedPercent)
                            .apply {
                                duration = 400
                                interpolator = DecelerateInterpolator()
                                start()
                            }
                    } else {
                        binding.storageUsedText.setText(R.string.storage_mounted)
                        binding.storageSummaryText.text = vol.path
                        binding.storageProgress.isVisible = false
                    }
                    binding.storageCard.setOnClickListener {
                        it.performTickHaptic()
                        onSecondaryVolumeClick(vol)
                    }
                }
                is StorageCardItem.ConfiguredStorage -> {
                    val storage = item.storage
                    binding.storageTitleText.text = when (storage) {
                        is com.lightning.files.storage.GoogleDriveStorage ->
                            context.getString(R.string.storage_add_storage_google_drive)
                        is com.lightning.files.storage.DropboxStorage ->
                            context.getString(R.string.storage_add_storage_dropbox)
                        is com.lightning.files.storage.OneDriveStorage ->
                            context.getString(R.string.storage_add_storage_onedrive)
                        is com.lightning.files.storage.S3Storage ->
                            context.getString(R.string.storage_add_storage_s3)
                        is com.lightning.files.storage.TelegramStorage ->
                            context.getString(R.string.storage_add_storage_telegram)
                        else -> context.getString(R.string.tools_section_storages)
                    }
                    binding.rootButton.isVisible = false
                    binding.ejectButton.isVisible = false
                    val quota = cloudQuotas[storage.id]
                    if (quota != null && (quota.second > 0L || storage is com.lightning.files.storage.TelegramStorage)) {
                        val (usedBytes, totalBytes) = quota
                        val usedText = usedBytes.asFileSize().formatHumanReadable(context)
                        androidx.core.widget.TextViewCompat.setTextAppearance(
                            binding.storageUsedText,
                            com.google.android.material.R.style.TextAppearance_Material3_HeadlineLarge
                        )
                        binding.storageUsedText.setTypeface(null, android.graphics.Typeface.BOLD)
                        binding.storageUsedText.maxLines = 1
                        binding.storageUsedText.ellipsize = android.text.TextUtils.TruncateAt.END
                        binding.storageUsedText.text =
                            context.getString(R.string.home_storage_used_format, usedText)
                        binding.storageSummaryText.maxLines = 1
                        binding.storageSummaryText.ellipsize = android.text.TextUtils.TruncateAt.END
                        if (totalBytes > 0L) {
                            val freeBytes = (totalBytes - usedBytes).coerceAtLeast(0L)
                            val totalText = totalBytes.asFileSize().formatHumanReadable(context)
                            val freeText = freeBytes.asFileSize().formatHumanReadable(context)
                            val percent = ((usedBytes * 100.0) / totalBytes).toInt().coerceIn(0, 100)
                            binding.storageSummaryText.text = when (storage) {
                                is GoogleDriveStorage -> "of $totalText · ${storage.email}"
                                else -> context.getString(
                                    R.string.home_storage_summary_format, totalText, freeText
                                )
                            }
                            binding.storageProgress.isVisible = true
                            ObjectAnimator.ofInt(
                                binding.storageProgress, "progress", percent
                            ).apply {
                                duration = 400
                                interpolator = DecelerateInterpolator()
                                start()
                            }
                        } else {
                            val label = (storage as? com.lightning.files.storage.TelegramStorage)
                                ?.accountLabel?.takeIf { it.isNotBlank() }
                            binding.storageSummaryText.text =
                                if (label != null) "$label · Unlimited" else "Unlimited"
                            binding.storageProgress.isVisible = false
                        }
                    } else {
                        androidx.core.widget.TextViewCompat.setTextAppearance(
                            binding.storageUsedText,
                            com.google.android.material.R.style.TextAppearance_Material3_TitleLarge
                        )
                        binding.storageUsedText.setTypeface(null, android.graphics.Typeface.BOLD)
                        binding.storageUsedText.maxLines = 1
                        binding.storageUsedText.ellipsize = android.text.TextUtils.TruncateAt.END
                        binding.storageUsedText.text = storage.getName(context)
                        binding.storageSummaryText.maxLines = 1
                        binding.storageSummaryText.ellipsize = android.text.TextUtils.TruncateAt.END
                        binding.storageSummaryText.text = when (storage) {
                            is GoogleDriveStorage ->
                                if (!storage.customName.isNullOrBlank()) {
                                    storage.email
                                } else {
                                    context.getString(R.string.storage_add_storage_google_drive)
                                }
                            is com.lightning.files.storage.TelegramStorage -> "Unlimited"
                            else -> storage.linuxPath ?: storage.description.ifBlank {
                                storage.path?.toString().orEmpty()
                            }
                        }
                        binding.storageProgress.isVisible = false
                    }
                    binding.storageCard.setOnClickListener {
                        it.performTickHaptic()
                        onConfiguredStorageClick(storage)
                    }
                }
            }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(val binding: HomeStorageCardItemBinding) :
            RecyclerView.ViewHolder(binding.root)
    }

    data class PinnedFolderItem(
        val title: String,
        val iconRes: Int,
        val path: Path
    )

    private class PinnedAdapter(
        private val onClick: (PinnedFolderItem) -> Unit,
        private val onLongClick: (View, PinnedFolderItem) -> Unit
    ) : RecyclerView.Adapter<PinnedAdapter.ViewHolder>() {
        private var items: List<PinnedFolderItem> = emptyList()

        fun submitList(newItems: List<PinnedFolderItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(HomePinnedItemBinding.inflate(parent.context.layoutInflater, parent, false))

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.binding.iconImage.setImageResource(item.iconRes)
            holder.binding.titleText.text = item.title
            holder.binding.cardView.setOnClickListener {
                it.performTickHaptic()
                onClick(item)
            }
            holder.binding.cardView.setOnLongClickListener {
                it.performConfirmHaptic()
                onLongClick(it, item)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(val binding: HomePinnedItemBinding) :
            RecyclerView.ViewHolder(binding.root)
    }

    private class RecentAdapter(
        private val onClick: (FileItem) -> Unit,
        private val onOpenWith: (FileItem) -> Unit,
        private val onShowInFolder: (FileItem) -> Unit,
        private val onShare: (FileItem) -> Unit,
        private val onCopyPath: (FileItem) -> Unit,
        private val onProperties: (FileItem) -> Unit
    ) : RecyclerView.Adapter<RecentAdapter.ViewHolder>() {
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
            val ext = file.path.fileName?.toString()?.substringAfterLast('.', "")
                ?.uppercase()?.takeIf { it.isNotEmpty() && it != file.name.uppercase() }
            val size = file.attributes.fileSize.formatHumanReadable(context)
            val timeAgo = DateUtils.getRelativeTimeSpanString(
                file.attributes.lastModifiedTime().toMillis(),
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE
            )
            binding.subtitleText.text = listOfNotNull(ext, size, timeAgo).joinToString(" · ")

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
                    inflate(R.menu.home_recent_item)
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            R.id.action_open_with -> {
                                onOpenWith(file)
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
                            R.id.action_copy_path -> {
                                onCopyPath(file)
                                true
                            }
                            R.id.action_properties -> {
                                onProperties(file)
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

    private class CategoryGridAdapter(
        private val onClick: (HomeFileCategory) -> Unit
    ) : RecyclerView.Adapter<CategoryGridAdapter.ViewHolder>() {
        private val categories = HomeFileCategory.entries
        private var counts: Map<HomeFileCategory, Int> = emptyMap()

        fun updateCounts(newCounts: Map<HomeFileCategory, Int>) {
            counts = newCounts
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder = ViewHolder(
            HomeCategoryItemBinding.inflate(parent.context.layoutInflater, parent, false)
        )

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val category = categories[position]
            val binding = holder.binding
            val context = binding.root.context
            binding.iconImage.setImageResource(category.iconRes)
            binding.titleText.setText(category.labelRes)
            val count = counts[category]
            binding.countText.text = if (count != null) {
                context.resources.getQuantityString(R.plurals.file_item_directory_count, count, count)
            } else {
                ""
            }
            binding.cardView.setOnClickListener {
                it.performTickHaptic()
                onClick(category)
            }
        }

        override fun getItemCount(): Int = categories.size

        class ViewHolder(val binding: HomeCategoryItemBinding) :
            RecyclerView.ViewHolder(binding.root)
    }

    interface Host {
        fun openDrawer()
        fun openBrowseAt(path: Path, expandSearch: Boolean = false)
        fun openDualPanel(path: Path?)
    }

    companion object {
        private const val RECENT_COLLAPSED_LIMIT = 6
    }
}
