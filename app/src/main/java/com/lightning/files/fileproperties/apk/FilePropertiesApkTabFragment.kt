/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.fileproperties.apk

import android.os.Build
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import com.lightning.files.R
import com.lightning.files.compat.longVersionCodeCompat
import com.lightning.files.file.FileItem
import com.lightning.files.file.isApk
import com.lightning.files.fileproperties.FilePropertiesTabFragment
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.ParcelableParceler
import com.lightning.files.util.Stateful
import com.lightning.files.util.args
import com.lightning.files.util.getQuantityString
import com.lightning.files.util.getStringArray
import com.lightning.files.util.isGetPackageArchiveInfoCompatible
import com.lightning.files.util.viewModels

class FilePropertiesApkTabFragment : FilePropertiesTabFragment() {
    private val args by args<Args>()

    private val viewModel by viewModels { { FilePropertiesApkTabViewModel(args.path) } }

    override fun onResume() {
        super.onResume()

        viewModel.apkInfoLiveData.observe(viewLifecycleOwner) { onApkInfoChanged(it) }
    }

    override fun refresh() {
        viewModel.reload()
    }

    private fun onApkInfoChanged(stateful: Stateful<ApkInfo>) {
        bindView(stateful) { apkInfo ->
            addItemView(R.string.file_properties_apk_label, apkInfo.label)
            val packageInfo = apkInfo.packageInfo
            addItemView(R.string.file_properties_apk_package_name, packageInfo.packageName)
            addItemView(
                R.string.file_properties_apk_version, getString(
                    R.string.file_properties_apk_version_format, packageInfo.versionName,
                    packageInfo.longVersionCodeCompat
                )
            )
            val installed = apkInfo.installedPackageInfo
            val installedText = if (installed != null) {
                val newCode = packageInfo.longVersionCodeCompat
                val oldCode = installed.longVersionCodeCompat
                val formatRes = when {
                    newCode > oldCode -> R.string.file_properties_apk_installed_upgrade_format
                    newCode < oldCode -> R.string.file_properties_apk_installed_downgrade_format
                    else -> R.string.file_properties_apk_installed_same_format
                }
                getString(formatRes, installed.versionName, oldCode)
            } else {
                getString(R.string.file_properties_apk_installed_not_installed)
            }
            addItemView(R.string.file_properties_apk_installed_version, installedText)
            val applicationInfo = packageInfo.applicationInfo!!
            // PackageParser didn't return minSdkVersion before N, so it's hard to implement a
            // compat version.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                addItemView(
                    R.string.file_properties_apk_min_sdk_version,
                    getSdkVersionText(applicationInfo.minSdkVersion)
                )
            }
            addItemView(
                R.string.file_properties_apk_target_sdk_version,
                getSdkVersionText(applicationInfo.targetSdkVersion)
            )
            val requestedPermissionsSize = packageInfo.requestedPermissions?.size ?: 0
            addItemView(
                R.string.file_properties_apk_requested_permissions,
                if (requestedPermissionsSize == 0) {
                    getString(R.string.file_properties_apk_requested_permissions_zero)
                } else {
                    getQuantityString(
                        R.plurals.file_properties_apk_requested_permissions_positive_format,
                        requestedPermissionsSize, requestedPermissionsSize
                    )
                }, if (requestedPermissionsSize == 0) {
                    null
                } else {
                    {
                        PermissionListDialogFragment.show(
                            packageInfo.requestedPermissions!!, this@FilePropertiesApkTabFragment
                        )
                    }
                }
            )
            val signaturesText = if (apkInfo.signingCertificateDigests.isNotEmpty()) {
                buildList {
                    if (installed != null && apkInfo.installedSigningDigests.isNotEmpty()) {
                        val matches = apkInfo.signingCertificateDigests.any {
                            it in apkInfo.installedSigningDigests
                        }
                        add(
                            getString(
                                if (matches) {
                                    R.string.file_properties_apk_signature_match
                                } else {
                                    R.string.file_properties_apk_signature_mismatch
                                }
                            )
                        )
                    }
                    addAll(apkInfo.signingCertificateDigests)
                }.joinToString("\n")
            } else {
                getString(R.string.file_properties_apk_signature_digests_empty)
            }
            addItemView(R.string.file_properties_apk_signature_digests, signaturesText)
            if (apkInfo.pastSigningCertificateDigests.isNotEmpty()) {
                addItemView(
                    R.string.file_properties_apk_past_signature_digests,
                    apkInfo.pastSigningCertificateDigests.joinToString("\n")
                )
            }
        }
    }

    private fun getSdkVersionText(sdkVersion: Int): String {
        val names = getStringArray(R.array.file_properites_apk_sdk_version_names)
        val codeNames = getStringArray(R.array.file_properites_apk_sdk_version_codenames)
        return getString(
            R.string.file_properites_apk_sdk_version_format,
            names[sdkVersion.coerceIn(names.indices)],
            codeNames[sdkVersion.coerceIn(codeNames.indices)], sdkVersion
        )
    }

    companion object {
        fun isAvailable(file: FileItem): Boolean =
            file.mimeType.isApk && file.path.isGetPackageArchiveInfoCompatible
    }

    @Parcelize
    class Args(val path: @WriteWith<ParcelableParceler> Path) : ParcelableArgs
}
