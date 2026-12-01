/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * Copyright (c) 2026 LightningOS
 * All Rights Reserved.
 */

package me.zhanghai.android.files.fileproperties.permission

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SetModeDialogBinding
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.provider.common.PosixFileAttributes
import me.zhanghai.android.files.provider.common.PosixFileModeBit
import me.zhanghai.android.files.provider.common.toInt
import me.zhanghai.android.files.provider.common.toModeString
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.getStringArray
import me.zhanghai.android.files.util.layoutInflater
import me.zhanghai.android.files.util.performTickHaptic
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.show
import me.zhanghai.android.files.util.viewModels

class SetModeDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    private val viewModel by viewModels { { SetModeViewModel(argsMode) } }

    private lateinit var binding: SetModeDialogBinding

    private lateinit var chipBindings: List<Pair<Chip, PosixFileModeBit>>

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.file_properties_permission_set_mode_title)
            .apply {
                binding = SetModeDialogBinding.inflate(context.layoutInflater)
                val isDirectory = args.file.attributes.isDirectory
                val normalModeBitNames = getStringArray(
                    if (isDirectory) {
                        R.array.file_properties_permission_set_mode_normal_mode_bits_directory
                    } else {
                        R.array.file_properties_permission_set_mode_normal_mode_bits_file
                    }
                )
                val specialModeBitNames = getStringArray(
                    R.array.file_properties_permission_set_mode_special_mode_bits
                )

                val ownerChips = listOf(
                    binding.ownerReadChip,
                    binding.ownerWriteChip,
                    binding.ownerExecuteChip
                )
                val groupChips = listOf(
                    binding.groupReadChip,
                    binding.groupWriteChip,
                    binding.groupExecuteChip
                )
                val othersChips = listOf(
                    binding.othersReadChip,
                    binding.othersWriteChip,
                    binding.othersExecuteChip
                )
                val specialChips = listOf(
                    binding.specialSetUidChip,
                    binding.specialSetGidChip,
                    binding.specialStickyChip
                )

                ownerChips.forEachIndexed { index, chip -> chip.text = normalModeBitNames[index] }
                groupChips.forEachIndexed { index, chip -> chip.text = normalModeBitNames[index] }
                othersChips.forEachIndexed { index, chip -> chip.text = normalModeBitNames[index] }
                specialChips.forEachIndexed { index, chip -> chip.text = specialModeBitNames[index] }

                chipBindings = buildList {
                    ownerChips.forEachIndexed { index, chip -> add(chip to OWNER_MODE_BITS[index]) }
                    groupChips.forEachIndexed { index, chip -> add(chip to GROUP_MODE_BITS[index]) }
                    othersChips.forEachIndexed { index, chip -> add(chip to OTHERS_MODE_BITS[index]) }
                    specialChips.forEachIndexed { index, chip -> add(chip to SPECIAL_MODE_BITS[index]) }
                }

                chipBindings.forEach { (chip, bit) ->
                    chip.setOnClickListener {
                        it.performTickHaptic()
                        viewModel.toggleModeBit(bit)
                    }
                }

                binding.recursiveCheck.isVisible = isDirectory
                binding.recursiveCheck.setOnCheckedChangeListener { _, isChecked ->
                    binding.uppercaseXCheck.isEnabled = isChecked
                }
                binding.uppercaseXCheck.isVisible = isDirectory
                if (savedInstanceState == null) {
                    binding.uppercaseXCheck.isEnabled = false
                    binding.uppercaseXCheck.isChecked = true
                }
                setView(binding.root)

                viewModel.modeLiveData.observe(this@SetModeDialogFragment) { onModeChanged(it) }
            }
            .setPositiveButton(android.R.string.ok) { _, _ -> setMode() }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

    private fun onModeChanged(mode: Set<PosixFileModeBit>) {
        binding.modePreviewText.text = getString(
            R.string.file_properties_permission_mode_format,
            mode.toModeString(),
            mode.toInt()
        )
        chipBindings.forEach { (chip, bit) ->
            chip.isChecked = bit in mode
        }
    }

    private fun setMode() {
        val mode = viewModel.mode
        val recursive = binding.recursiveCheck.isChecked
        if (!recursive) {
            if (mode == argsMode) {
                return
            }
        }
        val uppercaseX = binding.uppercaseXCheck.isChecked
        FileJobService.setMode(args.file.path, mode, recursive, uppercaseX, requireContext())
    }

    private val argsMode: Set<PosixFileModeBit>
        get() {
            val attributes = args.file.attributes as PosixFileAttributes
            return attributes.mode()!!
        }

    companion object {
        private val OWNER_MODE_BITS = listOf(
            PosixFileModeBit.OWNER_READ,
            PosixFileModeBit.OWNER_WRITE,
            PosixFileModeBit.OWNER_EXECUTE
        )
        private val GROUP_MODE_BITS = listOf(
            PosixFileModeBit.GROUP_READ,
            PosixFileModeBit.GROUP_WRITE,
            PosixFileModeBit.GROUP_EXECUTE
        )
        private val OTHERS_MODE_BITS = listOf(
            PosixFileModeBit.OTHERS_READ,
            PosixFileModeBit.OTHERS_WRITE,
            PosixFileModeBit.OTHERS_EXECUTE
        )
        private val SPECIAL_MODE_BITS = listOf(
            PosixFileModeBit.SET_USER_ID,
            PosixFileModeBit.SET_GROUP_ID,
            PosixFileModeBit.STICKY
        )

        fun show(file: FileItem, fragment: Fragment) {
            SetModeDialogFragment().putArgs(Args(file)).show(fragment)
        }
    }

    @Parcelize
    class Args(val file: FileItem) : ParcelableArgs
}
