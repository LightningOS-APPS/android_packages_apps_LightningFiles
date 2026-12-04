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
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java8.nio.file.Path
import java8.nio.file.Paths
import com.lightning.files.R
import com.lightning.files.databinding.FavoritesBookmarkItemBinding
import com.lightning.files.databinding.FavoritesFragmentBinding
import com.lightning.files.databinding.HomePinnedItemBinding
import com.lightning.files.navigation.BookmarkDirectory
import com.lightning.files.navigation.EditBookmarkDirectoryDialogActivity
import com.lightning.files.navigation.EditBookmarkDirectoryDialogFragment
import com.lightning.files.navigation.PinnedDirectories
import com.lightning.files.navigation.getExternalStorageDirectory
import com.lightning.files.settings.BookmarkDirectoryListActivity
import com.lightning.files.settings.Settings
import com.lightning.files.util.createIntent
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.putArgs
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe

class FavoritesFragment : Fragment() {
    private lateinit var binding: FavoritesFragmentBinding
    private lateinit var bookmarksAdapter: BookmarksAdapter

    private val host: HomeFragment.Host?
        get() = (parentFragment as? HomeFragment.Host) ?: (activity as? HomeFragment.Host)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        FavoritesFragmentBinding.inflate(inflater, container, false)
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
        binding.manageBookmarksButton.setOnClickListener {
            it.performTickHaptic()
            startActivitySafe(BookmarkDirectoryListActivity::class.createIntent())
        }

        val categories = listOf(
            CategoryItem(
                getString(R.string.navigation_standard_directory_downloads),
                R.drawable.download_icon_white_24dp,
                Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_DOWNLOADS))
            ),
            CategoryItem(
                getString(R.string.navigation_standard_directory_dcim),
                R.drawable.camera_icon_white_24dp,
                Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_DCIM))
            ),
            CategoryItem(
                getString(R.string.navigation_standard_directory_pictures),
                R.drawable.image_icon_white_24dp,
                Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_PICTURES))
            ),
            CategoryItem(
                getString(R.string.navigation_standard_directory_movies),
                R.drawable.video_icon_white_24dp,
                Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_MOVIES))
            ),
            CategoryItem(
                getString(R.string.navigation_standard_directory_music),
                R.drawable.audio_icon_white_24dp,
                Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_MUSIC))
            ),
            CategoryItem(
                getString(R.string.navigation_standard_directory_documents),
                R.drawable.document_icon_white_24dp,
                Paths.get(getExternalStorageDirectory(Environment.DIRECTORY_DOCUMENTS))
            )
        )
        binding.categoriesRecyclerView.layoutManager = GridLayoutManager(requireContext(), 3)
        binding.categoriesRecyclerView.adapter = CategoryAdapter(
            items = categories,
            onClick = { item -> host?.openBrowseAt(item.path) },
            onLongClick = { anchor, item -> showFolderPinMenu(anchor, item.path, item.title) }
        )

        bookmarksAdapter = BookmarksAdapter(
            onClick = { bookmark -> host?.openBrowseAt(bookmark.path) },
            onLongClick = { anchor, bookmark -> showBookmarkMenu(anchor, bookmark) }
        )
        binding.bookmarksRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.bookmarksRecyclerView.adapter = bookmarksAdapter

        Settings.BOOKMARK_DIRECTORIES.observe(viewLifecycleOwner) { bookmarks ->
            bookmarksAdapter.submitList(bookmarks)
            binding.bookmarksEmptyText.isVisible = bookmarks.isEmpty()
        }
    }

    private fun showFolderPinMenu(anchor: View, path: Path, name: String) {
        val context = requireContext()
        PopupMenu(context, anchor).apply {
            inflate(R.menu.favorites_folder_item)
            menu.findItem(R.id.action_pin_toggle).setTitle(
                if (PinnedDirectories.isPinned(path)) {
                    R.string.file_item_action_unpin_from_home
                } else {
                    R.string.file_item_action_pin_to_home
                }
            )
            menu.findItem(R.id.action_edit_bookmark).isVisible = false
            setOnMenuItemClickListener { menuItem ->
                when (menuItem.itemId) {
                    R.id.action_pin_toggle -> {
                        val pinned = PinnedDirectories.toggle(path, name)
                        context.showToast(
                            if (pinned) R.string.file_pin_to_home_success
                            else R.string.file_unpin_from_home_success
                        )
                        true
                    }
                    else -> false
                }
            }
        }.show()
    }

    private fun showBookmarkMenu(anchor: View, bookmark: BookmarkDirectory) {
        val context = requireContext()
        PopupMenu(context, anchor).apply {
            inflate(R.menu.favorites_folder_item)
            menu.findItem(R.id.action_pin_toggle).setTitle(
                if (PinnedDirectories.isPinned(bookmark.path)) {
                    R.string.file_item_action_unpin_from_home
                } else {
                    R.string.file_item_action_pin_to_home
                }
            )
            setOnMenuItemClickListener { menuItem ->
                when (menuItem.itemId) {
                    R.id.action_pin_toggle -> {
                        val pinned = PinnedDirectories.toggle(bookmark.path, bookmark.name)
                        context.showToast(
                            if (pinned) R.string.file_pin_to_home_success
                            else R.string.file_unpin_from_home_success
                        )
                        true
                    }
                    R.id.action_edit_bookmark -> {
                        startActivitySafe(
                            EditBookmarkDirectoryDialogActivity::class.createIntent()
                                .putArgs(EditBookmarkDirectoryDialogFragment.Args(bookmark))
                        )
                        true
                    }
                    else -> false
                }
            }
        }.show()
    }

    private data class CategoryItem(
        val title: String,
        val iconRes: Int,
        val path: Path
    )

    private class CategoryAdapter(
        private val items: List<CategoryItem>,
        private val onClick: (CategoryItem) -> Unit,
        private val onLongClick: (View, CategoryItem) -> Unit
    ) : RecyclerView.Adapter<CategoryAdapter.ViewHolder>() {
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

    private class BookmarksAdapter(
        private val onClick: (BookmarkDirectory) -> Unit,
        private val onLongClick: (View, BookmarkDirectory) -> Unit
    ) : RecyclerView.Adapter<BookmarksAdapter.ViewHolder>() {
        private var items: List<BookmarkDirectory> = emptyList()

        fun submitList(newItems: List<BookmarkDirectory>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(
                FavoritesBookmarkItemBinding.inflate(parent.context.layoutInflater, parent, false)
            )

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.binding.iconImage.setImageResource(R.drawable.directory_icon_white_24dp)
            holder.binding.titleText.text = item.name
            holder.binding.subtitleText.text = item.path.toString()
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

        class ViewHolder(val binding: FavoritesBookmarkItemBinding) :
            RecyclerView.ViewHolder(binding.root)
    }
}
