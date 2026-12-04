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
import com.lightning.files.provider.gdrive.createDriveRootPath
import com.lightning.files.util.createIntent
import com.lightning.files.util.putArgs
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlin.random.Random

@Parcelize
class GoogleDriveStorage(
    override val id: Long,
    override val customName: String?,
    val accountUuid: String,
    val email: String
) : Storage() {
    constructor(
        id: Long?,
        customName: String?,
        accountUuid: String,
        email: String
    ) : this(id ?: Random.nextLong(), customName, accountUuid, email)

    override val iconRes: Int
        @DrawableRes
        get() = R.drawable.computer_icon_white_24dp

    override fun getDefaultName(context: Context): String =
        email.ifBlank { context.getString(R.string.storage_add_storage_google_drive) }

    override val description: String
        get() = "gdrive://$accountUuid/"

    override val path: Path
        get() = createDriveRootPath(accountUuid)

    override fun createEditIntent(): Intent =
        AddGoogleDriveActivity::class.createIntent().putArgs(AddGoogleDriveDialogFragment.Args(this))
}
