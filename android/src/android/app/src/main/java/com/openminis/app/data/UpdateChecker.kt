package com.openminis.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.openminis.app.BuildConfig
import com.openminis.app.laptop.LaptopAddress
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Peacock Mythos self-update — ONE channel only.
 *
 * The app asks the fixed Peacock address for `/app/update` metadata
 * (`version_code`, `version_name`, `sha256`, `size`) and downloads
 * `/app/update.apk` from the same place. There is no second channel
 * (no GitHub releases, no manual download page): two channels could
 * offer different builds and the older one would win by accident.
 *
 * Nothing is handed to the system installer until all of these hold:
 *  - the metadata carries a SHA-256 and the downloaded bytes match it;
 *  - the APK's package is this app's package;
 *  - the APK's versionCode is newer than the running build (and equal
 *    to the metadata's, when the metadata names one);
 *  - the APK's signing certificate matches the installed app's.
 * Android would refuse a mismatched signature anyway, but refusing
 * here keeps a wrong or tampered file from ever reaching the
 * installer's confirmation screen.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val DOWNLOAD_FILENAME = "peacock-mythos-update.apk"
    private const val UPDATES_DIR = "updates"

    sealed class CheckResult {
        data class UpdateAvailable(
            val tagName: String,
            val versionName: String,
            val versionCode: Int,
            val releaseName: String,
            val changelog: String,
            val apkUrl: String,
            val apkSizeBytes: Long,
            val sha256: String,
        ) : CheckResult()
        data object UpToDate : CheckResult()
        data object NetworkUnreachable : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    sealed class DownloadResult {
        data class Success(val file: File) : DownloadResult()
        data class Error(val message: String) : DownloadResult()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    suspend fun check(): CheckResult = withContext(Dispatchers.IO) {
        val base = LaptopAddress.FIXED
        if (base.isBlank()) return@withContext CheckResult.Error("no update address")
        try {
            val req = Request.Builder().url("$base/app/update").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext CheckResult.Error("update check HTTP ${resp.code}")
                }
                val body = resp.body?.string()
                    ?: return@withContext CheckResult.Error("empty update metadata")
                val meta = runCatching { JSONObject(body) }.getOrNull()
                    ?: return@withContext CheckResult.Error("bad update metadata")
                val remoteCode = meta.optInt("version_code", 0)
                if (remoteCode <= BuildConfig.VERSION_CODE) {
                    return@withContext CheckResult.UpToDate
                }
                val sha = meta.optString("sha256")
                    .ifBlank { meta.optString("apk_sha256") }
                    .trim().lowercase()
                if (!sha.matches(Regex("[0-9a-f]{64}"))) {
                    AppLogger.warning(TAG, "update metadata without a valid sha256; refusing")
                    return@withContext CheckResult.Error("update metadata missing sha256")
                }
                val versionName = meta.optString("version_name").ifBlank { "1.0.$remoteCode" }
                CheckResult.UpdateAvailable(
                    tagName = "v$versionName",
                    versionName = versionName,
                    versionCode = remoteCode,
                    releaseName = "Peacock Mythos $versionName",
                    changelog = meta.optString("changelog", ""),
                    apkUrl = "$base/app/update.apk",
                    apkSizeBytes = meta.optLong("size", meta.optLong("apk_size", 0L)),
                    sha256 = sha,
                )
            }
        } catch (e: UnknownHostException) {
            CheckResult.NetworkUnreachable
        } catch (e: ConnectException) {
            CheckResult.NetworkUnreachable
        } catch (e: SocketTimeoutException) {
            CheckResult.NetworkUnreachable
        } catch (e: IOException) {
            AppLogger.warning(TAG, "check failed: ${e.javaClass.simpleName}: ${e.message}")
            CheckResult.NetworkUnreachable
        } catch (e: Exception) {
            AppLogger.warning(TAG, "check failed: ${e.javaClass.simpleName}: ${e.message}")
            CheckResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Download [url] into `filesDir/updates/`, then verify size (when
     * known), SHA-256 (when given — the update channel always gives
     * one) and the APK identity before reporting success. A file that
     * fails any check is deleted, never left for a later install.
     */
    suspend fun download(
        context: Context,
        url: String,
        versionName: String? = null,
        expectedSha256: String? = null,
        expectedSizeBytes: Long = 0L,
        expectedVersionCode: Int = 0,
        onProgress: (Float) -> Unit = {},
    ): DownloadResult = withContext(Dispatchers.IO) {
        val outDir = File(context.filesDir, UPDATES_DIR).apply { mkdirs() }
        val safeName = versionName
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
            ?.takeIf { it.isNotEmpty() }
            ?.let { "peacock-mythos-$it.apk" }
            ?: DOWNLOAD_FILENAME
        val outFile = File(outDir, safeName)
        try {
            if (outFile.exists()) outFile.delete()
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext DownloadResult.Error("HTTP ${resp.code}")
                }
                val body = resp.body ?: return@withContext DownloadResult.Error("empty body")
                val total = body.contentLength().takeIf { it > 0 } ?: -1L
                body.byteStream().use { input ->
                    outFile.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var read: Int
                        var totalRead = 0L
                        var lastReported = -1
                        while (input.read(buf).also { read = it } != -1) {
                            output.write(buf, 0, read)
                            totalRead += read
                            if (total > 0) {
                                val pct = ((totalRead * 100) / total).toInt()
                                if (pct != lastReported) {
                                    lastReported = pct
                                    onProgress(pct / 100f)
                                }
                            }
                        }
                    }
                }
            }
            if (expectedSizeBytes > 0 && outFile.length() != expectedSizeBytes) {
                outFile.delete()
                return@withContext DownloadResult.Error("downloaded size mismatch")
            }
            val sha = PendingUpdateStore.sha256(outFile)
            if (!expectedSha256.isNullOrBlank() &&
                !sha.equals(expectedSha256.trim(), ignoreCase = true)
            ) {
                AppLogger.warning(TAG, "sha256 mismatch; deleting download")
                outFile.delete()
                return@withContext DownloadResult.Error("sha256 mismatch")
            }
            if (!verifyApk(context, outFile, expectedVersionCode)) {
                outFile.delete()
                return@withContext DownloadResult.Error("apk identity check failed")
            }
            if (versionName != null) {
                PendingUpdateStore.setPending(
                    context,
                    PendingUpdateStore.PendingUpdate(
                        targetVersionName = versionName,
                        apkPath = outFile.absolutePath,
                        apkSize = outFile.length(),
                        sha256 = sha,
                        downloadedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
            DownloadResult.Success(outFile)
        } catch (e: Exception) {
            AppLogger.warning(TAG, "download failed: ${e.javaClass.simpleName}: ${e.message}")
            runCatching { outFile.delete() }
            DownloadResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Package, version and signing-certificate identity of [apk]
     * against the installed app. See the class doc.
     */
    fun verifyApk(context: Context, apk: File, expectedVersionCode: Int = 0): Boolean {
        return try {
            if (!apk.isFile || apk.length() < 1_000_000) return false
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
            }
            val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
            if (archive.packageName != context.packageName) {
                AppLogger.warning(TAG, "apk package ${archive.packageName} != ${context.packageName}")
                return false
            }
            val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                archive.longVersionCode
            } else {
                @Suppress("DEPRECATION") archive.versionCode.toLong()
            }
            if (archiveCode <= BuildConfig.VERSION_CODE) {
                AppLogger.warning(TAG, "apk versionCode $archiveCode not newer than ${BuildConfig.VERSION_CODE}")
                return false
            }
            if (expectedVersionCode > 0 && archiveCode != expectedVersionCode.toLong()) {
                AppLogger.warning(TAG, "apk versionCode $archiveCode != metadata $expectedVersionCode")
                return false
            }
            val installed = pm.getPackageInfo(context.packageName, flags)
            val archiveCerts = certDigests(archive)
            val installedCerts = certDigests(installed)
            if (archiveCerts.isEmpty() || installedCerts.isEmpty() ||
                archiveCerts.intersect(installedCerts).isEmpty()
            ) {
                AppLogger.warning(TAG, "apk signing certificate does not match the installed app")
                return false
            }
            true
        } catch (e: Exception) {
            AppLogger.warning(TAG, "verifyApk failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun certDigests(info: android.content.pm.PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            @Suppress("DEPRECATION") info.signatures?.toList().orEmpty()
        }
        return signatures.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun canInstall(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun resumablePendingFile(context: Context): File? {
        val pending = PendingUpdateStore.getPending(context) ?: return null
        if (compareVersions(pending.targetVersionName, normalizeTag(BuildConfig.VERSION_NAME)) <= 0) {
            PendingUpdateStore.clearPending(context)
            return null
        }
        val file = PendingUpdateStore.verify(pending)
        if (file == null || !verifyApk(context, file)) {
            AppLogger.warning(TAG, "pending APK failed integrity/identity; clearing")
            PendingUpdateStore.clearPending(context)
            return null
        }
        return file
    }

    /** Hand [apk] to the system installer — only after [verifyApk]. */
    fun installApk(context: Context, apk: File): Boolean {
        if (!verifyApk(context, apk)) {
            AppLogger.warning(TAG, "installApk refused: identity check failed")
            return false
        }
        return try {
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            PendingUpdateStore.clearPending(context)
            true
        } catch (e: Exception) {
            AppLogger.warning(TAG, "installApk failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun normalizeTag(tag: String): String {
        val trimmed = tag.trim().removePrefix("v").removePrefix("V")
        val dashIdx = trimmed.indexOf('-')
        return if (dashIdx > 0) trimmed.substring(0, dashIdx) else trimmed
    }

    private fun compareVersions(a: String, b: String): Int {
        val ap = a.split('.', '-')
        val bp = b.split('.', '-')
        val n = maxOf(ap.size, bp.size)
        for (i in 0 until n) {
            val x = ap.getOrNull(i) ?: ""
            val y = bp.getOrNull(i) ?: ""
            val xi = x.toIntOrNull()
            val yi = y.toIntOrNull()
            val c = if (xi != null && yi != null) xi.compareTo(yi) else x.compareTo(y)
            if (c != 0) return c
        }
        return 0
    }
}
