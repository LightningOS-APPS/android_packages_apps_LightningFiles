/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.recyclebin

import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lightning.files.R
import com.lightning.files.app.AppActivity
import com.lightning.files.databinding.RecycleBinActivityBinding
import com.lightning.files.databinding.RecycleBinItemBinding
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class RecycleBinActivity : AppActivity() {

    private lateinit var binding: RecycleBinActivityBinding
    private val items = mutableListOf<RecycleBinItem>()
    private lateinit var adapter: RecycleBinAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = RecycleBinActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.appBarLayout) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
            v.updatePadding(top = top)
            insets
        }
        val initialBottom = binding.recyclerView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.recyclerView) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.updatePadding(bottom = initialBottom + bottom)
            insets
        }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.emptyButton.setOnClickListener { confirmEmptyAll() }

        adapter = RecycleBinAdapter()
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        reloadItems()
    }

    private fun reloadItems() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                RecycleBinManager.listItems(this@RecycleBinActivity)
            }
            items.clear()
            items.addAll(loaded)
            adapter.notifyDataSetChanged()
            binding.emptyView.isVisible = items.isEmpty()
            binding.emptyButton.isEnabled = items.isNotEmpty()
        }
    }

    private fun confirmEmptyAll() {
        if (items.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.recycle_bin_empty_confirm_title)
            .setMessage(R.string.recycle_bin_empty_confirm_message)
            .setPositiveButton(R.string.recycle_bin_empty_action) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        RecycleBinManager.emptyAll(this@RecycleBinActivity)
                    }
                    showToast(R.string.recycle_bin_emptied)
                    reloadItems()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun formatRemaining(deletedAt: Long): String {
        val hours = RecycleBinManager.retentionHours()
        if (hours <= 0L) return getString(R.string.recycle_bin_time_kept)
        val expiresAt = deletedAt + hours * 3_600_000L
        val remainingMs = (expiresAt - System.currentTimeMillis()).coerceAtLeast(0L)
        val totalMinutes = remainingMs / 60_000L
        val totalHours = totalMinutes / 60L
        return when {
            totalHours >= 48L -> getString(R.string.recycle_bin_time_left_days_format, totalHours / 24L)
            totalHours >= 1L -> getString(R.string.recycle_bin_time_left_hours_format, totalHours)
            else -> getString(R.string.recycle_bin_time_left_minutes_format, totalMinutes.coerceAtLeast(1L))
        }
    }

    private inner class RecycleBinAdapter : RecyclerView.Adapter<RecycleBinAdapter.ViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(RecycleBinItemBinding.inflate(parent.context.layoutInflater, parent, false))

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val b = holder.binding
            b.nameText.text = item.name
            b.pathText.text = File(item.originalPath).parent ?: item.originalPath
            val sizeText = Formatter.formatShortFileSize(this@RecycleBinActivity, item.size)
            val remainingText = formatRemaining(item.deletedAt)
            b.metaText.text = "$sizeText · $remainingText"
            b.iconView.setImageResource(
                if (item.isDirectory) {
                    R.drawable.directory_icon_white_24dp
                } else {
                    R.drawable.restore_from_trash_icon_24dp
                }
            )
            b.restoreButton.setOnClickListener {
                it.performConfirmHaptic()
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { RecycleBinManager.restore(item, this@RecycleBinActivity) }
                    }
                    result.onSuccess {
                        showToast(getString(R.string.recycle_bin_restored_format, item.name))
                        reloadItems()
                    }.onFailure { err ->
                        showToast(err.message ?: "Restore failed")
                    }
                }
            }
            b.deleteButton.setOnClickListener {
                it.performTickHaptic()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        RecycleBinManager.deletePermanently(item, this@RecycleBinActivity)
                    }
                    showToast(getString(R.string.recycle_bin_deleted_format, item.name))
                    reloadItems()
                }
            }
        }

        override fun getItemCount(): Int = items.size

        inner class ViewHolder(val binding: RecycleBinItemBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
