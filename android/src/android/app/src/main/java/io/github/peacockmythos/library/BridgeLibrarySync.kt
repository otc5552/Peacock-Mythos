package io.github.peacockmythos.library

import android.content.Context
import android.util.Base64
import com.openminis.app.laptop.LaptopAddress
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pulls the files the agent produced on the owner's machine (the bridge
 * exports list) into the shared folder the Library tab already scans, so
 * a document made in chat shows up in the library instead of the tab
 * staying empty. Owner-only on the bridge side: a public install gets a
 * refusal and simply keeps its local library. Downloads are skipped when
 * the local copy already has the same size, and capped so a huge export
 * cannot fill the phone.
 */
object BridgeLibrarySync {
    private const val TAG = "BridgeLibrary"
    private const val MAX_FILE_BYTES = 25L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 60L * 1024 * 1024

    @Volatile private var running = false

    /** Returns how many files were newly downloaded. */
    suspend fun sync(context: Context): Int = withContext(Dispatchers.IO) {
        if (running) return@withContext 0
        running = true
        try {
            syncLocked(context.applicationContext)
        } catch (e: Exception) {
            AppLogger.warning(TAG, "library sync failed: ${e.message}")
            0
        } finally {
            running = false
        }
    }

    private fun syncLocked(context: Context): Int {
        val token = deviceToken(context) ?: return 0
        val list = getJson("${LaptopAddress.FIXED}/app/library?limit=50", token) ?: return 0
        val items = list.optJSONArray("items") ?: return 0
        val dir = File(context.filesDir, "minis-global/shared/peacock-library")
            .apply { mkdirs() }
        var downloaded = 0
        var totalBytes = 0L
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val name = safeName(item.optString("name")) ?: continue
            val size = item.optLong("size", -1)
            if (size <= 0 || size > MAX_FILE_BYTES) continue
            val target = File(dir, name)
            if (target.isFile && target.length() == size) continue
            if (totalBytes + size > MAX_TOTAL_BYTES) break
            val path = item.optString("download")
            if (!path.startsWith("/agent/file")) continue
            if (download(LaptopAddress.FIXED + path, token, target, size)) {
                downloaded++
                totalBytes += size
            }
        }
        if (downloaded > 0) AppLogger.info(TAG, "downloaded $downloaded library file(s)")
        return downloaded
    }

    private fun safeName(raw: String): String? {
        val name = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (name.isEmpty() || name.startsWith(".") || name.contains("..")) return null
        return name.take(160)
    }

    private fun getJson(url: String, token: String): JSONObject? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $token")
        }
        if (conn.responseCode !in 200..299) {
            AppLogger.warning(TAG, "library list refused: HTTP ${conn.responseCode}")
            return null
        }
        return JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    private fun download(url: String, token: String, target: File, expectedSize: Long): Boolean {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $token")
        }
        if (conn.responseCode !in 200..299) return false
        val tmp = File(target.parentFile, target.name + ".part")
        return try {
            conn.inputStream.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (tmp.length() != expectedSize) {
                tmp.delete()
                false
            } else {
                if (target.exists()) target.delete()
                tmp.renameTo(target)
            }
        } catch (e: Exception) {
            tmp.delete()
            AppLogger.warning(TAG, "download ${target.name} failed: ${e.message}")
            false
        }
    }

    /** The paired-device token, stored exactly as EventPollService reads it. */
    private fun deviceToken(context: Context): String? {
        val p = context.getSharedPreferences("peacock-frontend", Context.MODE_PRIVATE)
        val id = p.getString("active_device", "") ?: ""
        if (id.isBlank()) return null
        val stored = p.getString("device_token_$id", null) ?: return null
        return try {
            val parts = stored.split(":", limit = 2)
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = (ks.getEntry("peacock_device_token", null)
                as KeyStore.SecretKeyEntry).secretKey as SecretKey
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key,
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
