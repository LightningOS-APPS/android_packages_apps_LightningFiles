/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.storage

import android.os.Bundle
import android.view.WindowManager
import androidx.fragment.app.commit
import com.lightning.files.app.AppActivity
import com.lightning.files.util.args
import com.lightning.files.util.putArgs

class AddGoogleDriveActivity : AppActivity() {
    private val args by args<AddGoogleDriveDialogFragment.Args>()

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)

        findViewById<android.view.View>(android.R.id.content)
        if (savedInstanceState == null) {
            val fragment = AddGoogleDriveDialogFragment().putArgs(args)
            supportFragmentManager.commit { add(fragment, null) }
        }
    }
}
