/*
 * Copyright (c) 2023 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.provider.archive

import android.content.Context
import java8.nio.file.Path
import com.lightning.files.fileaction.ArchivePasswordDialogActivity
import com.lightning.files.fileaction.ArchivePasswordDialogFragment
import com.lightning.files.provider.common.UserAction
import com.lightning.files.provider.common.UserActionRequiredException
import com.lightning.files.util.createIntent
import com.lightning.files.util.putArgs
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume

class ArchivePasswordRequiredException(
    private val file: Path,
    private val reason: String?
) :
    UserActionRequiredException(file.toString(), null, reason) {

    override fun getUserAction(continuation: Continuation<Boolean>, context: Context): UserAction {
        val isIncorrect = reason?.contains("Incorrect", ignoreCase = true) == true ||
            reason?.contains("Wrong", ignoreCase = true) == true
        return UserAction(
            ArchivePasswordDialogActivity::class.createIntent().putArgs(
                ArchivePasswordDialogFragment.Args(file, isIncorrect) { continuation.resume(it) }
            ), ArchivePasswordDialogFragment.getTitle(context),
            ArchivePasswordDialogFragment.getMessage(file, context)
        )
    }
}
