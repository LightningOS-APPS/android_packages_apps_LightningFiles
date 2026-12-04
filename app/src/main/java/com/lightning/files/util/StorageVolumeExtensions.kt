package com.lightning.files.util

import android.os.Environment
import android.os.storage.StorageVolume
import com.lightning.files.compat.directoryCompat
import com.lightning.files.compat.stateCompat

val StorageVolume.isMounted: Boolean
    get() = directoryCompat != null &&
        (stateCompat == Environment.MEDIA_MOUNTED ||
            stateCompat == Environment.MEDIA_MOUNTED_READ_ONLY)
