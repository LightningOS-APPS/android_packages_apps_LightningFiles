package com.lightning.files.provider.remote;

import com.lightning.files.provider.remote.IRemoteFileSystem;
import com.lightning.files.provider.remote.IRemoteFileSystemProvider;
import com.lightning.files.provider.remote.IRemotePosixFileAttributeView;
import com.lightning.files.provider.remote.IRemotePosixFileStore;
import com.lightning.files.provider.remote.ParcelableObject;

interface IRemoteFileService {
    IRemoteFileSystemProvider getRemoteFileSystemProviderInterface(String scheme);

    IRemoteFileSystem getRemoteFileSystemInterface(in ParcelableObject fileSystem);

    IRemotePosixFileStore getRemotePosixFileStoreInterface(in ParcelableObject fileStore);

    IRemotePosixFileAttributeView getRemotePosixFileAttributeViewInterface(
        in ParcelableObject attributeView
    );
}
