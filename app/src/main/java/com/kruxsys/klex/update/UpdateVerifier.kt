package com.kruxsys.klex.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/**
 * Android side of [ApkCheck]: reads the downloaded archive and the installed app through PackageManager.
 * A failed check deletes the file.
 */
internal object UpdateVerifier {

    /** Null when [file] may go to the installer. Runs on a background thread (hashing ~20 MB). */
    fun verify(context: Context, file: File, info: UpdateInfo): ApkProblem? {
        val pm = context.packageManager
        val sha = file.inputStream().use { ApkCheck.sha256Hex(it) }
        val archive = archiveInfo(pm, file.path)
        val installed = installedInfo(pm, context.packageName)
        val problem = ApkCheck.verify(
            expectedSize = info.sizeBytes, actualSize = file.length(),
            expectedSha = info.sha256, actualSha = sha,
            packageName = archive?.packageName, versionCode = archive?.longVersionCode,
            expectedPackage = context.packageName, installedCode = installed.longVersionCode,
            archiveSigners = signers(archive) { archiveInfo(pm, file.path, legacy = true) },
            installedSigners = signers(installed) { installedInfo(pm, context.packageName, legacy = true) }
        )
        if (problem != null) file.delete()
        return problem
    }

    fun installedVersionCode(context: Context): Long = installedInfo(context.packageManager, context.packageName).longVersionCode

    fun installedVersionName(context: Context): String =
        installedInfo(context.packageManager, context.packageName).versionName ?: "?"

    @Suppress("DEPRECATION") // GET_SIGNATURES: only the fallback when signingInfo is missing
    private fun flags(legacy: Boolean): Int =
        if (legacy) PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNING_CERTIFICATES

    @Suppress("DEPRECATION")
    private fun archiveInfo(pm: PackageManager, path: String, legacy: Boolean = false): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags(legacy).toLong()))
        } else {
            pm.getPackageArchiveInfo(path, flags(legacy))
        }

    @Suppress("DEPRECATION")
    private fun installedInfo(pm: PackageManager, pkg: String, legacy: Boolean = false): PackageInfo =
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags(legacy).toLong()))
        } else {
            pm.getPackageInfo(pkg, flags(legacy))
        }

    /** SHA-256 of each signing certificate (the APK's current signers). */
    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo?, legacy: () -> PackageInfo?): List<String> {
        info ?: return emptyList()
        val certs = info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() }
            ?: legacy()?.signatures?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        return certs.map { ApkCheck.sha256Hex(it.toByteArray()) }
    }
}
