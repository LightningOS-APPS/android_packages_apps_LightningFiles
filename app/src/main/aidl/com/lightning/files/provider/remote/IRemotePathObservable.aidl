package com.lightning.files.provider.remote;

import com.lightning.files.provider.remote.ParcelableException;
import com.lightning.files.util.RemoteCallback;

interface IRemotePathObservable {
    void addObserver(in RemoteCallback observer);

    void close(out ParcelableException exception);
}
