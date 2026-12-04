/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.filejob

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.os.Parcel
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parceler
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import com.lightning.files.R
import com.lightning.files.compat.requireViewByIdCompat
import com.lightning.files.databinding.FileJobErrorDialogViewBinding
import com.lightning.files.provider.common.PosixFileStore
import com.lightning.files.settings.Settings
import com.lightning.files.settings.SettingsActivity
import com.lightning.files.util.ActionState
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.ParcelableParceler
import com.lightning.files.util.ParcelableState
import com.lightning.files.util.RemoteCallback
import com.lightning.files.util.args
import com.lightning.files.util.createIntent
import com.lightning.files.util.finish
import com.lightning.files.util.getArgs
import com.lightning.files.util.getState
import com.lightning.files.util.isReady
import com.lightning.files.util.isRunning
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.putArgs
import com.lightning.files.util.putState
import com.lightning.files.util.readParcelable
import com.lightning.files.util.showToast
import com.lightning.files.util.startActivitySafe
import com.lightning.files.util.valueCompat
import com.lightning.files.util.viewModels

class FileJobErrorDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    private val viewModel by viewModels { { FileJobErrorViewModel() } }

    private lateinit var binding: FileJobErrorDialogViewBinding

    private var isListenerNotified = false

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putState(State(binding.allCheck.isChecked))
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val readOnlyStore = args.readOnlyFileStore
        val mountRwEnabled = Settings.MOUNT_ROOT_READ_WRITE.valueCompat
        val baseMessage = if (readOnlyStore != null) {
            args.message.toString().substringBefore('\n')
        } else {
            args.message
        }
        val message = if (readOnlyStore != null && !mountRwEnabled) {
            val prompt = getString(
                R.string.file_job_remount_enable_setting_message,
                readOnlyStore.name()
            )
            "$baseMessage\n\n$prompt"
        } else {
            baseMessage
        }
        return MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(args.title)
            .setMessage(message)
            .apply {
                binding = FileJobErrorDialogViewBinding.inflate(context.layoutInflater)
                val hasReadOnlyFileStore = readOnlyStore != null
                binding.remountButton.isVisible = hasReadOnlyFileStore
                if (hasReadOnlyFileStore) {
                    updateRemountButton()
                    binding.remountButton.setOnClickListener { onRemountOrSettingsClick() }
                }
                binding.allSpace.isVisible = !hasReadOnlyFileStore && args.showAll
                binding.allCheck.isVisible = args.showAll
                if (savedInstanceState != null) {
                    binding.allCheck.isChecked = savedInstanceState.getState<State>().isAllChecked
                }

                if (hasReadOnlyFileStore) {
                    lifecycleScope.launchWhenStarted {
                        launch { viewModel.remountState.collect { onRemountStateChanged(it) } }
                    }
                }
            }
            .setPositiveButton(args.positiveButtonText, ::onDialogButtonClick)
            .setNegativeButton(args.negativeButtonText, ::onDialogButtonClick)
            .setNeutralButton(args.neutralButtonText, ::onDialogButtonClick)
            .create()
            .apply { setCanceledOnTouchOutside(false) }
    }

    override fun onResume() {
        super.onResume()
        if (args.readOnlyFileStore != null) {
            updateRemountButton()
        }
    }

    private fun onRemountOrSettingsClick() {
        if (!Settings.MOUNT_ROOT_READ_WRITE.valueCompat) {
            startActivitySafe(
                SettingsActivity::class.createIntent().putArgs(
                    SettingsActivity.Args(
                        openCategoryXmlRes = R.xml.settings_storage_browsing,
                        openCategoryTitle = getString(R.string.settings_category_storage_browsing),
                        highlightPreferenceKey = getString(R.string.pref_key_mount_root_read_write)
                    )
                )
            )
            return
        }
        remount()
    }

    private fun remount() {
        if (!viewModel.remountState.value.isReady || !args.readOnlyFileStore!!.isReadOnly) {
            return
        }
        viewModel.remount(args.readOnlyFileStore!!)
    }

    private fun onRemountStateChanged(state: ActionState<PosixFileStore, Unit>) {
        when (state) {
            is ActionState.Ready, is ActionState.Running -> updateRemountButton()
            is ActionState.Success -> viewModel.finishRemounting()
            is ActionState.Error -> {
                val throwable = state.throwable
                throwable.printStackTrace()
                showToast(throwable.toString())
                viewModel.finishRemounting()
            }
        }
    }

    private fun updateRemountButton() {
        if (!Settings.MOUNT_ROOT_READ_WRITE.valueCompat) {
            binding.remountButton.setText(R.string.file_job_remount_open_settings)
            return
        }
        val textRes = when {
            viewModel.remountState.value.isRunning -> R.string.file_job_remount_loading_format
            args.readOnlyFileStore!!.isReadOnly -> R.string.file_job_remount_format
            else -> R.string.file_job_remount_success_format
        }
        binding.remountButton.text = getString(textRes, args.readOnlyFileStore!!.name())
    }

    private fun onDialogButtonClick(dialog: DialogInterface, which: Int) {
        val action = when (which) {
            DialogInterface.BUTTON_POSITIVE -> FileJobErrorAction.POSITIVE
            DialogInterface.BUTTON_NEGATIVE -> FileJobErrorAction.NEGATIVE
            DialogInterface.BUTTON_NEUTRAL -> FileJobErrorAction.NEUTRAL
            else -> throw AssertionError(which)
        }
        notifyListenerOnce(action, args.showAll && binding.allCheck.isChecked)
        finish()
    }

    override fun onStart() {
        super.onStart()

        if (binding.root.parent == null) {
            val dialog = requireDialog() as AlertDialog
            val scrollView = dialog.requireViewByIdCompat<NestedScrollView>(R.id.scrollView)
            val linearLayout = scrollView.getChildAt(0) as LinearLayout
            linearLayout.addView(binding.root)
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)

        notifyListenerOnce(FileJobErrorAction.CANCELED, false)
        finish()
    }

    fun onFinish() {
        notifyListenerOnce(FileJobErrorAction.CANCELED, false)
    }

    private fun notifyListenerOnce(action: FileJobErrorAction, isAll: Boolean) {
        if (isListenerNotified) {
            return
        }
        args.listener(action, isAll)
        isListenerNotified = true
    }

    @Parcelize
    class Args(
        val title: CharSequence,
        val message: CharSequence,
        val readOnlyFileStore: @WriteWith<ParcelableParceler> PosixFileStore?,
        val showAll: Boolean,
        val positiveButtonText: CharSequence?,
        val negativeButtonText: CharSequence?,
        val neutralButtonText: CharSequence?,
        val listener: @WriteWith<ListenerParceler>() (FileJobErrorAction, Boolean) -> Unit
    ) : ParcelableArgs {
        object ListenerParceler : Parceler<(FileJobErrorAction, Boolean) -> Unit> {
            override fun create(parcel: Parcel): (FileJobErrorAction, Boolean) -> Unit =
                parcel.readParcelable<RemoteCallback>()!!.let {
                    { action, isAll ->
                        it.sendResult(Bundle().putArgs(ListenerArgs(action, isAll)))
                    }
                }

            override fun ((FileJobErrorAction, Boolean) -> Unit).write(parcel: Parcel, flags: Int) {
                parcel.writeParcelable(RemoteCallback {
                    val args = it.getArgs<ListenerArgs>()
                    this(args.action, args.isAll)
                }, flags)
            }

            @Parcelize
            private class ListenerArgs(
                val action: FileJobErrorAction,
                val isAll: Boolean
            ) : ParcelableArgs
        }
    }

    @Parcelize
    private class State(
        val isAllChecked: Boolean
    ) : ParcelableState
}
