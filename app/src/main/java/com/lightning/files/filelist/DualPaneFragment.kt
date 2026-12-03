/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.filelist

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.core.view.GravityCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.MutableLiveData
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import com.lightning.files.R
import com.lightning.files.databinding.DualPaneFragmentBinding
import com.lightning.files.navigation.NavigationFragment
import com.lightning.files.settings.Settings
import com.lightning.files.ui.DrawerLayoutOnBackPressedCallback
import com.lightning.files.ui.SpeedDialViewOnBackPressedCallback
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.ParcelableParceler
import com.lightning.files.util.addOnBackPressedCallback
import com.lightning.files.util.args
import com.lightning.files.util.extraPath
import com.lightning.files.util.performConfirmHaptic
import com.lightning.files.util.putArgs
import com.lightning.files.util.valueCompat

class DualPaneFragment : Fragment(), NavigationFragment.Listener, FileListFragment.Host {
    private val args by args<Args>()

    private lateinit var binding: DualPaneFragmentBinding
    private lateinit var navigationFragment: NavigationFragment
    private lateinit var pane0: FileListFragment
    private lateinit var pane1: FileListFragment

    private var activePaneIndex = 0
    private val activePathLiveData = MutableLiveData<Path>()

    private val host: Host?
        get() = activity as? Host

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        DualPaneFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        activePaneIndex = savedInstanceState?.getInt(STATE_ACTIVE_PANE_INDEX) ?: 0
        if (activePathLiveData.value == null) {
            activePathLiveData.value = args.pane0Path ?: Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat
        }

        if (savedInstanceState == null) {
            navigationFragment = NavigationFragment()
            val pane0Intent = Intent(args.intent).apply {
                args.pane0Path?.let { extraPath = it }
            }
            val pane1Intent = Intent(args.intent).apply {
                val secondPath = args.pane1Path ?: args.pane0Path
                secondPath?.let { extraPath = it }
            }
            pane0 = FileListFragment().putArgs(FileListFragment.Args(pane0Intent, paneIndex = 0))
            pane1 = FileListFragment().putArgs(FileListFragment.Args(pane1Intent, paneIndex = 1))
            childFragmentManager.commit {
                add(R.id.navigationFragment, navigationFragment)
                add(R.id.pane0Container, pane0)
                add(R.id.pane1Container, pane1)
            }
        } else {
            navigationFragment = childFragmentManager.findFragmentById(R.id.navigationFragment)
                as NavigationFragment
            pane0 = childFragmentManager.findFragmentById(R.id.pane0Container) as FileListFragment
            pane1 = childFragmentManager.findFragmentById(R.id.pane1Container) as FileListFragment
        }
        navigationFragment.listener = this

        binding.speedDialView.inflate(R.menu.dual_pane_speed_dial)
        binding.speedDialView.setOnActionSelectedListener {
            binding.speedDialView.performConfirmHaptic()
            when (it.id) {
                R.id.action_create_directory -> activePane.openCreateDirectoryDialogFromHost()
                R.id.action_create_file -> activePane.openCreateFileDialogFromHost()
                R.id.action_swap_panes -> swapPanes()
                R.id.action_exit_dual_pane ->
                    host?.onExitDualPaneRequested(activePane.currentPathOrNull)
            }
            binding.speedDialView.close()
            true
        }

        addOnBackPressedCallback(
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (activePane.handleBackPressed()) {
                        return
                    }
                    if (inactivePane.handleBackPressed()) {
                        return
                    }
                    isEnabled = false
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        )
        addOnBackPressedCallback(SpeedDialViewOnBackPressedCallback(binding.speedDialView))
        addOnBackPressedCallback(DrawerLayoutOnBackPressedCallback(binding.drawerLayout))

        updateActivePaneUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_ACTIVE_PANE_INDEX, activePaneIndex)
    }

    private val activePane: FileListFragment
        get() = if (activePaneIndex == 0) pane0 else pane1

    private val inactivePane: FileListFragment
        get() = if (activePaneIndex == 0) pane1 else pane0

    private fun updateActivePaneUi() {
        val isPane0Active = activePaneIndex == 0
        binding.pane0Indicator.visibility = if (isPane0Active) View.VISIBLE else View.INVISIBLE
        binding.pane1Indicator.visibility = if (!isPane0Active) View.VISIBLE else View.INVISIBLE
        pane0.setPaneActive(isPane0Active)
        pane1.setPaneActive(!isPane0Active)
        activePane.currentPathOrNull?.let { activePathLiveData.value = it }
    }

    private fun swapPanes() {
        val path0 = pane0.currentPathOrNull ?: return
        val path1 = pane1.currentPathOrNull ?: return
        if (path0 == path1) {
            return
        }
        pane0.navigateToRootFromHost(path1)
        pane1.navigateToRootFromHost(path0)
        activePane.currentPathOrNull?.let { activePathLiveData.value = it }
    }

    fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean =
        activePane.onKeyShortcut(keyCode, event)

    override val currentPath: Path
        get() = activePane.currentPathOrNull
            ?: args.pane0Path
            ?: Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat

    override fun navigateTo(path: Path) {
        activePane.navigateToFromHost(path)
        activePathLiveData.value = path
    }

    override fun navigateToRoot(path: Path) {
        activePane.navigateToRootFromHost(path)
        activePathLiveData.value = path
    }

    override fun navigateToDefaultRoot() {
        activePane.navigateToDefaultRoot()
    }

    override fun observeCurrentPath(owner: LifecycleOwner, observer: (Path) -> Unit) {
        activePathLiveData.observe(owner, observer)
    }

    override fun closeNavigationDrawer() {
        binding.drawerLayout.closeDrawer(GravityCompat.START)
    }

    override fun onPaneActivated(paneIndex: Int) {
        if (activePaneIndex == paneIndex) {
            return
        }
        activePaneIndex = paneIndex
        updateActivePaneUi()
    }

    override fun onPanePathChanged(paneIndex: Int, path: Path) {
        if (paneIndex == activePaneIndex) {
            activePathLiveData.value = path
        }
    }

    override fun onPasteStateChanged(hasPaste: Boolean) {
        if (!this::binding.isInitialized) {
            return
        }
        if (hasPaste && binding.speedDialView.isOpen) {
            binding.speedDialView.close()
        }
        binding.speedDialView.isVisible = !hasPaste
    }

    override fun openNavigationDrawer() {
        binding.drawerLayout.openDrawer(GravityCompat.START)
    }

    override fun getOtherPanePath(paneIndex: Int): Path? =
        (if (paneIndex == 0) pane1 else pane0).currentPathOrNull

    override fun onEnterDualPaneRequested(currentPath: Path) {
        // Already in dual panel mode.
    }

    override fun onStorageAccessGranted() {
        pane0.reloadFromHost()
        pane1.reloadFromHost()
    }

    @Parcelize
    class Args(
        val intent: Intent,
        val pane0Path: @WriteWith<ParcelableParceler> Path? = null,
        val pane1Path: @WriteWith<ParcelableParceler> Path? = null
    ) : ParcelableArgs

    interface Host {
        fun onExitDualPaneRequested(activePath: Path?)
    }

    companion object {
        private const val STATE_ACTIVE_PANE_INDEX = "active_pane_index"
    }
}
