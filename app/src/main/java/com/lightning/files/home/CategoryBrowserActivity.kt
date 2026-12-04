/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.home

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.fragment.app.commit
import com.lightning.files.app.AppActivity
import com.lightning.files.util.putArgs

class CategoryBrowserActivity : AppActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        findViewById<android.view.View>(android.R.id.content)
        if (savedInstanceState == null) {
            val categoryName = intent.getStringExtra(EXTRA_CATEGORY)
                ?: HomeFileCategory.DOCUMENTS.name
            val category = runCatching { HomeFileCategory.valueOf(categoryName) }
                .getOrDefault(HomeFileCategory.DOCUMENTS)
            val fragment = CategoryBrowserFragment().putArgs(
                CategoryBrowserFragment.Args(category)
            )
            supportFragmentManager.commit {
                add(android.R.id.content, fragment)
            }
        }
    }

    companion object {
        private const val EXTRA_CATEGORY = "category"

        fun createIntent(context: Context, category: HomeFileCategory): Intent =
            Intent(context, CategoryBrowserActivity::class.java)
                .putExtra(EXTRA_CATEGORY, category.name)
    }
}
