/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.filelist

import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import java8.nio.file.Path
import me.zhanghai.android.fastscroll.PopupTextProvider
import com.lightning.files.R
import com.lightning.files.coil.AppIconPackageName
import com.lightning.files.compat.foregroundCompat
import com.lightning.files.compat.getDrawableCompat
import com.lightning.files.compat.isSingleLineCompat
import com.lightning.files.databinding.FileItemGridBinding
import com.lightning.files.databinding.FileItemListBinding
import com.lightning.files.file.FileItem
import com.lightning.files.file.fileSize
import com.lightning.files.file.formatShort
import com.lightning.files.file.iconRes
import com.lightning.files.file.isApk
import com.lightning.files.navigation.PinnedDirectories
import com.lightning.files.provider.archive.isArchivePath
import com.lightning.files.provider.common.isEncrypted
import com.lightning.files.settings.Settings
import com.lightning.files.ui.AnimatedListAdapter
import com.lightning.files.ui.CheckableForegroundLinearLayout
import com.lightning.files.ui.CheckableItemBackground
import com.lightning.files.util.dpToDimensionPixelSize
import com.lightning.files.util.isMaterial3Theme
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.valueCompat
import java8.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class FileListAdapter(
    private val listener: Listener
) : AnimatedListAdapter<FileItem, FileListAdapter.ViewHolder>(CALLBACK), PopupTextProvider {
    private var isSearching = false

    private lateinit var _viewType: FileViewType
    var viewType: FileViewType
        get() = _viewType
        set(value) {
            _viewType = value
            if (!isSearching) {
                super.replace(list, true)
            }
        }

    private lateinit var _sortOptions: FileSortOptions
    var sortOptions: FileSortOptions
        get() = _sortOptions
        set(value) {
            _sortOptions = value
            if (!isSearching) {
                val sortedList = list.sortedWith(value.createComparator())
                super.replace(sortedList, true)
                rebuildFilePositionMap()
            }
        }

    var isCompactMode = false

    var pickOptions: PickOptions? = null
        set(value) {
            field = value
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_CHANGED)
        }

    private val selectedFiles = fileItemSetOf()

    private val filePositionMap = mutableMapOf<Path, Int>()

    private val directoryItemCounts = ConcurrentHashMap<Path, Int>()
    private val pendingDirectoryCounts = ConcurrentHashMap.newKeySet<Path>()
    private var countScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        countScope.cancel()
        pendingDirectoryCounts.clear()
        countScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private lateinit var _nameEllipsize: TextUtils.TruncateAt
    var nameEllipsize: TextUtils.TruncateAt
        get() = _nameEllipsize
        set(value) {
            _nameEllipsize = value
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_CHANGED)
        }

    fun replaceSelectedFiles(files: FileItemSet) {
        val changedFiles = fileItemSetOf()
        val iterator = selectedFiles.iterator()
        while (iterator.hasNext()) {
            val file = iterator.next()
            if (file !in files) {
                iterator.remove()
                changedFiles.add(file)
            }
        }
        for (file in files) {
            if (file !in selectedFiles) {
                selectedFiles.add(file)
                changedFiles.add(file)
            }
        }
        for (file in changedFiles) {
            val position = filePositionMap[file.path]
            position?.let { notifyItemChanged(it, PAYLOAD_STATE_CHANGED) }
        }
    }

    private fun selectFile(file: FileItem) {
        if (!isFileSelectable(file)) {
            return
        }
        val selected = file in selectedFiles
        val pickOptions = pickOptions
        if (!selected && pickOptions != null && !pickOptions.allowMultiple) {
            listener.clearSelectedFiles()
        }
        listener.selectFile(file, !selected)
    }

    fun selectAllFiles() {
        val files = fileItemSetOf()
        for (index in 0..<itemCount) {
            val file = getItem(index)
            if (isFileSelectable(file)) {
                files.add(file)
            }
        }
        listener.selectFiles(files, true)
    }

    private fun isFileSelectable(file: FileItem): Boolean {
        val pickOptions = pickOptions ?: return true
        return when (pickOptions.mode) {
            PickOptions.Mode.OPEN_FILE, PickOptions.Mode.CREATE_FILE ->
                !file.attributes.isDirectory &&
                    pickOptions.mimeTypes.any { it.match(file.mimeType) }
            PickOptions.Mode.OPEN_DIRECTORY -> file.attributes.isDirectory
        }
    }

    override fun clear() {
        super.clear()

        rebuildFilePositionMap()
    }

    @Deprecated("", ReplaceWith("replaceListAndSearching(list, searching)"))
    override fun replace(list: List<FileItem>, clear: Boolean) {
        throw UnsupportedOperationException()
    }

    fun replaceListAndIsSearching(list: List<FileItem>, isSearching: Boolean) {
        val clear = this.isSearching != isSearching
        this.isSearching = isSearching
        val sortedList = if (!isSearching) list.sortedWith(sortOptions.createComparator()) else list
        super.replace(sortedList, clear)
        rebuildFilePositionMap()
    }

    private fun rebuildFilePositionMap() {
        filePositionMap.clear()
        for (index in 0..<itemCount) {
            val file = getItem(index)
            filePositionMap[file.path] = index
        }
    }

    override fun getItemViewType(position: Int): Int = viewType.ordinal

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val viewType = FileViewType.entries[viewType]
        val inflater = parent.context.layoutInflater
        val holder = when (viewType) {
            FileViewType.LIST -> ViewHolder(FileItemListBinding.inflate(inflater, parent, false))
            FileViewType.GRID -> ViewHolder(FileItemGridBinding.inflate(inflater, parent, false))
        }
        return holder.apply {
            itemLayout.apply {
                val context = context
                val isMaterial3Theme = context.isMaterial3Theme
                if (isMaterial3Theme) {
                    if (viewType == FileViewType.GRID) {
                        foregroundCompat =
                            context.getDrawableCompat(R.drawable.file_item_grid_foreground_material3)
                        background = CheckableItemBackground.createCard(
                            4f,
                            20f,
                            com.google.android.material.R.attr.colorSurfaceContainer,
                            context
                        )
                    } else {
                        foregroundCompat =
                            context.getDrawableCompat(R.drawable.file_item_list_foreground_material3)
                        background = CheckableItemBackground.createCard(
                            0f,
                            18f,
                            com.google.android.material.R.attr.colorSurfaceContainerLow,
                            context
                        )
                    }
                } else {
                    background = CheckableItemBackground.create(0f, 0f, context)
                }
            }
            thumbnailOutlineView?.apply {
                val context = context
                if (context.isMaterial3Theme) {
                    background = context.getDrawableCompat(
                        R.drawable.file_item_grid_thumbnail_outline_material3
                    )
                }
            }
            if (isCompactMode) {
                val context = holder.itemLayout.context
                holder.itemLayout.apply {
                    minimumHeight = 0
                    updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        marginStart = context.dpToDimensionPixelSize(6)
                        marginEnd = context.dpToDimensionPixelSize(6)
                    }
                    setPaddingRelative(
                        0,
                        context.dpToDimensionPixelSize(6),
                        0,
                        context.dpToDimensionPixelSize(6)
                    )
                }
                (holder.iconImage.parent as? View)?.apply {
                    val iconContainerSize = context.dpToDimensionPixelSize(34)
                    updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        width = iconContainerSize
                        height = iconContainerSize
                        marginStart = context.dpToDimensionPixelSize(8)
                        marginEnd = context.dpToDimensionPixelSize(8)
                    }
                    val pad = context.dpToDimensionPixelSize(4)
                    setPadding(pad, pad, pad, pad)
                }
                holder.nameText.textSize = 13f
                holder.descriptionText?.textSize = 11f
                holder.menuButton.apply {
                    minimumWidth = context.dpToDimensionPixelSize(32)
                    updateLayoutParams<ViewGroup.MarginLayoutParams> {
                        marginEnd = context.dpToDimensionPixelSize(2)
                    }
                }
            }
            popupMenu = PopupMenu(menuButton.context, menuButton)
                .apply { inflate(R.menu.file_item) }
            menuButton.setOnClickListener { popupMenu.show() }
        }
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        throw UnsupportedOperationException()
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: List<Any>) {
        val file = getItem(position)
        val isDirectory = file.attributes.isDirectory
        val isEnabled = isFileSelectable(file) || isDirectory
        holder.itemLayout.isEnabled = isEnabled
        holder.menuButton.isEnabled = isEnabled
        val menu = holder.popupMenu.menu
        val path = file.path
        val hasPickOptions = pickOptions != null
        val isReadOnly = path.fileSystem.isReadOnly
        menu.findItem(R.id.action_cut).isVisible = !hasPickOptions && !isReadOnly
        menu.findItem(R.id.action_copy).isVisible = !hasPickOptions
        val checked = file in selectedFiles
        holder.itemLayout.isChecked = checked
        holder.nameText.apply {
            if (isSingleLineCompat) {
                val nameEllipsize = nameEllipsize
                ellipsize = nameEllipsize
                isSelected = nameEllipsize == TextUtils.TruncateAt.MARQUEE
            }
        }
        if (payloads.isNotEmpty()) {
            return
        }
        bindViewHolderAnimation(holder)
        holder.itemLayout.apply {
            setOnClickListener {
                if (selectedFiles.isEmpty()) {
                    listener.openFile(file)
                } else {
                    it.performTickHaptic()
                    selectFile(file)
                }
            }
            setOnLongClickListener {
                it.performTickHaptic()
                if (selectedFiles.isEmpty()) {
                    selectFile(file)
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        listener.onStartDragSelection(pos)
                    }
                } else {
                    listener.openFile(file)
                }
                true
            }
        }
        holder.iconLayout.setOnClickListener {
            it.performTickHaptic()
            selectFile(file)
        }
        val iconRes = file.mimeType.iconRes
        holder.iconImage.apply {
            isVisible = true
            setImageResource(iconRes)
        }
        holder.directoryThumbnailImage?.isVisible = isDirectory
        holder.thumbnailOutlineView?.isVisible = !isDirectory
        val supportsThumbnail = file.supportsThumbnail
        val shouldLoadThumbnailIcon = supportsThumbnail && holder.thumbnailIconImage != null &&
            file.mimeType.isApk
        val attributes = file.attributes
        holder.thumbnailIconImage?.apply {
            dispose()
            isVisible = !isDirectory
            setImageResource(iconRes)
            if (shouldLoadThumbnailIcon) {
                load(path to attributes)
            }
        }
        holder.thumbnailImage.apply {
            dispose()
            setImageDrawable(null)
            val shouldLoadThumbnail = supportsThumbnail && !shouldLoadThumbnailIcon
            isVisible = shouldLoadThumbnail
            if (shouldLoadThumbnail) {
                load(path to attributes) {
                    listener { _, _ ->
                        val iconImage = holder.thumbnailIconImage ?: holder.iconImage
                        iconImage.isVisible = false
                    }
                }
            }
        }
        holder.appIconBadgeImage.apply {
            dispose()
            setImageDrawable(null)
            val appDirectoryPackageName = file.appDirectoryPackageName
            val hasAppIconBadge = appDirectoryPackageName != null
            isVisible = hasAppIconBadge
            if (hasAppIconBadge) {
                load(AppIconPackageName(appDirectoryPackageName!!))
            }
        }
        holder.badgeImage.apply {
            val badgeIconRes = if (file.attributesNoFollowLinks.isSymbolicLink) {
                if (file.isSymbolicLinkBroken) {
                    R.drawable.error_badge_icon_18dp
                } else {
                    R.drawable.symbolic_link_badge_icon_18dp
                }
            } else if (file.attributesNoFollowLinks.isEncrypted()) {
                R.drawable.encrypted_badge_icon_18dp
            } else {
                null
            }
            val hasBadge = badgeIconRes != null
            isVisible = hasBadge
            if (hasBadge) {
                setImageResource(badgeIconRes!!)
            } else {
                setImageDrawable(null)
            }
        }
        holder.nameText.text = file.name
        holder.descriptionText?.let { descriptionText ->
            val context = descriptionText.context
            if (isDirectory) {
                descriptionText.tag = path
                val cachedCount = directoryItemCounts[path]
                if (cachedCount != null) {
                    descriptionText.text = formatDirectoryDescription(context, cachedCount)
                } else {
                    descriptionText.text = null
                    if (pendingDirectoryCounts.add(path)) {
                        val showHidden =
                            com.lightning.files.settings.Settings.FILE_LIST_SHOW_HIDDEN_FILES
                                .valueCompat
                        countScope.launch {
                            val count = runCatching {
                                Files.newDirectoryStream(path).use { stream ->
                                    var total = 0
                                    for (entry in stream) {
                                        if (!showHidden &&
                                            entry.fileName?.toString()?.startsWith(".") == true
                                        ) {
                                            continue
                                        }
                                        total++
                                    }
                                    total
                                }
                            }.getOrDefault(-1)
                            directoryItemCounts[path] = count
                            pendingDirectoryCounts.remove(path)
                            withContext(Dispatchers.Main) {
                                if (descriptionText.tag == path) {
                                    descriptionText.text = formatDirectoryDescription(context, count)
                                }
                            }
                        }
                    }
                }
            } else {
                descriptionText.tag = null
                val lastModificationTime = attributes.lastModifiedTime().toInstant()
                    .formatShort(context)
                val size = attributes.fileSize.formatHumanReadable(context)
                val descriptionSeparator = context.getString(R.string.file_item_description_separator)
                descriptionText.text = listOf(lastModificationTime, size)
                    .joinToString(descriptionSeparator)
            }
        }
        val isArchivePath = path.isArchivePath
        menu.findItem(R.id.action_copy)
            .setTitle(if (isArchivePath) R.string.file_item_action_extract else R.string.copy)
        menu.findItem(R.id.action_copy_to_other_pane).isVisible =
            !isArchivePath && listener.canCopyToOtherPane
        menu.findItem(R.id.action_move_to_other_pane).isVisible =
            !isReadOnly && listener.canCopyToOtherPane
        menu.findItem(R.id.action_delete).isVisible = !isReadOnly
        menu.findItem(R.id.action_rename).isVisible = !isReadOnly
        menu.findItem(R.id.action_extract).isVisible = file.isArchiveFile
        menu.findItem(R.id.action_archive).isVisible = !isArchivePath
        menu.findItem(R.id.action_add_bookmark).isVisible = isDirectory
        menu.findItem(R.id.action_pin_to_home).apply {
            isVisible = isDirectory
            if (isDirectory) {
                setTitle(
                    if (PinnedDirectories.isPinned(path)) {
                        R.string.file_item_action_unpin_from_home
                    } else {
                        R.string.file_item_action_pin_to_home
                    }
                )
            }
        }
        holder.popupMenu.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_open_with -> {
                    listener.openFileWith(file)
                    true
                }
                R.id.action_cut -> {
                    listener.cutFile(file)
                    true
                }
                R.id.action_copy -> {
                    listener.copyFile(file)
                    true
                }
                R.id.action_copy_to_other_pane -> {
                    listener.copyFileToOtherPane(file)
                    true
                }
                R.id.action_move_to_other_pane -> {
                    listener.moveFileToOtherPane(file)
                    true
                }
                R.id.action_delete -> {
                    listener.confirmDeleteFile(file)
                    true
                }
                R.id.action_rename -> {
                    listener.showRenameFileDialog(file)
                    true
                }
                R.id.action_extract -> {
                    listener.extractFile(file)
                    true
                }
                R.id.action_archive -> {
                    listener.showCreateArchiveDialog(file)
                    true
                }
                R.id.action_share -> {
                    listener.shareFile(file)
                    true
                }
                R.id.action_copy_path -> {
                    listener.copyPath(file)
                    true
                }
                R.id.action_add_bookmark -> {
                    listener.addBookmark(file)
                    true
                }
                R.id.action_pin_to_home -> {
                    listener.togglePinToHome(file)
                    true
                }
                R.id.action_create_shortcut -> {
                    listener.createShortcut(file)
                    true
                }
                R.id.action_properties -> {
                    listener.showPropertiesDialog(file)
                    true
                }
                else -> false
            }
        }
    }

    override fun getPopupText(view: View, position: Int): CharSequence {
        val file = getItem(position)
        return when (sortOptions.by) {
            FileSortOptions.By.NAME -> file.name.take(1).uppercase(Locale.getDefault())
            FileSortOptions.By.TYPE -> file.extension.uppercase(Locale.getDefault())
            FileSortOptions.By.SIZE -> file.attributes.fileSize.formatHumanReadable(view.context)
            FileSortOptions.By.LAST_MODIFIED ->
                file.attributes.lastModifiedTime().toInstant().formatShort(view.context)
        }
    }

    companion object {
        private val PAYLOAD_STATE_CHANGED = Any()

        private val CALLBACK = object : DiffUtil.ItemCallback<FileItem>() {
            override fun areItemsTheSame(oldItem: FileItem, newItem: FileItem): Boolean =
                oldItem.path == newItem.path

            override fun areContentsTheSame(oldItem: FileItem, newItem: FileItem): Boolean =
                oldItem == newItem
        }
    }

    class ViewHolder private constructor(
        root: View,
        val itemLayout: CheckableForegroundLinearLayout,
        val iconLayout: View,
        val iconImage: ImageView,
        val directoryThumbnailImage: ImageView?,
        val thumbnailOutlineView: View?,
        val thumbnailIconImage: ImageView?,
        val thumbnailImage: ImageView,
        val appIconBadgeImage: ImageView,
        val badgeImage: ImageView,
        val nameText: TextView,
        val descriptionText: TextView?,
        val menuButton: ImageButton
    ) : RecyclerView.ViewHolder(root) {
        constructor(binding: FileItemListBinding) : this(
            binding.root,
            binding.itemLayout,
            binding.iconLayout,
            binding.iconImage,
            null,
            null,
            null,
            binding.thumbnailImage,
            binding.appIconBadgeImage,
            binding.badgeImage,
            binding.nameText,
            binding.descriptionText,
            binding.menuButton
        )

        constructor(binding: FileItemGridBinding) : this(
            binding.root,
            binding.itemLayout,
            binding.iconLayout,
            binding.iconImage,
            binding.directoryThumbnailImage,
            binding.thumbnailOutlineView,
            binding.thumbnailIconImage,
            binding.thumbnailImage,
            binding.appIconBadgeImage,
            binding.badgeImage,
            binding.nameText,
            null,
            binding.menuButton
        )

        lateinit var popupMenu: PopupMenu
    }

    interface Listener {
        fun clearSelectedFiles()
        fun selectFile(file: FileItem, selected: Boolean)
        fun selectFiles(files: FileItemSet, selected: Boolean)
        fun onStartDragSelection(position: Int) {}
        fun openFile(file: FileItem)
        fun openFileWith(file: FileItem)
        val canCopyToOtherPane: Boolean
        fun cutFile(file: FileItem)
        fun copyFile(file: FileItem)
        fun copyFileToOtherPane(file: FileItem)
        fun moveFileToOtherPane(file: FileItem)
        fun confirmDeleteFile(file: FileItem)
        fun showRenameFileDialog(file: FileItem)
        fun extractFile(file: FileItem)
        fun showCreateArchiveDialog(file: FileItem)
        fun shareFile(file: FileItem)
        fun copyPath(file: FileItem)
        fun addBookmark(file: FileItem)
        fun togglePinToHome(file: FileItem)
        fun createShortcut(file: FileItem)
        fun showPropertiesDialog(file: FileItem)
    }

    private fun formatDirectoryDescription(
        context: android.content.Context,
        count: Int
    ): String? {
        if (count < 0) return null
        return if (count == 0) {
            context.getString(R.string.file_item_directory_empty)
        } else {
            context.resources.getQuantityString(R.plurals.file_item_directory_count, count, count)
        }
    }
}
