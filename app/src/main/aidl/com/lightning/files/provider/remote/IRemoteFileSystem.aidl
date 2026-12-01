package com.lightning.files.provider.remote;

import com.lightning.files.provider.remote.ParcelableException;

interface IRemoteFileSystem {
    void close(out ParcelableException exception);
}
