/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.filelist

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.activity.result.contract.ActivityResultContract
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import java8.nio.file.Path
import com.lightning.files.R
import com.lightning.files.app.AppActivity
import com.lightning.files.file.MimeType
import com.lightning.files.home.MainFragment
import com.lightning.files.util.createIntent
import com.lightning.files.util.extraPath
import com.lightning.files.util.putArgs

class FileListActivity : AppActivity(), FileListFragment.Host, DualPaneFragment.Host {
    private val currentFragment: Fragment?
        get() = supportFragmentManager.findFragmentById(android.R.id.content)

    private val isMainLauncherMode: Boolean
        get() {
            val action = intent.action
            return (action == null || action == Intent.ACTION_MAIN) && intent.extraPath == null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Calls ensureSubDecor().
        findViewById<View>(android.R.id.content)
        if (savedInstanceState == null) {
            val fragment: Fragment = if (isMainLauncherMode) {
                MainFragment().putArgs(MainFragment.Args(intent))
            } else {
                FileListFragment().putArgs(FileListFragment.Args(intent))
            }
            supportFragmentManager.commit { add(android.R.id.content, fragment) }
        }
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        val handled = when (val fragment = currentFragment) {
            is MainFragment -> fragment.onKeyShortcut(keyCode, event)
            is FileListFragment -> fragment.onKeyShortcut(keyCode, event)
            is DualPaneFragment -> fragment.onKeyShortcut(keyCode, event)
            else -> false
        }
        if (handled) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onPaneActivated(paneIndex: Int) {}

    override fun openNavigationDrawer() {}

    override fun getOtherPanePath(paneIndex: Int): Path? = null

    override fun onEnterDualPaneRequested(currentPath: Path) {
        val dualPaneFragment = DualPaneFragment().putArgs(
            DualPaneFragment.Args(intent, currentPath, currentPath)
        )
        supportFragmentManager.commit {
            setCustomAnimations(R.anim.dual_pane_enter, R.anim.dual_pane_exit)
            replace(android.R.id.content, dualPaneFragment)
        }
    }

    override fun onStorageAccessGranted() {}

    override fun onExitDualPaneRequested(activePath: Path?) {
        val singlePaneIntent = Intent(intent).apply {
            activePath?.let { extraPath = it }
        }
        val fragment: Fragment = if (isMainLauncherMode) {
            MainFragment().putArgs(MainFragment.Args(singlePaneIntent, R.id.nav_browse))
        } else {
            FileListFragment().putArgs(FileListFragment.Args(singlePaneIntent))
        }
        supportFragmentManager.commit {
            setCustomAnimations(R.anim.dual_pane_enter, R.anim.dual_pane_exit)
            replace(android.R.id.content, fragment)
        }
    }

    companion object {
        fun createViewIntent(path: Path): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_VIEW)
                .apply { extraPath = path }
    }

    class OpenFileContract : ActivityResultContract<List<MimeType>, Path?>() {
        override fun createIntent(context: Context, input: List<MimeType>): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_OPEN_DOCUMENT)
                .setType(MimeType.ANY.value)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, input.map { it.value }.toTypedArray())

        override fun parseResult(resultCode: Int, intent: Intent?): Path? =
            if (resultCode == RESULT_OK) intent?.extraPath else null
    }

    class CreateFileContract : ActivityResultContract<Triple<MimeType, String?, Path?>, Path?>() {
        override fun createIntent(
            context: Context,
            input: Triple<MimeType, String?, Path?>
        ): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_CREATE_DOCUMENT)
                .setType(input.first.value)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .apply {
                    input.second?.let { putExtra(Intent.EXTRA_TITLE, it) }
                    input.third?.let { extraPath = it }
                }

        override fun parseResult(resultCode: Int, intent: Intent?): Path? =
            if (resultCode == RESULT_OK) intent?.extraPath else null
    }

    class OpenDirectoryContract : ActivityResultContract<Path?, Path?>() {
        override fun createIntent(context: Context, input: Path?): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .apply { input?.let { extraPath = it } }

        override fun parseResult(resultCode: Int, intent: Intent?): Path? =
            if (resultCode == RESULT_OK) intent?.extraPath else null
    }
}
