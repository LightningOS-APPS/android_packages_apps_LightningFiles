/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.navigation

import java8.nio.file.Path
import com.lightning.files.settings.Settings
import com.lightning.files.util.valueCompat

object PinnedDirectories {
    fun isPinned(path: Path): Boolean =
        Settings.PINNED_DIRECTORIES.valueCompat.any { it.path == path }

    fun pin(path: Path, customName: String? = null) {
        val current = Settings.PINNED_DIRECTORIES.valueCompat
        if (current.any { it.path == path }) {
            return
        }
        Settings.PINNED_DIRECTORIES.putValue(current + BookmarkDirectory(customName, path))
    }

    fun unpin(path: Path) {
        val current = Settings.PINNED_DIRECTORIES.valueCompat
        val updated = current.filterNot { it.path == path }
        if (updated.size != current.size) {
            Settings.PINNED_DIRECTORIES.putValue(updated)
        }
    }

    /** Returns true if the path is now pinned, false if it was unpinned. */
    fun toggle(path: Path, customName: String? = null): Boolean {
        return if (isPinned(path)) {
            unpin(path)
            false
        } else {
            pin(path, customName)
            true
        }
    }

    fun clear() {
        if (Settings.PINNED_DIRECTORIES.valueCompat.isNotEmpty()) {
            Settings.PINNED_DIRECTORIES.putValue(emptyList())
        }
    }
}
