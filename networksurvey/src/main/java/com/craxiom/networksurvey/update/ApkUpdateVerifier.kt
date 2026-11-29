package com.craxiom.networksurvey.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

internal object ApkUpdateVerifier {
    fun verify(context: Context, file: File, expectedVersion: Long) {
        val manager = context.packageManager
        val installed = packageInfo(manager, context.packageName)
        val archive = archiveInfo(manager, file.absolutePath)
            ?: throw UpdateSecurity.Rejected(UpdateSecurity.Failure.PACKAGE_MISMATCH)
        UpdateSecurity.verifyIdentity(identity(installed), identity(archive), expectedVersion)
    }

    // PackageInfoFlags and its overloads are API 33; the API 30 build must fall back to the int flags.
    private fun packageInfo(manager: PackageManager, name: String): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageInfo(name, PackageManager.PackageInfoFlags.of(SIGNING_FLAGS.toLong()))
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageInfo(name, SIGNING_FLAGS)
        }

    private fun archiveInfo(manager: PackageManager, path: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(SIGNING_FLAGS.toLong()))
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageArchiveInfo(path, SIGNING_FLAGS)
        }

    private const val SIGNING_FLAGS = PackageManager.GET_SIGNING_CERTIFICATES

    private fun identity(info: PackageInfo) = UpdateSecurity.ApkIdentity(
        info.packageName,
        info.longVersionCode,
        info.signingInfo?.apkContentsSigners?.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }?.toSet().orEmpty(),
    )
}
