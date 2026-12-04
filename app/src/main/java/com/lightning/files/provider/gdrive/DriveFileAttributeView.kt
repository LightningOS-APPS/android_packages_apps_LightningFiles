/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.gdrive

import java8.nio.file.NoSuchFileException
import java8.nio.file.attribute.BasicFileAttributeView
import java8.nio.file.attribute.FileTime
import java.io.IOException

internal class DriveFileAttributeView(
    private val path: DrivePath,
    private val client: DriveRestClient
) : BasicFileAttributeView {
    override fun name(): String = NAME

    @Throws(IOException::class)
    override fun readAttributes(): DriveFileAttributes {
        val entity = client.resolveSegments(path.pathSegments)
            ?: throw NoSuchFileException(path.toString())
        return DriveFileAttributes.from(entity, path)
    }

    override fun setTimes(
        lastModifiedTime: FileTime?,
        lastAccessTime: FileTime?,
        createTime: FileTime?
    ) {
        // Drive modifiedTime updates automatically on content/metadata writes.
    }

    companion object {
        const val NAME = "basic"
        val SUPPORTED_NAMES = setOf(NAME)
    }
}
