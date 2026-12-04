/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.filelist

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.getQuantityString
import com.lightning.files.util.putArgs
import com.lightning.files.util.show

class ConfirmDeleteFilesDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    private val listener: Listener
        get() = requireParentFragment() as Listener

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val files = args.files
        val useRecycleBin = files.any { com.lightning.files.recyclebin.RecycleBinManager.canTrash(it.path) }
        val message = if (files.size == 1) {
            val file = files.single()
            val messageRes = if (useRecycleBin) {
                if (file.attributesNoFollowLinks.isDirectory) {
                    R.string.file_trash_message_directory_format
                } else {
                    R.string.file_trash_message_file_format
                }
            } else {
                if (file.attributesNoFollowLinks.isDirectory) {
                    R.string.file_delete_message_directory_format
                } else {
                    R.string.file_delete_message_file_format
                }
            }
            getString(messageRes, file.name)
        } else {
            val allDirectories = files.all { it.attributesNoFollowLinks.isDirectory }
            val allFiles = files.none { it.attributesNoFollowLinks.isDirectory }
            val messageRes = if (useRecycleBin) {
                when {
                    allDirectories -> R.plurals.file_trash_message_multiple_directories_format
                    allFiles -> R.plurals.file_trash_message_multiple_files_format
                    else -> R.plurals.file_trash_message_multiple_mixed_format
                }
            } else {
                when {
                    allDirectories -> R.plurals.file_delete_message_multiple_directories_format
                    allFiles -> R.plurals.file_delete_message_multiple_files_format
                    else -> R.plurals.file_delete_message_multiple_mixed_format
                }
            }
            getQuantityString(messageRes, files.size, files.size)
        }
        val builder = MaterialAlertDialogBuilder(requireContext(), theme)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
        if (useRecycleBin) {
            builder.setPositiveButton(R.string.recycle_bin_move_action) { _, _ -> listener.deleteFiles(files) }
            if (com.lightning.files.recyclebin.RecycleBinManager.deleteAction() == "ask") {
                builder.setNeutralButton(R.string.recycle_bin_delete_permanently_action) { _, _ ->
                    listener.deleteFilesPermanently(files)
                }
            }
        } else {
            builder.setPositiveButton(android.R.string.ok) { _, _ -> listener.deleteFiles(files) }
        }
        return builder.create()
    }

    companion object {
        fun show(files: FileItemSet, fragment: Fragment) {
            ConfirmDeleteFilesDialogFragment().putArgs(Args(files)).show(fragment)
        }
    }

    @Parcelize
    class Args(val files: FileItemSet) : ParcelableArgs

    interface Listener {
        fun deleteFiles(files: FileItemSet)
        fun deleteFilesPermanently(files: FileItemSet)
    }
}
