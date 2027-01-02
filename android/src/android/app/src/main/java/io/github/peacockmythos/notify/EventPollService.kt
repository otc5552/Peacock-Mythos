package io.github.peacockmythos.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Base64
import com.openminis.app.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps event notifications arriving while the app is in the background:
 * a foreground service polls the bridge events endpoint with the paired
 * device token and posts one notification per new event, sharing the
 * seen/cursor state with the in-app poller so nothing repeats.
 */
class EventPollService : Service() {
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "تنبيهات بيكوك",
                NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, CHANNEL)
            .setContentTitle("Peacock Mythos")
            .setContentText("متصل · جاهز")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(41, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(41, note)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) {
            running = true
            thread = Thread { loop() }.apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        thread?.interrupt()
        super.onDestroy()
    }

    private fun loop() {
        while (running) {
            val delay = try { pollOnce() } catch (_: Exception) { 120_000L }
            try { Thread.sleep(delay) } catch (_: InterruptedException) { return }
        }
    }

    private fun prefs() = getSharedPreferences("peacock-frontend", MODE_PRIVATE)

    private fun deviceToken(): String? {
        val p = prefs()
        val id = p.getString("active_device", "") ?: ""
        if (id.isBlank()) return null
        val stored = p.getString("device_token_$id", null) ?: return null
        return try {
            val parts = stored.split(":", limit = 2)
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = (ks.getEntry("peacock_device_token", null)
                as KeyStore.SecretKeyEntry).secretKey as SecretKey
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key,
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)),
                Charsets.UTF_8)
        } catch (_: Exception) { null }
    }

    private fun pollPendingJob(server: String) {
        val p = prefs()
        val job = p.getString("pending_job", "") ?: ""
        if (job.isBlank() || server.isBlank()) return
        try {
            val conn = (URL("$server/agent/chat?id=" + URLEncoder.encode(job, "UTF-8"))
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000; readTimeout = 10_000
                deviceToken()?.let { setRequestProperty("Authorization", "Bearer $it") }
            }
            if (conn.responseCode !in 200..299) return
            val st = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            if (st.optString("status") == "done") {
                val reply = st.optJSONObject("result")?.optString("reply").orEmpty()
                notify("خلصت المهمة 🦚", reply.ifBlank { "افتح التطبيق شوف النتيجة" }, "job-$job")
                // Keep pending_job: the app itself clears it after showing
                // the reply, so reopening still restores the result.
                p.edit().putString("pending_job_notified", job).apply()
            }
        } catch (_: Exception) { }
    }

    private fun pollOnce(): Long {
        val p = prefs()
        if (!p.getBoolean("app_notifications_on", true)) return 300_000L
        // Peacock Mythos: fixed address only; overwrite retired saved values.
        val server = com.openminis.app.laptop.LaptopAddress.FIXED
        p.edit().putString("tunnel_addr", server).putString("server", server).apply()
        if ((p.getString("pending_job_notified", "") ?: "") != (p.getString("pending_job", "") ?: "")) pollPendingJob(server)
        val cursor = p.getString("events_cursor", "") ?: ""
        val url = "$server/agent/events?limit=100" +
            if (cursor.isNotBlank())
                "&since=" + URLEncoder.encode(cursor, "UTF-8") else ""
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            deviceToken()?.let { setRequestProperty("Authorization", "Bearer $it") }
        }
        val code = conn.responseCode
        if (code == 404) return 600_000L
        if (code !in 200..299) return 120_000L
        val body = conn.inputStream.bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        val root = try { JSONObject(body) } catch (_: Exception) {
            return 120_000L
        }
        val events = root.optJSONArray("events") ?: JSONArray()
        val seeded = p.getBoolean("events_seeded", false)
        val seen = mutableSetOf<String>()
        try {
            val arr = JSONArray(p.getString("seen_events", "[]"))
            for (i in 0 until arr.length()) seen.add(arr.optString(i))
        } catch (_: Exception) { }
        var newest = cursor
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            val key = e.optString("id").ifBlank {
                e.optString("type") + "|" + e.optString("title") + "|" +
                    e.optString("ts")
            }
            val stamp = e.optString("ts")
            if (stamp.isNotBlank() && stamp > newest) newest = stamp
            if (key in seen) continue
            seen.add(key)
            if (!seeded) continue
            notify(e.optString("title").ifBlank { "تنبيه من بيكوك" },
                e.optString("body").ifBlank { e.optString("detail") }, key)
        }
        val capped = JSONArray()
        seen.toList().takeLast(300).forEach { capped.put(it) }
        p.edit().putString("seen_events", capped.toString())
            .putString("events_cursor", newest)
            .putBoolean("events_seeded", true).apply()
        return 30_000L
    }

    private fun notify(title: String, body: String, key: String) {
        val open = PendingIntent.getActivity(
            this, key.hashCode(), Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, CHANNEL)
            .setContentTitle(title.take(80))
            .setContentText(body.take(160))
            .setStyle(Notification.BigTextStyle().bigText(body.take(500)))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(key.hashCode(), note)
    }

    companion object {
        private const val CHANNEL = "peacock_events"
    }
}
