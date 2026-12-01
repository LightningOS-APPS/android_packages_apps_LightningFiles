/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.fileproperties.permission

import android.os.Bundle
import com.lightning.files.R
import com.lightning.files.file.FileItem
import com.lightning.files.fileproperties.FilePropertiesFileViewModel
import com.lightning.files.fileproperties.FilePropertiesTabFragment
import com.lightning.files.provider.common.PosixFileAttributes
import com.lightning.files.provider.common.PosixPrincipal
import com.lightning.files.provider.common.toInt
import com.lightning.files.provider.common.toModeString
import com.lightning.files.util.Stateful
import com.lightning.files.util.viewModels

class FilePropertiesPermissionTabFragment : FilePropertiesTabFragment() {
    private val viewModel by viewModels<FilePropertiesFileViewModel>({ requireParentFragment() })

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        viewModel.fileLiveData.observe(viewLifecycleOwner) { onFileChanged(it) }
    }

    override fun refresh() {
        viewModel.reload()
    }

    private fun onFileChanged(stateful: Stateful<FileItem>) {
        bindView(stateful) { file ->
            val attributes = file.attributes as PosixFileAttributes
            val owner = attributes.owner()
            addItemView(
                R.string.file_properties_permission_owner, getPrincipalText(owner), owner?.let {
                    { SetOwnerDialogFragment.show(file, this@FilePropertiesPermissionTabFragment) }
                }
            )
            val group = attributes.group()
            addItemView(
                R.string.file_properties_permission_group, getPrincipalText(group), group?.let {
                    { SetGroupDialogFragment.show(file, this@FilePropertiesPermissionTabFragment) }
                }
            )
            val mode = attributes.mode()
            addItemView(
                R.string.file_properties_permission_mode, if (mode != null) {
                    val modeString = mode.toModeString()
                    val summary = getString(
                        R.string.file_properties_permission_mode_format, modeString,
                        mode.toInt()
                    )
                    if (modeString.length >= 9) {
                        val ownerBits = modeString.substring(0, 3)
                        val groupBits = modeString.substring(3, 6)
                        val othersBits = modeString.substring(6, 9)
                        "$summary\n${getString(R.string.file_properties_permission_owner)}: $ownerBits  •  " +
                            "${getString(R.string.file_properties_permission_group)}: $groupBits  •  " +
                            "${getString(R.string.file_properties_permission_set_mode_others)}: $othersBits"
                    } else {
                        summary
                    }
                } else {
                    getString(R.string.unknown)
                }, if (mode != null && !attributes.isSymbolicLink) {
                    { SetModeDialogFragment.show(file, this@FilePropertiesPermissionTabFragment) }
                } else {
                    null
                }
            )
            val seLinuxContext = attributes.seLinuxContext()
            if (seLinuxContext != null) {
                addItemView(
                    R.string.file_properties_permission_selinux_context,
                    if (seLinuxContext.isNotEmpty()) {
                        seLinuxContext.toString()
                    } else {
                        getString(R.string.empty_placeholder)
                    }
                ) {
                    SetSeLinuxContextDialogFragment.show(
                        file, this@FilePropertiesPermissionTabFragment
                    )
                }
            }
        }
    }

    private fun getPrincipalText(principal: PosixPrincipal?) =
        if (principal != null) {
            if (principal.name != null) {
                getString(
                    R.string.file_properties_permission_principal_format, principal.name,
                    principal.id
                )
            } else {
                principal.id.toString()
            }
        } else {
            getString(R.string.unknown)
        }

    companion object {
        fun isAvailable(file: FileItem): Boolean {
            val attributes = file.attributes
            return attributes is PosixFileAttributes && (attributes.owner() != null
                || attributes.group() != null || attributes.mode() != null
                || attributes.seLinuxContext() != null)
        }
    }
}
