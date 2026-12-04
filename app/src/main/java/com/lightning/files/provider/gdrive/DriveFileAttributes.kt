/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.gdrive

import android.os.Parcelable
import com.lightning.files.provider.common.AbstractBasicFileAttributes
import com.lightning.files.provider.common.BasicFileType
import com.lightning.files.provider.common.FileTimeParceler
import java8.nio.file.attribute.FileTime
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import java.time.Instant

@Parcelize
internal data class DriveFileAttributes(
    override val lastModifiedTime: @WriteWith<FileTimeParceler> FileTime,
    override val lastAccessTime: @WriteWith<FileTimeParceler> FileTime,
    override val creationTime: @WriteWith<FileTimeParceler> FileTime,
    override val type: BasicFileType,
    override val size: Long,
    override val fileKey: Parcelable
) : AbstractBasicFileAttributes() {
    companion object {
        fun from(entity: DriveFileEntity, path: DrivePath): DriveFileAttributes {
            val instant = if (entity.modifiedTime > 0L) {
                Instant.ofEpochMilli(entity.modifiedTime)
            } else {
                Instant.EPOCH
            }
            val fileTime = FileTime.from(instant)
            val type = if (entity.isFolder) {
                BasicFileType.DIRECTORY
            } else {
                BasicFileType.REGULAR_FILE
            }
            return DriveFileAttributes(
                lastModifiedTime = fileTime,
                lastAccessTime = fileTime,
                creationTime = fileTime,
                type = type,
                size = entity.size,
                fileKey = path
            )
        }
    }
}
