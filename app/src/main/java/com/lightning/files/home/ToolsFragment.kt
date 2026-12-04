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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java8.nio.file.Path
import com.lightning.files.R
import com.lightning.files.about.AboutActivity
import com.lightning.files.databinding.FavoritesBookmarkItemBinding
import com.lightning.files.databinding.ToolsFragmentBinding
import com.lightning.files.ftpserver.FtpServerActivity
import com.lightning.files.ftpserver.FtpServerService
import com.lightning.files.recyclebin.RecycleBinActivity
import com.lightning.files.recyclebin.RecycleBinManager
import com.lightning.files.settings.Settings
import com.lightning.files.settings.SettingsActivity
import com.lightning.files.storage.AddStorageDialogActivity
import com.lightning.files.storage.Storage
import com.lightning.files.storage.StorageListActivity
import com.lightning.files.util.createIntent
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.startActivitySafe

class ToolsFragment : Fragment() {
    private lateinit var binding: ToolsFragmentBinding
    private lateinit var storagesAdapter: StoragesAdapter

    private val host: HomeFragment.Host?
        get() = (parentFragment as? HomeFragment.Host) ?: (activity as? HomeFragment.Host)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        ToolsFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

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

        binding.menuButton.setOnClickListener {
            it.performTickHaptic()
            host?.openDrawer()
        }
        binding.dualPanelRow.setOnClickListener {
            it.performConfirmHaptic()
            host?.openDualPanel(null)
        }
        binding.ftpServerRow.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(FtpServerActivity::class.createIntent())
        }
        binding.recycleBinRow.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(RecycleBinActivity::class.createIntent())
        }
        binding.addStorageButton.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(AddStorageDialogActivity::class.createIntent())
        }
        binding.manageStoragesButton.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(StorageListActivity::class.createIntent())
        }
        binding.settingsRow.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(SettingsActivity::class.createIntent())
        }
        binding.aboutRow.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(AboutActivity::class.createIntent())
        }

        storagesAdapter = StoragesAdapter(
            onClick = { storage ->
                val path: Path? = storage.path
                if (path != null) {
                    host?.openBrowseAt(path)
                } else {
                    val intent: Intent? = storage.createIntent()
                    if (intent != null) {
                        startActivitySafe(intent)
                    }
                }
            },
            onLongClick = { storage ->
                startActivitySafe(storage.createEditIntent())
            }
        )
        binding.storagesRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.storagesRecyclerView.adapter = storagesAdapter

        Settings.STORAGES.observe(viewLifecycleOwner) { storages ->
            storagesAdapter.submitList(storages.filter { it.isVisible })
        }
        FtpServerService.stateLiveData.observe(viewLifecycleOwner) { state ->
            binding.ftpSummaryText.setText(
                if (state == FtpServerService.State.RUNNING) {
                    R.string.tools_ftp_summary_running
                } else {
                    R.string.tools_ftp_summary_idle
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        val count = RecycleBinManager.countItems(requireContext())
        binding.recycleBinSummaryText.text = if (count == 0) {
            getString(R.string.recycle_bin_item_count_zero)
        } else {
            resources.getQuantityString(R.plurals.recycle_bin_item_count, count, count)
        }
    }

    private class StoragesAdapter(
        private val onClick: (Storage) -> Unit,
        private val onLongClick: (Storage) -> Unit
    ) : RecyclerView.Adapter<StoragesAdapter.ViewHolder>() {
        private var items: List<Storage> = emptyList()

        fun submitList(newItems: List<Storage>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(
                FavoritesBookmarkItemBinding.inflate(parent.context.layoutInflater, parent, false)
            )

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val storage = items[position]
            val context = holder.binding.root.context
            holder.binding.iconImage.setImageResource(storage.iconRes)
            holder.binding.titleText.text = storage.getName(context)
            holder.binding.subtitleText.text = storage.linuxPath ?: storage.path?.toString().orEmpty()
            holder.binding.cardView.setOnClickListener {
                it.performTickHaptic()
                onClick(storage)
            }
            holder.binding.cardView.setOnLongClickListener {
                it.performTickHaptic()
                onLongClick(storage)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(val binding: FavoritesBookmarkItemBinding) :
            RecyclerView.ViewHolder(binding.root)
    }
}
