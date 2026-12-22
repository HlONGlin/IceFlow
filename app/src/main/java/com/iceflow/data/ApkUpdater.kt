package com.iceflow.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest

object ApkUpdater {
    internal fun checkDigest(expected: String, actual: ByteArray) {
        require(expected.matches(Regex("[0-9a-fA-F]{64}")))
        check(expected.equals(actual.joinToString("") { "%02x".format(it) }, true)) { "APK SHA-256 mismatch" }
    }

    suspend fun download(context: Context, info: UpdateInfo, token: String = "", socksPort: Int? = null,
                         socksUser: String = "", socksPass: String = ""): File = withContext(Dispatchers.IO) {
        val url = requireNotNull(info.assetApiUrl ?: info.downloadUrl)
        val expected = requireNotNull(info.sha256) { "Missing APK SHA-256" }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val file = File.createTempFile("iceflow-", ".apk", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(file.outputStream().buffered(), digest).use { out ->
                val res = HttpsDownload(socksPort, socksUser, socksPass)
                    .get(url, UpdateChecker.headers(url, token, true), 512L * 1024 * 1024, out)
                check(res.status == 200)
            }
            checkDigest(expected, digest.digest())
            verify(context, file, info.version)
            file
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    internal data class PackageIdentity(val name: String, val versionCode: Long, val signers: Set<String>)

    internal fun verifyUpgrade(installed: PackageIdentity, candidate: PackageIdentity) {
        check(candidate.name == installed.name && candidate.versionCode > installed.versionCode)
        check(installed.signers.isNotEmpty() && installed.signers == candidate.signers)
    }

    @Suppress("DEPRECATION")
    private fun verify(context: Context, apk: File, expectedVersion: String? = null) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.absolutePath, flags))
        fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
        fun PackageInfo.identity() = PackageIdentity(packageName, code(),
            (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)
                .orEmpty().map { it.toCharsString() }.toSet())
        verifyUpgrade(installed.identity(), candidate.identity())
        if (expectedVersion != null) check(candidate.versionName?.removePrefix("v") == expectedVersion.removePrefix("v"))
    }

    fun installIntent(context: Context, apk: File, authority: String = context.packageName + ".fileprovider"): Intent {
        require(apk.canonicalFile.parentFile == File(context.cacheDir, "updates").canonicalFile)
        verify(context, apk)
        val uri = FileProvider.getUriForFile(context, authority, apk)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
