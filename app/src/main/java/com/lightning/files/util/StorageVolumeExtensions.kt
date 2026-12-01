package com.lightning.files.util

import android.os.storage.StorageVolume
import com.lightning.files.compat.directoryCompat

val StorageVolume.isMounted: Boolean
    get() = directoryCompat != null
