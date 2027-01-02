package io.github.peacockmythos.feed

import android.content.Context
import android.util.Base64
import com.openminis.app.laptop.LaptopAddress
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pulls the owner's bridge feed (memory, goals, tasks, events) into the
 * local FeedStore so the Feed tab shows real posts instead of staying
 * empty: the tab only ever read local files, and nothing wrote the
 * bridge feed into them. Owner-only on the bridge side; a public
 * install gets a refusal and keeps its local feed. Duplicates are
 * dropped by title+body, so re-syncing never reposts.
 */
object BridgeFeedSync {
    private const val TAG = "BridgeFeed"
    @Volatile private var running = false

    suspend fun sync(context: Context): Int = withContext(Dispatchers.IO) {
        if (running) return@withContext 0
        running = true
        try {
            syncLocked(context.applicationContext)
        } catch (e: Exception) {
            AppLogger.warning(TAG, "feed sync failed: ${e.message}")
            0
        } finally {
            running = false
        }
    }

    private fun syncLocked(context: Context): Int {
        val token = deviceToken(context) ?: return 0
        val conn = (URL("${LaptopAddress.FIXED}/app/feed?limit=30").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $token")
        }
        if (conn.responseCode !in 200..299) {
            AppLogger.warning(TAG, "feed list refused: HTTP ${conn.responseCode}")
            return 0
        }
        val root = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        val items = root.optJSONArray("items") ?: return 0
        val drafts = mutableListOf<FeedStore.Draft>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val title = clean(item.optString("title").trim())
            if (title.isEmpty()) continue
            val detail = clean(item.optString("detail").trim())
            val source = item.optString("source").trim()
            val type = when (source) {
                "memory" -> "memory"
                "goal" -> "goal"
                "event" -> "reminder"
                else -> "brief"
            }
            val label = when (source) {
                "memory" -> "ذاكرة"
                "goal" -> "هدف"
                "event" -> "حدث"
                "eco" -> "مهمة"
                else -> "خلاصة"
            }
            drafts += FeedStore.Draft(
                title = title.take(80),
                type = type,
                emoji = "",
                body = detail.ifEmpty { title },
                source = listOf(label),
            )
        }
        val written = FeedStore.appendBridge(drafts)
        if (written > 0) AppLogger.info(TAG, "synced $written feed post(s)")
        return written
    }


    /** Bridge details can carry raw JSON; show the human summary instead. */
    private fun clean(raw: String): String {
        var text = raw
        val summary = Regex("\"summary_ar\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(text)
        if (summary != null) {
            text = summary.groupValues[1]
                .replace("\\n", "\n").replace("\\\"", "\"")
        } else if (text.startsWith("{") || text.startsWith("[")) {
            text = ""
        }
        return text.replace(Regex("\\s*:\\s*(done|ok|error|failed)\\s*$"), "").trim()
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
