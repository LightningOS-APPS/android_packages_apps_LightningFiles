/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.storage

import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import com.lightning.files.R
import com.lightning.files.provider.s3.createS3RootPath
import com.lightning.files.util.createIntent
import com.lightning.files.util.putArgs
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlin.random.Random

@Parcelize
class S3Storage(
    override val id: Long,
    override val customName: String?,
    val accountUuid: String,
    val bucket: String,
    val providerLabel: String
) : Storage() {
    constructor(
        id: Long?,
        customName: String?,
        accountUuid: String,
        bucket: String,
        providerLabel: String
    ) : this(id ?: Random.nextLong(), customName, accountUuid, bucket, providerLabel)

    override val iconRes: Int
        @DrawableRes
        get() = R.drawable.computer_icon_white_24dp

    override fun getDefaultName(context: Context): String =
        bucket.ifBlank { providerLabel.ifBlank { context.getString(R.string.storage_add_storage_s3) } }

    override val description: String
        get() = "s3://$accountUuid/"

    override val path: Path
        get() = createS3RootPath(accountUuid)

    override fun createEditIntent(): Intent =
        AddS3Activity::class.createIntent().putArgs(AddS3DialogFragment.Args(this))
}
