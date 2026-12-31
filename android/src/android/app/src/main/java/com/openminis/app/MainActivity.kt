package com.openminis.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.security.KeyStore
import java.time.Instant
import java.time.OffsetDateTime
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.net.URL
import java.util.concurrent.Executors
import com.openminis.app.laptop.LaptopAddress
import com.openminis.app.laptop.publishedAddress
import android.widget.ImageView
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Peacock Mythos 4.5 — light Arabic RTL frontend.
 *
 * Black/gold window: circular peacock avatar header, mustard user
 * bubbles, dark grey replies, rounded composer and a side drawer.
 * Messages go to the agent API; sensitive actions return an approval
 * card here and only run after the user approves. Level D actions
 * (irreversible) need a separate explicit two-step confirmation.
 * No internal addresses, hosts or secrets are ever shown in the UI.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var statusView: TextView

    // The one visible way to take an update: he asked twice for a button that
    // downloads and installs, instead of a check that says nothing when it fails.
    private lateinit var updateButton: Button
    @Volatile private var updateVersion = ""
    @Volatile private var updateUrl = ""
    @Volatile private var updating = false
    private var avatarView: PeacockAvatarView? = null
    private var offlineNotice: TextView? = null
    private lateinit var scroll: ScrollView
    private lateinit var messagesBox: LinearLayout
    private lateinit var input: EditText
    private lateinit var sendButton: Button
    private lateinit var cloudLine: TextView
    private lateinit var drawer: View
    private lateinit var scrim: View
    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val history = mutableListOf<Pair<String, String>>()
    @Volatile private var busyState = false

    /** Busy also drives the peacock under the last message: it appears when a
     *  request starts and leaves the moment the reply lands. One property, so
     *  every path that starts or ends work gets the same behaviour. */
    private var busy: Boolean
        get() = busyState
        set(value) {
            busyState = value
            runOnUiThread { if (value) showThinking() else hideThinking() }
        }

    private var ecoMode = false
    @Volatile private var eventsRunning = false
    private var eventsThread: Thread? = null
    @Volatile private var reconnectRunning = false
    private var reconnectThread: Thread? = null
    @Volatile private var connected = false
@Volatile private var cloudOn = true
    @Volatile private var agentState = "جاهز"
    @Volatile private var modelReady = false
    @Volatile private var queueDraining = false
    // Set when the bridge answered 401: no probe, no drain, no retry until the
    // device pairs again. The loop that filled the chat with «جارٍ التفكير» ends here.
    @Volatile private var authBlocked = false
    @Volatile private var rePairRunning = false
    private var thinkingBubble: TextView? = null

    // Peacock Mythos: connection is user-configured and paired, never
    // embedded. A saved device (name + address) is selected in
    // settings; its token lives only as Keystore-encrypted text.
    private val server: String
        get() {
            val resolved = run {
                val tunnel = prefs.getString(KEY_TUNNEL_ADDR, "") ?: ""
                if (tunnel.isNotBlank()) return@run normalizeServer(tunnel)
                normalizeServer(activeDevice()?.optString("address").orEmpty()
                    .ifBlank { prefs.getString(KEY_SERVER, "") ?: "" })
            }
            // Every source of the laptop's address meets here, so this is where the app
            // learns it: no address is written into the repository, and a build that was
            // given none still knows the real one as soon as it is paired or saved.
            LaptopAddress.learn(resolved)
            return resolved
        }

    /** Second path when the quick tunnel is dead: the laptop's own address, as the app
     *  knows it (learned from pairing, or given to the build). No machine is named here;
     *  a build that was told nothing falls back to loopback and simply does not switch. */
    private fun tailscaleFallback(): String = LaptopAddress.current()

    /** After a failed request, if we were pointed at a trycloudflare address,
     *  switch the saved address to the Tailscale one so the next attempt has a
     *  real chance. Returns true when it switched. */
    private fun fallBackToTailscale(): Boolean {
        val current = server
        val fb = tailscaleFallback()
        if (fb == LaptopAddress.LOOPBACK) return false
        if (current == fb) return false
        if (!current.contains(".trycloudflare.com") && !current.contains(".ts.net")) return false
        prefs.edit().putString(KEY_TUNNEL_ADDR, "").putString(KEY_SERVER, fb).apply()
        val id = prefs.getString(KEY_ACTIVE_DEVICE, "") ?: ""
        if (id.isNotBlank()) {
            val devices = savedDevices()
            for (i in 0 until devices.length()) {
                val d = devices.optJSONObject(i) ?: continue
                if (d.optString("id") == id) d.put("address", fb)
            }
            prefs.edit().putString(KEY_DEVICES, devices.toString()).apply()
        }
        return true
    }

    private fun activeDevice(): JSONObject? {
        val id = prefs.getString(KEY_ACTIVE_DEVICE, "") ?: ""
        val devices = savedDevices()
        for (i in 0 until devices.length()) {
            val d = devices.optJSONObject(i) ?: continue
            if (d.optString("id") == id) return d
        }
        return if (devices.length() > 0) devices.optJSONObject(0) else null
    }

    private fun savedDevices(): JSONArray = try {
        JSONArray(prefs.getString(KEY_DEVICES, "[]"))
    } catch (_: Exception) { JSONArray() }

    private fun saveDevices(devices: JSONArray, activeId: String) {
        prefs.edit().putString(KEY_DEVICES, devices.toString())
            .putString(KEY_ACTIVE_DEVICE, activeId)
            .putString(KEY_SERVER,
                normalizeServer(devices.let {
                    for (i in 0 until it.length()) {
                        val d = it.optJSONObject(i) ?: continue
                        if (d.optString("id") == activeId)
                            return@let d.optString("address")
                    }
                    ""
                }))
            .apply()
    }

    /** Device token, decrypted with an AndroidKeystore key. Null when
     *  unpaired or when secure storage is unavailable: never plain. */
    private fun deviceToken(): String? {
        val id = activeDevice()?.optString("id").orEmpty()
        if (id.isBlank()) return null
        val stored = prefs.getString(KEY_TOKEN_PREFIX + id, null) ?: return null
        return decryptToken(stored)
    }

    private fun storeDeviceToken(deviceId: String, token: String): Boolean {
        val encrypted = encryptToken(token) ?: return false
        prefs.edit().putString(KEY_TOKEN_PREFIX + deviceId, encrypted).apply()
        return true
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return gen.generateKey()
    }

    private fun encryptToken(token: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val body = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(body, Base64.NO_WRAP)
    } catch (_: Exception) { null }

    private fun decryptToken(stored: String): String? = try {
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(cipher.doFinal(
                Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        }
    } catch (_: Exception) { null }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("peacock-frontend", MODE_PRIVATE)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        // Light window: warm off-white bars with dark icons, so the status bar and
        // the navigation bar belong to the same quiet ground as the chat.
        window.statusBarColor = Color.rgb(251, 248, 242)
        window.navigationBarColor = Color.rgb(251, 248, 242)
        @Suppress("DEPRECATION")
        run {
            var flags = window.decorView.systemUiVisibility
            if (Build.VERSION.SDK_INT >= 23) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = flags
        }
        setContentView(buildUi())
        loadHistory()
        if (history.isEmpty()) {
            addBubble("assistant",
                "أهلًا بك 🦚 أنا بيكوك ميثوس ٤٫٥، أنفّذ الأوامر فعليًا: الملفات والأوامر والبحث والمنظومة. اكتب طلبك، وسيظهر لك الأمر الحساس في بطاقة موافقة قبل تنفيذه.")
        } else {
            history.forEach { (role, text) -> addBubble(role, text) }
        }
        createNotificationChannel()
        requestPhonePermissions()
        explainNotificationsOnce()
        restorePendingState()
        startEventPolling()
        startReconnectLoop()
        startAutoPair()
        checkHealth()
        checkUpdate(silent = true)
        // A font size he set from chat survives the restart.
        prefs.getFloat(KEY_FONT_SCALE, 1f).takeIf { it != 1f }?.let { setFontScale(it) }
        if (server.isBlank()) showOfflineNoticeOnce()
        // Automation hook, for the emulator run that proves the phone reaches
        // the laptop: `adb shell am start -n com.peacockai.mythos/.MainActivity
        // --es prompt "..."` types that request and sends it. Only an intent
        // that carries the extra can trigger it, so a normal launch is unchanged.
        // A pending request can arrive two ways: an intent extra (a short
        // ASCII prompt survives `am start`) or a preference the harness wrote
        // (Arabic does not survive the adb shell, which split "اقرأ الملف" into
        // a package name - measured 21:35). The preference is read first.
        val pendingPref = prefs.getString(KEY_PENDING_PROMPT, "") ?: ""
        val pendingIntent = intent?.getStringExtra("prompt") ?: ""
        val pending = pendingPref.ifBlank { pendingIntent }
        if (pending.isNotBlank()) {
            input.postDelayed({
                // Log what the harness cannot see from outside: whether the
                // send actually started, and if it did not, why. A silent
                // no-op here cost a whole measurement round (26 Dec 02:36:
                // 29 cases, zero requests reached the backend).
                android.util.Log.i("PeacockChat", "pending prompt, busy=" + busy)
                input.setText(pending)
                if (busy) {
                    android.util.Log.i("PeacockChat", "busy, prompt kept for later")
                } else {
                    prefs.edit().putString(KEY_PENDING_PROMPT, "").apply()
                    send()
                }
            }, 1200)
        }
        if (pending.isBlank()) {
            input.postDelayed({ resumePendingJob() }, 1500)
        }
        showGateIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        if (::statusView.isInitialized) checkHealth()
        io.execute { pollEventsOnce() }
        maybeCheckUpdate()
    }

    override fun onDestroy() {
        eventsRunning = false
        eventsThread?.interrupt()
        reconnectRunning = false
        reconnectThread?.interrupt()
        super.onDestroy()
    }

    /** Restore a pending approval card / unfinished task note and any
     *  queued messages after the process was killed. */
    private fun restorePendingState() {
        try {
            val raw = prefs.getString(KEY_PENDING_APPROVAL, "") ?: ""
            if (raw.isNotBlank()) {
                val saved = JSONObject(raw)
                val age = System.currentTimeMillis() - saved.optLong("saved_at")
                val approval = saved.optJSONObject("approval")
                if (approval != null && age in 0..1_800_000L &&
                    !isApprovalDecided(approval.optString("id"),
                        prefs.getString(KEY_DECIDED_APPROVALS, "") ?: "")) {
                    addBubble("assistant", "توجد موافقة كانت في انتظارك:")
                    addApprovalCard(approval, saved.optString("why"))
                } else {
                    prefs.edit().remove(KEY_PENDING_APPROVAL).apply()
                }
            }
        } catch (_: Exception) {
            prefs.edit().remove(KEY_PENDING_APPROVAL).apply()
        }
        try {
            val raw = prefs.getString(KEY_PENDING_TASK, "") ?: ""
            if (raw.isNotBlank()) {
                val task = JSONObject(raw)
                addBubble("assistant",
                    "كانت هناك مهمة تعمل قبل إغلاق التطبيق: " +
                    sanitizeUiText(task.optString("goal").take(160)) +
                    "\nسأتابع حالتها فور عودة الاتصال.")
            }
        } catch (_: Exception) { }
        try {
            val rawDecision = prefs.getString(KEY_PENDING_DECISION, "") ?: ""
            if (rawDecision.isNotBlank()) {
                val d = JSONObject(rawDecision)
                addBubble("assistant", "يوجد قرار موافقة كان ينتظر الاتصال، وسأرسله الآن.")
                decideApproval(d.optString("id"), d.optBoolean("approved"),
                    d.optBoolean("explicit"))
            }
        } catch (_: Exception) { }
        if (pendingQueue().length() > 0) showOfflineNoticeOnce()
    }

    private fun pendingQueue(): JSONArray = try {
        JSONArray(prefs.getString(KEY_PENDING_QUEUE, "[]"))
    } catch (_: Exception) { JSONArray() }

    private fun saveQueue(queue: JSONArray) {
        prefs.edit().putString(KEY_PENDING_QUEUE, queue.toString()).apply()
    }

    private fun enqueueMessage(text: String, eco: Boolean) {
        val queue = pendingQueue()
        queue.put(JSONObject()
            .put("id", System.currentTimeMillis().toString() + "-" + queue.length())
            .put("text", text).put("eco", eco)
            .put("ts", System.currentTimeMillis()).put("attempts", 0))
        // Bounded queue: oldest beyond 50 are dropped, never unbounded.
        val capped = JSONArray()
        for (i in maxOf(0, queue.length() - 50) until queue.length())
            capped.put(queue.optJSONObject(i))
        saveQueue(capped)
    }

    /** Automatic reconnect with capped exponential backoff. Probes
     *  /discover (falling back to /health), then flushes the queue. */
    private fun startReconnectLoop() {
        if (reconnectRunning) return
        reconnectRunning = true
        reconnectThread = Thread {
            var attempt = 0
            while (reconnectRunning) {
                val ok = probeConnection()
                if (ok) {
                    if (!connected) {
                        connected = true
                        runOnUiThread { checkHealth() }
                        io.execute { pollEventsOnce() }
                        runOnUiThread { resumePendingJob() }
                        drainQueue()
                    }
                    attempt = 0
                    try { Thread.sleep(30_000L) }
                    catch (_: InterruptedException) { break }
                } else {
                    connected = false
                    attempt++
                    try { Thread.sleep(backoffMs(attempt)) }
                    catch (_: InterruptedException) { break }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun probeConnection(): Boolean {
        val base = server
        if (base.isBlank()) return false
        if (authBlocked) return false
        return try {
            val (code, body) = httpGetWithCode("$base/discover", 6_000)
            if (code in 200..299) {
                val o = JSONObject(body)
                o.optBoolean("ok", true)
            } else {
                // Older bridge without /discover: /health decides.
                JSONObject(httpGet("$base/health", 6_000))
                    .optBoolean("ok", false)
            }
        } catch (_: Exception) { false }
    }

    private fun requestPhonePermissions() {
        // Microphone is requested at first use (voice button), not on
        // launch, so it never collides with the notifications dialog.
    }

    /** Arabic explanation before the system notification prompt, once. */
    private fun explainNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) return
        if (prefs.getBoolean(KEY_NOTIF_ASKED, false)) return
        prefs.edit().putBoolean(KEY_NOTIF_ASKED, true).apply()
        AlertDialog.Builder(this)
            .setTitle("🔔 إشعارات بيكوك ميثوس")
            .setMessage("سنرسل إليك إشعارًا على الهاتف عندما: تتم كتابة آمنة، " +
                "أو تكتمل مهمة، أو تفشل مهمة، أو يحتاج إجراء موافقتك. " +
                "يمكنك إيقاف الإشعارات في أي وقت من إعدادات أندرويد.")
            .setPositiveButton("تفعيل الإشعارات") { _, _ ->
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
            }
            .setNegativeButton("ليس الآن", null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int,
            permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Reflect the real permission state in settings immediately.
        if (::settingsPanel.isInitialized &&
            settingsPanel.visibility == View.VISIBLE) refreshSettings()
        if (permissions.contains(Manifest.permission.POST_NOTIFICATIONS) &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            createNotificationChannel()
            io.execute { pollEventsOnce() }
        }
    }

    // ---------- UI: black + gold, like the reference layout ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun circleButton(label: String, sizeDp: Int = 52, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 19f
            setTextColor(INK)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(DARK)
            }
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
                .apply { setMargins(dp(4), 0, dp(4), 0) }
            setOnClickListener { onClick() }
        }

    private fun buildUi(): View {
        // The peacock in space, lifted to a light wash: the picture is behind the
        // conversation, never under the words, so the text stays readable.
        val frame = FrameLayout(this).apply {
            setBackgroundResource(R.drawable.peacock_bg_light)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
        }

        // Header: clean top bar, small golden avatar + name + status
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(10), dp(8))
        }
        avatarView = PeacockAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            contentDescription = "بيكوك ميثوس"
        }
        header.addView(avatarView)
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { marginStart = dp(12) }
        }
        titleBox.addView(TextView(this).apply {
            text = "بيكوك ميثوس"
            textSize = 16.5f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
        })
        statusView = TextView(this).apply {
            text = "جارٍ التحقق…"
            textSize = 12f
            setTextColor(TEXT_DIM)
        }
        statusView.addTextChangedListener(object : TextWatcher {
            private var rewriting = false
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(e: Editable?) {
                avatarView?.invalidate()
                if (rewriting) return
                val mapped = when (e?.toString()) {
                    "جارٍ التفكير…" -> "جارٍ التفكير…"
                    "جارٍ التنفيذ…" -> "جارٍ العمل…"
                    "جاهز" -> "متصل · جاهز"
                    else -> null
                } ?: return
                rewriting = true
                statusView.text = mapped
                rewriting = false
            }
        })
        titleBox.addView(statusView)
        updateButton = Button(this).apply {
            text = "تحديث"
            textSize = 11f
            setTextColor(GOLD)
            background = rounded(Color.TRANSPARENT, 16, BUBBLE_STROKE)
            minWidth = 0; minimumWidth = 0
            setPadding(dp(10), dp(2), dp(10), dp(2))
            visibility = View.GONE
            setOnClickListener { startUpdate() }
        }
        titleBox.addView(updateButton)
        header.addView(titleBox)
        // One quiet button for everything else (new chat, settings, devices): the header
        // carries the name and the state, and nothing competes with them.
        header.addView(circleButton("⋯", 40) { toggleDrawer(true) })
        root.addView(header)


        messagesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        scroll = ScrollView(this).apply { addView(messagesBox) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Composer pill: + | مراسلة | mic | send
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(DARK, 30)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { setMargins(dp(12), dp(4), dp(12), dp(6)) }
        }
        composer.addView(circleButton("＋", 44) { plusMenu() })
        input = EditText(this).apply {
            hint = "مراسلة"
            textSize = 17f
            setTextColor(INK)
            setHintTextColor(Color.rgb(140, 130, 115))
            setBackgroundColor(Color.TRANSPARENT)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 5
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        composer.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        composer.addView(circleButton("🎙", 44) { voiceInput() })
        sendButton = Button(this).apply {
            text = "➤"
            textSize = 18f
            setTextColor(INK)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(MUSTARD)
            }
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            setOnClickListener { send() }
        }
        composer.addView(sendButton)
        // The model that answered, and the Auto Smart switch, in one line
        // above the composer: the place he looks right after sending.
        cloudLine = TextView(this).apply {
            textSize = 12f
            setTextColor(TEXT_DIM)
            setPadding(dp(22), dp(2), dp(22), 0)
            text = "بيكوك ميثوس ٤٫٥ • جارٍ التحقق…"
            setOnClickListener { toggleCloud() }
        }
        root.addView(cloudLine)
        root.addView(composer)


        frame.addView(root)

        // Drawer + scrim
        scrim = View(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener { toggleDrawer(false) }
        }
        frame.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        drawer = buildDrawer()
        drawer.visibility = View.GONE
        frame.addView(drawer, FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.84).toInt(), -1, Gravity.END))
        sectionPanel = buildSection()
        frame.addView(sectionPanel, FrameLayout.LayoutParams(-1, -1))
        settingsPanel = buildSettings()
        frame.addView(settingsPanel, FrameLayout.LayoutParams(-1, -1))
        gatePanel = buildGate()
        frame.addView(gatePanel, FrameLayout.LayoutParams(-1, -1))
        return frame
    }

    // ---------- first launch: Google, then the provider on the laptop ----------
    // The gate is the first screen of the app: the account first, the provider
    // after it, and the chat only then.
    //
    // He asked for the app to open on a Google sign-in and only then connect to the
    // provider. The account is checked on the phone; nothing about the provider
    // (address, key) is typed or stored here, because the laptop holds all of it.

    private lateinit var gatePanel: View
    private lateinit var gateStatus: TextView
    private lateinit var gateButton: Button
    private lateinit var gateSkip: Button

    private fun buildGate(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(26), dp(46), dp(26), dp(26))
        }
        page.addView(ImageView(this).apply {
            setImageResource(R.drawable.peacock_splash_icon)
            layoutParams = LinearLayout.LayoutParams(dp(136), dp(136))
            contentDescription = "بيكوك ميثوس"
        })
        page.addView(TextView(this).apply {
            text = "بيكوك ميثوس"
            textSize = 27f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
        page.addView(TextView(this).apply {
            text = "مساعدك الشخصي، يعمل بالكامل على جهازك."
            textSize = 14.5f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(22))
        })
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(DARK, 22, BUBBLE_STROKE)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        card.addView(TextView(this).apply {
            text = "الخطوة الأولى: تسجيل الدخول بحساب Google"
            textSize = 16f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = "يتم تسجيل الدخول على هذا الهاتف، ولا تُطلب كلمة المرور داخل التطبيق."
            textSize = 13.5f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(6), 0, dp(12))
        })
        gateButton = Button(this).apply {
            text = "تسجيل الدخول بجوجل"
            textSize = 16f
            setTextColor(INK)
            background = rounded(MUSTARD, 18)
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            setOnClickListener { signInWithGoogle() }
        }
        card.addView(gateButton)
        gateStatus = TextView(this).apply {
            text = "لم يتم تسجيل الدخول بعد."
            textSize = 13f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(gateStatus)
        page.addView(card)

        gateSkip = Button(this).apply {
            text = "متابعة إلى المحادثة دون تسجيل الدخول الآن"
            textSize = 13f
            setTextColor(GOLD)
            background = rounded(Color.TRANSPARENT, 14)
            visibility = View.GONE
            setOnClickListener { hideGate() }
        }
        page.addView(gateSkip)
        page.addView(TextView(this).apply {
            text = "الخطوة الثانية: الربط بمزوّد NVIDIA على جهازك يبدأ تلقائيًا بعد تسجيل الدخول."
            textSize = 12.5f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, 0)
        })
        return ScrollView(this).apply {
            isFillViewport = true
            // Opaque: the gate is its own screen, not a card floating over the chat.
            setBackgroundColor(Color.rgb(250, 247, 241))
            addView(page)
        }
    }

    /** True while the Google account that signed in is still on the phone. */
    /**
     * The sign-in is remembered, so a restart opens straight on the chat.
     *
     * It used to ask the phone for its Google accounts and drop the flag when the
     * saved address was not in the answer. Android hides accounts from apps, so that
     * answer is empty or partial on most phones, and a signed-in man was sent back to
     * the gate on every launch. The only sign-out is his own tap, or a Google account
     * that is genuinely gone, which he sees the moment a request is refused.
     */
    private fun refreshSignIn() {
        if (prefs.getBoolean(KEY_GOOGLE_SIGNED_IN, false)) return
        // A build that lost the flag but kept the account still counts as signed in.
        val saved = prefs.getString(KEY_GOOGLE_ACCOUNT, "").orEmpty()
        if (saved.isNotBlank()) {
            prefs.edit().putBoolean(KEY_GOOGLE_SIGNED_IN, true).commit()
        }
    }

    private fun signOutOfGoogle() {
        prefs.edit()
            .putBoolean(KEY_GOOGLE_SIGNED_IN, false)
            .putBoolean(KEY_GATE_DONE, false)
            .remove(KEY_GOOGLE_ACCOUNT)
            .commit()
        gatePanel.visibility = View.VISIBLE
        gateStatus.text = "تم تسجيل الخروج. سجّل الدخول بحساب Google للمتابعة."
        gateSkip.visibility = View.VISIBLE
        toast("تم تسجيل الخروج")
    }

    /** Shown at every launch until a Google account has signed in once. */
    private fun showGateIfNeeded() {
        if (!::gatePanel.isInitialized) return
        refreshSignIn()
        if (prefs.getBoolean(KEY_GOOGLE_SIGNED_IN, false)) return
        // He chose «متابعة إلى المحادثة دون تسجيل الدخول» once: that is an answer,
        // not a mistake to correct on every launch. The settings screen still
        // offers the sign-in whenever he wants it.
        if (prefs.getBoolean(KEY_GATE_DONE, false)) return
        gatePanel.visibility = View.VISIBLE
        gateStatus.text = "لم يتم تسجيل الدخول بعد."
        if (GOOGLE_WEB_CLIENT_ID.isBlank()) {
            gateStatus.text = "تسجيل الدخول بجوجل يحتاج تفعيله على جهازك أولًا."
            gateSkip.visibility = View.VISIBLE
        }
    }

    private fun hideGate() {
        prefs.edit().putBoolean(KEY_GATE_DONE, true).commit()
        if (::gatePanel.isInitialized) gatePanel.visibility = View.GONE
    }

    private fun signInWithGoogle() {
        if (GOOGLE_WEB_CLIENT_ID.isBlank()) {
            gateStatus.text = "تسجيل الدخول بجوجل يحتاج تفعيله على جهازك أولًا."
            gateSkip.visibility = View.VISIBLE
            return
        }
        gateStatus.text = "جارٍ فتح نافذة اختيار حساب Google…"
        gateButton.isEnabled = false
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val option = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(GOOGLE_WEB_CLIENT_ID)
                    .setAutoSelectEnabled(false)
                    .build()
                val request = GetCredentialRequest.Builder()
                    .addCredentialOption(option)
                    .build()
                val result = CredentialManager.create(this@MainActivity)
                    .getCredential(this@MainActivity, request)
                val credential = result.credential
                if (credential is CustomCredential &&
                    credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val token = GoogleIdTokenCredential.createFrom(credential.data)
                    onGoogleAccount(token.id, token.displayName.orEmpty())
                } else {
                    gateStatus.text = "لم يكتمل تسجيل الدخول. حاول مرة أخرى."
                    gateSkip.visibility = View.VISIBLE
                    gateButton.isEnabled = true
                }
            } catch (e: Exception) {
                gateStatus.text = "لم يكتمل تسجيل الدخول. حاول مرة أخرى."
                gateSkip.visibility = View.VISIBLE
                gateButton.isEnabled = true
            }
        }
    }

    private fun onGoogleAccount(email: String, name: String) {
        // commit(), not apply(): the answer must be on disk before anything can
        // restart the app and read it back.
        prefs.edit()
            .putBoolean(KEY_GOOGLE_SIGNED_IN, true)
            .putString(KEY_GOOGLE_ACCOUNT, email)
            .commit()
        hideGate()
        val who = if (name.isNotBlank()) "$name ($email)" else email
        addBubble("assistant", "تم تسجيل الدخول بحساب Google: " + who)
        addBubble("assistant", "جارٍ الربط بمزوّد NVIDIA على جهازك…")
        checkHealth()
    }

    private fun buildDrawer(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BLACK)
            setPadding(dp(20), dp(26), dp(20), dp(16))
        }
        panel.addView(TextView(this).apply {
            text = "بيكوك ميثوس"
            textSize = 24f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
        })
        panel.addView(TextView(this).apply {
            text = "الأقسام"
            textSize = 13f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(18), 0, dp(10))
        })
        fun item(icon: String, label: String, selected: Boolean = false,
                 action: () -> Unit): View =
            TextView(this).apply {
                text = "$icon   $label"
                textSize = 18f
                setTextColor(INK)
                if (selected) background = rounded(DARK, 18)
                setPadding(dp(16), dp(13), dp(16), dp(13))
                setOnClickListener { toggleDrawer(false); action() }
            }
        panel.addView(item("💬", "المحادثة", true) { })
        panel.addView(item("✏️", "محادثة جديدة") { newChat() })
        panel.addView(item("🧠", "الذاكرة") {
            sendText("استرجع من ذاكرتك أهم المعلومات المحفوظة عني وعن مشاريعي واعرضها") })
        panel.addView(item("📁", "ملفاتي") {
            sendText("اعرض ملفاتي") })
        panel.addView(item("🐙", "GitHub") {
            sendText("افحص مستودعاتي على GitHub واعرض آخر نشاط") })
        panel.addView(item("🏗", "مشروع معقد") {
            ecoMode = true
            toast("اكتب هدف المشروع وأرسله، وستبنيه المنظومة")
            input.requestFocus()
        })
        panel.addView(item("📰", "الموجز") { openSection("feed") })
        panel.addView(item("💡", "الأفكار") { openSection("ideas") })
        panel.addView(item("✅", "الأهداف") { openSection("goals") })
        panel.addView(item("🗂", "المكتبة") { openSection("library") })
        panel.addView(item("🧾", "سجل النشاط") { openSection("activity") })
        panel.addView(item("🧩", "المهام") { openSection("tasks") })
        panel.addView(item("🔌", "التكاملات") { openSection("integrations") })
        panel.addView(item("⚙️", "إعدادات الواجهة") { toggleSettings(true) })
        panel.addView(TextView(this).apply {
            text = "كل قسم هنا يُنفَّذ فعليًا."
            textSize = 14f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(18), 0, dp(10))
        })
        panel.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bottom.addView(circleButton("✏️", 54) { newChat() })
        bottom.addView(Button(this).apply {
            text = "🔍  بحث"
            textSize = 16f
            setTextColor(INK)
            background = rounded(DARK, 28)
            layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f)
                .apply { setMargins(dp(8), 0, dp(8), 0) }
            setOnClickListener {
                toggleDrawer(false)
                input.setText("ابحث في الويب عن: ")
                input.setSelection(input.text.length)
                input.requestFocus()
            }
        })
        bottom.addView(circleButton("⚙️", 54) { toggleDrawer(false); toggleSettings(true) })
        panel.addView(bottom)
        return ScrollView(this).apply { setBackgroundColor(BLACK); addView(panel) }
    }

    private fun toggleDrawer(open: Boolean) {
        drawer.visibility = if (open) View.VISIBLE else View.GONE
        scrim.visibility = if (open) View.VISIBLE else View.GONE
    }

    private fun toast(msg: String) =
        Toast.makeText(this, sanitizeUiText(msg), Toast.LENGTH_SHORT).show()

    private fun quickActions() {
        val labels = arrayOf(
            "🖥 الحالة", "🐙 افحص GitHub", "📁 ملفاتي",
            "🔍 بحث في الويب", "🏗 مشروع معقد بالمنظومة", "⚙️ إعدادات الواجهة")
        AlertDialog.Builder(this)
            .setTitle("تنفيذ")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> sendText("اعرض التاريخ والوقت وحالة بيكوك ميثوس")
                    1 -> sendText("افحص مستودعاتي على GitHub واعرض آخر نشاط")
                    2 -> sendText("اعرض ملفاتي")
                    3 -> { input.setText("ابحث في الويب عن: ")
                           input.setSelection(input.text.length); input.requestFocus() }
                    4 -> { ecoMode = true
                           toast("اكتب هدف المشروع وأرسله، وستبنيه المنظومة")
                           input.requestFocus() }
                    5 -> toggleSettings(true)
                }
            }.show()
    }

    private fun plusMenu() {
        val labels = arrayOf(
            "📄 إرفاق ملف", "📍 إرسال موقعي",
            "👤 جهة اتصال", "📅 حدث في التقويم", "⚙️ تنفيذ")
        AlertDialog.Builder(this)
            .setTitle("إضافة")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> {
                        val intent = Intent(Intent.ACTION_GET_CONTENT)
                            .setType("*/*")
                            .addCategory(Intent.CATEGORY_OPENABLE)
                        @Suppress("DEPRECATION")
                        startActivityForResult(intent, 43)
                    }
                    1 -> sendLocation()
                    2 -> {
                        requestPermissions(
                            arrayOf(Manifest.permission.READ_CONTACTS), 7)
                        @Suppress("DEPRECATION")
                        startActivityForResult(Intent(Intent.ACTION_PICK,
                            android.provider.ContactsContract.Contacts.CONTENT_URI), 45)
                    }
                    3 -> {
                        requestPermissions(
                            arrayOf(Manifest.permission.WRITE_CALENDAR), 7)
                        val intent = Intent(Intent.ACTION_INSERT)
                            .setData(android.provider.CalendarContract.Events.CONTENT_URI)
                            .putExtra(android.provider.CalendarContract.Events.TITLE,
                                "موعد من بيكوك ميثوس")
                        startActivity(intent)
                    }
                    4 -> quickActions()
                }
            }.show()
    }

    private fun sendLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 7)
            toast("فعّل صلاحية الموقع ثم حاول مرة أخرى")
            return
        }
        try {
            val lm = getSystemService(LOCATION_SERVICE)
                as android.location.LocationManager
            val loc = lm.getLastKnownLocation(
                android.location.LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(
                    android.location.LocationManager.NETWORK_PROVIDER)
            if (loc != null) {
                input.setText("موقعي الحالي: ${loc.latitude}, ${loc.longitude} — ")
                input.setSelection(input.text.length)
            } else toast("الموقع غير جاهز بعد، شغّل تحديد الموقع ثم حاول مرة أخرى")
        } catch (_: Exception) { toast("لا أستطيع قراءة الموقع الآن") }
    }

    private fun voiceInput() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7)
            toast("فعّل صلاحية الميكروفون للإملاء الصوتي ثم حاول مرة أخرى")
            return
        }
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "تحدّث")
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, 42)
        } catch (_: Exception) {
            toast("التعرف الصوتي غير متاح على هذا الجهاز")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && resultCode == RESULT_OK) {
            val said = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!said.isNullOrBlank()) {
                input.setText(said)
                input.setSelection(said.length)
            }
        }
        if (resultCode == RESULT_OK && requestCode == 43) {
            val uri = data?.data
            if (uri != null) uploadAttachment(uri)
        }
        if (resultCode == RESULT_OK && requestCode == 45) {
            val uri = data?.data
            var name = ""
            if (uri != null) {
                try {
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(
                                android.provider.ContactsContract.Contacts.DISPLAY_NAME)
                            if (idx >= 0) name = c.getString(idx) ?: ""
                        }
                    }
                } catch (_: Exception) { }
            }
            input.setText("جهة الاتصال التي اخترتها: $name — ")
            input.setSelection(input.text.length)
        }
    }

    /** Real attachment upload: multipart to the bridge upload point
     *  with the paired device token and honest percent progress.
     *  Falls back to /upload only when /agent/upload is absent. */
    private fun uploadAttachment(uri: Uri) {
        if (server.isBlank()) { toast("أكمل إعداد الاتصال أولًا من الإعدادات"); return }
        var name = "ملف"
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Exception) { }
        if (size > 100L * 1024 * 1024) {
            toast("حجم الملف أكبر من ١٠٠ ميجابايت، ولا أستطيع رفعه"); return
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val bubble = addBubble("assistant", "جارٍ رفع المرفق… ٠٪")
        io.execute {
            try {
                var lastPct = -1
                fun sendTo(path: String): Pair<Int, String> {
                    val stream = contentResolver.openInputStream(uri)
                        ?: throw IOException("unreadable")
                    return stream.use {
                        httpUpload("$server$path", name, mime, it, size) { pct ->
                        if (pct != lastPct) {
                            lastPct = pct
                            runOnUiThread {
                                bubble.text = "جارٍ رفع المرفق… $pct٪"
                            }
                        }
                        }
                    }
                }
                var (code, body) = sendTo("/agent/upload")
                if (code == 404) {
                    val retry = sendTo("/upload"); code = retry.first; body = retry.second
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                val o = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                val stored = o.optString("name")
                    .ifBlank { o.optString("file_name") }
                    .ifBlank { o.optString("filename") }.ifBlank { name }
                val ref = o.optString("id").ifBlank { o.optString("file_id") }
                runOnUiThread {
                    bubble.text = "تم رفع المرفق ✅ " + sanitizeUiText(stored)
                    val prefix = "المرفق المرفوع: " + stored +
                        (if (ref.isNotBlank()) " (مرجع: $ref)" else "") +
                        "\nحلّل هذا المرفق وأخبرني بأهم ما فيه: "
                    input.setText(prefix + input.text.toString())
                    input.setSelection(input.text.length)
                    input.requestFocus()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    bubble.text = "لا أستطيع رفع المرفق الآن. " +
                        "تأكد من الاتصال ثم حاول مرة أخرى."
                }
            }
        }
    }

    /** Authenticated download through the system download manager:
     *  the token travels in a header, never in the visible address. */
    private fun downloadFile(fname: String) {
        if (server.isBlank()) { toast("أكمل إعداد الاتصال أولًا من الإعدادات"); return }
        try {
            val request = DownloadManager.Request(
                Uri.parse("$server/agent/file?name=" + Uri.encode(fname)))
                .setTitle(sanitizeUiText(fname))
                .setDescription("بيكوك ميثوس ٤٫٥")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fname.substringAfterLast('/'))
            deviceToken()?.let {
                request.addRequestHeader("Authorization", "Bearer $it")
            }
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager)
                .enqueue(request)
            toast("بدأ التنزيل")
        } catch (_: Exception) { toast("لا أستطيع بدء التنزيل الآن") }
    }

    /** Which runtime answers: the bridge, or nanoMuse's own. */
    private fun runtimeMode(): String =
        prefs.getString(KEY_RUNTIME, RUNTIME_BRIDGE) ?: RUNTIME_BRIDGE

    /** The bridge is up and rejects this device's pairing token. */
    private class UnauthorizedException : IOException("unauthorized")

    /** Marks a turn that the nanoMuse runtime already answered. */
    private class NanoTurnDone : RuntimeException("nanoMuse turn finished")

    /**
     * One turn through nanoMuse's own runtime.
     *
     * Returns the answer, or null when the switch is on but the runtime is not wired in
     * this build: then the caller falls back to the bridge rather than leaving him with
     * a dead screen. Wired properly in the next step; the shape is here so the branch
     * above never has to change again.
     */
    private var nanoVm: com.openminis.app.ui.chat.ChatViewModel? = null

    /** nanoMuse's own chat runtime, built by hand: this app has no dependency graph. */
    private fun nanoViewModel(): com.openminis.app.ui.chat.ChatViewModel? {
        nanoVm?.let { return it }
        return try {
            val sessionId = "peacock-" + (prefs.getString(KEY_ACTIVE_DEVICE, "") ?: "local")
            val chatRepo = com.openminis.app.data.repository.ChatRepository(
                com.openminis.app.data.db.AppDatabase.getInstance(applicationContext).chatDao())
            val providerRepo = com.openminis.app.data.repository.ProviderRepository(applicationContext)
            // Built directly: this Activity is not a ViewModelStoreOwner, so there is no
            // store to ask. The runtime does not need one to run a turn.
            val vm = com.openminis.app.ui.chat.ChatViewModel(
                sessionId, chatRepo, providerRepo, applicationContext)
            nanoVm = vm
            vm
        } catch (_: Exception) {
            null
        }
    }

    /**
     * One turn through nanoMuse's runtime, and the answer it produced.
     *
     * The message goes in through sendMessage, which is the runtime's own entry, and the
     * answer is read back from `messages` until a fresh assistant line has content and is
     * no longer streaming. Null means "no answer", and the caller falls back to the
     * bridge rather than leaving him with a dead screen.
     */
    /**
     * The provider entry nanoMuse's runtime needs, filled from the bridge it is already
     * paired with: base URL and key, no typing and no pasting. Idempotent, and it refreshes
     * the key each time in case the laptop's key file changed.
     */
    private fun ensureNanoProvider() {
        val endpoint = try {
            JSONObject(httpGet("$server/agent/model-endpoint", 8_000))
        } catch (_: Exception) {
            return
        }
        val base = endpoint.optString("base_url").trim()
        if (base.isBlank()) return
        val key = endpoint.optString("api_key").trim()
        try {
            val repo = com.openminis.app.data.repository.ProviderRepository(applicationContext)
            if (!prefs.getBoolean(KEY_NANO_PROVIDER, false)) {
                repo.addInstance(com.openminis.app.data.model.ProviderInstance(
                    id = NANO_PROVIDER_ID,
                    label = "بيكوك ميثوس على جهازي",
                    providerType = com.openminis.app.data.model.ProviderType.openAI,
                    credentialType = com.openminis.app.data.model.ProviderCredential.apiKey,
                    customBaseURL = base,
                    appendV1Suffix = false,
                ))
                prefs.edit().putBoolean(KEY_NANO_PROVIDER, true).apply()
            }
            // The seed carries a model name meant for the bridge on 8080. Point the entry
            // at the name the endpoint says it serves, or the turn comes back as an error
            // bubble instead of an answer.
            val served = endpoint.optString("model").trim()
            if (served.isNotBlank()) {
                // replaceEntries writes the instance's model list in one call, so the
                // entry carries the name the endpoint actually serves.
                repo.replaceEntries(NANO_PROVIDER_ID, listOf(
                    com.openminis.app.data.model.LLMModel(
                        id = served, displayName = served, provider = "peacock-laptop")))
                repo.entriesFor(NANO_PROVIDER_ID).firstOrNull()?.let {
                    repo.lastUsedEntryId = it.id
                }
            }
            if (key.isNotBlank()) repo.saveApiKey(NANO_PROVIDER_ID, key)
        } catch (_: Exception) {
            // No provider, no in-app answer: the caller falls back to the bridge.
        }
    }

    private fun nanoMuseTurn(text: String): String? {
        val vm = nanoViewModel() ?: return null
        ensureNanoProvider()
        return try {
            val before = vm.messages.value.count { it.role == "assistant" }
            vm.nmSendLocalOnly(text)
            val deadline = System.currentTimeMillis() + 180_000
            while (System.currentTimeMillis() < deadline) {
                val fresh = vm.messages.value.filter { it.role == "assistant" }.drop(before)
                val last = fresh.lastOrNull()
                if (last != null && last.content.isNotBlank() && !last.isStreaming) {
                    return last.content
                }
                Thread.sleep(250)
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun addBubble(role: String, text: String): TextView {
        val mine = role == "user"
        val bubble = TextView(this).apply {
            this.text = sanitizeUiText(text)
            textSize = 16f
            setTextColor(if (mine) INK else TEXT_MAIN)
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
            // His words sit on the sand; the assistant answers on a quiet card with a
            // hairline edge, so the two never read as the same voice.
            background = if (mine) rounded(MUSTARD, 20)
            else rounded(DARK, 20, BUBBLE_STROKE)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            maxWidth = (resources.displayMetrics.widthPixels * 0.80).toInt()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.START else Gravity.END
            setPadding(dp(2), dp(5), dp(2), dp(5))
            addView(bubble)
        }
        messagesBox.addView(row)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        return bubble
    }

    /** A file the tool created is the one thing worth a button under a reply.
     *
     *  The step card used to print the tool names, each step summary and the raw
     *  output. He asked for a chat, not a console: the sentence above already says
     *  what happened, so only the download survives.
     */
    private fun addFileButtons(steps: JSONArray?) {
        if (steps == null || steps.length() == 0) return
        val seen = HashSet<String>()
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            val out = step.optString("output").trim()
            val fname = Regex("FILE:([^\\n]+)").find(out)
                ?.groupValues?.get(1)?.trim().orEmpty()
            if (fname.isEmpty() || !seen.add(fname)) continue
            // On the assistant's side, quiet: a file it made is part of its answer,
            // not something he said, and it must not look like a message from him.
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(dp(2), dp(2), dp(2), dp(6))
            }
            row.addView(Button(this).apply {
                text = "⬇️ فتح / تحميل ${sanitizeUiText(fname)}"
                textSize = 14f
                setTextColor(GOLD_LIGHT)
                background = rounded(DARK, 16, BUBBLE_STROKE)
                minWidth = 0; minimumWidth = 0
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { downloadFile(fname) }
            })
            messagesBox.addView(row)
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** The thinking peacock: the golden art he already gave us, breathing under the
     *  last message while the laptop works. It is removed the moment a reply lands,
     *  so it never sits there pretending to think. */
    private var thinkingView: View? = null

    private fun showThinking() {
        if (!::messagesBox.isInitialized) return
        val existing = thinkingView
        if (existing != null && existing.parent != null) return
        val view = PeacockThinkingView(this)
        val lp = LinearLayout.LayoutParams(dp(76), dp(76))
            .apply { setMargins(dp(4), dp(6), 0, dp(2)) }
        view.layoutParams = lp
        messagesBox.addView(view)
        thinkingView = view
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun hideThinking() {
        val view = thinkingView ?: return
        thinkingView = null
        if (::messagesBox.isInitialized) messagesBox.removeView(view)
    }

    /**
     * Approval card. Level C: one explicit tap. Level D (irreversible
     * delete / payment / sensitive): a visually distinct red card with
     * a plain-Arabic risk explanation and TWO steps — "أنا موافق
     * صراحة" first, then a separate final confirmation. Rejecting at
     * any step stops execution. Only the final step sends
     * explicit_approved=true (with confirm_level="D") to the backend.
     */
    private fun addApprovalCard(approval: JSONObject, why: String) {
        val id = approval.optString("id")
        // A decision already made (even in an earlier session) never
        // shows its card again.
        if (isApprovalDecided(id, prefs.getString(KEY_DECIDED_APPROVALS, "") ?: ""))
            return
        val explicit = isExplicitApproval(
            approval.optString("level"), approval.optBoolean("requires_explicit"))
        // Persist the pending card so a killed process can restore it
        // (bridge-side it expires after 30 minutes either way).
        try {
            prefs.edit().putString(KEY_PENDING_APPROVAL, JSONObject()
                .put("approval", approval).put("why", why)
                .put("saved_at", System.currentTimeMillis()).toString()).apply()
        } catch (_: Exception) { }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (explicit)
                rounded(Color.rgb(46, 10, 10), 22, Color.rgb(220, 60, 50))
            else rounded(Color.rgb(255, 249, 238), 22, GOLD)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { setMargins(0, dp(5), 0, dp(7)) }
        }
        card.addView(TextView(this).apply {
            text = if (explicit)
                "⛔ موافقة صريحة منفصلة — إجراء لا يمكن التراجع عنه"
            else "⚠️ محتاج موافقتك قبل التنفيذ"
            textSize = 16f
            setTextColor(if (explicit) Color.rgb(176, 40, 30) else GOLD_LIGHT)
            typeface = Typeface.DEFAULT_BOLD
        })
        if (explicit) card.addView(TextView(this).apply {
            text = "هذا إجراء خطير: حذف نهائي أو دفع أو أمر حساس، " +
                "ولا يمكن التراجع عنه بعد التنفيذ. اقرأ التفاصيل جيدًا، " +
                "وموافقتك هنا منفصلة عن أي موافقة عادية."
            textSize = 14.5f
            setTextColor(Color.rgb(120, 45, 35))
            setPadding(0, dp(6), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = sanitizeUiText(approval.optString("summary")) +
                if (why.isNotBlank()) "\n" + sanitizeUiText(why) else ""
            textSize = 15f
            setTextColor(INK)
            setPadding(0, dp(6), 0, dp(10))
        })
        val status = TextView(this).apply {
            textSize = 13.5f
            setTextColor(Color.rgb(160, 50, 40))
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(status)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val approveBtn = Button(this).apply {
            text = if (explicit) "أنا موافق صراحة" else "✅ وافق ونفّذ"
            setTextColor(INK)
            background = rounded(
                if (explicit) Color.rgb(150, 35, 28) else MUSTARD, 20)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { setMargins(dp(4), 0, dp(4), 0) }
        }
        val rejectBtn = Button(this).apply {
            text = "⛔ ارفض ووقّف"
            setTextColor(INK)
            background = rounded(Color.rgb(236, 231, 221), 20)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { setMargins(dp(4), 0, dp(4), 0) }
        }
        var armed = false
        var decided = false
        fun finish(approved: Boolean, explicitFlag: Boolean) {
            if (decided) return  // no double tap, ever
            decided = true
            approveBtn.isEnabled = false; rejectBtn.isEnabled = false
            approveBtn.setOnClickListener(null)
            rejectBtn.setOnClickListener(null)
            prefs.edit().remove(KEY_PENDING_APPROVAL).apply()
            if (id.isNotBlank()) prefs.edit().putString(
                KEY_DECIDED_APPROVALS,
                withApprovalDecided(
                    prefs.getString(KEY_DECIDED_APPROVALS, "") ?: "", id)).apply()
            // Card disappears for good once decided.
            messagesBox.removeView(card)
            decideApproval(id, approved = approved, explicit = explicitFlag)
        }
        approveBtn.setOnClickListener {
            if (decided) return@setOnClickListener
            if (explicit && !armed) {
                // Step 1 of 2: arm only, nothing is sent yet.
                armed = true
                status.text = "خطوة أخيرة: اضغط «تأكيد نهائي» ليُنفَّذ، " +
                    "أو «ارفض ووقّف» ليُلغى تمامًا."
                status.visibility = View.VISIBLE
                approveBtn.text = "⛔ تأكيد نهائي: نفّذ"
                approveBtn.background =
                    rounded(Color.rgb(200, 40, 30), 20)
            } else {
                finish(approved = true, explicitFlag = explicit)
            }
        }
        rejectBtn.setOnClickListener {
            finish(approved = false, explicitFlag = false)
        }
        row.addView(approveBtn); row.addView(rejectBtn)
        card.addView(row)
        messagesBox.addView(card)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- history (small, local, window only) ----------

    private fun loadHistory() {
        try {
            val arr = JSONArray(prefs.getString(KEY_HISTORY, "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val role = o.getString("role")
                val text = o.getString("text")
                // Old builds saved a repeated offline bubble per retry.
                // The header status carries that state now; drop them.
                if (role == "assistant" &&
                    (text.startsWith("غير متصل الآن") ||
                     text.startsWith("غير متصل بسبب"))) continue
                history.add(role to text)
            }
        } catch (_: Exception) { history.clear() }
    }

    /** Keeps the window small and the memory long: the oldest turns fold into a
     *  short digest that still travels with the next question, so he can come back
     *  to a thread hours later and be understood without a wall of old messages. */
    private fun compressHistory() {
        if (history.size <= 24) return
        val drop = history.size - 16
        val digest = history.take(drop).joinToString("؛ ") { (role, text) ->
            val who = if (role == "user") "هو" else "بيكوك ميثوس"
            who + ": " + text.replace("\n", " ").trim().take(70)
        }
        val merged = (prefs.getString(KEY_HISTORY_SUMMARY, "").orEmpty() + " " + digest)
            .replace(Regex("\\s+"), " ").trim().takeLast(1800)
        prefs.edit().putString(KEY_HISTORY_SUMMARY, merged).apply()
        repeat(drop) { if (history.isNotEmpty()) history.removeAt(0) }
    }

    private fun saveHistory() {
        compressHistory()
        val arr = JSONArray()
        history.takeLast(60).forEach { (role, text) ->
            arr.put(JSONObject().put("role", role).put("text", text.take(6000)))
        }
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    private fun newChat() {
        if (busy) return
        saveQueue(JSONArray())
        history.clear(); saveHistory()
        offlineNotice = null
        messagesBox.removeAllViews()
        addBubble("assistant", "محادثة جديدة 🦚 اكتب طلبك وسننفّذه.")
    }

    // ---------- real sections from the agent backend ----------

    private lateinit var sectionPanel: LinearLayout
    private lateinit var sectionTitle: TextView
    private lateinit var sectionBody: LinearLayout

    private fun toggleSection(section: String?) {
        if (!::sectionPanel.isInitialized) return
        sectionPanel.visibility = if (section == null) View.GONE else View.VISIBLE
    }

    private fun buildSection(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BLACK)
            setPadding(dp(18), dp(20), dp(18), dp(14))
            visibility = View.GONE
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(circleButton("→", 48) { toggleSection(null) })
        sectionTitle = TextView(this).apply {
            textSize = 23f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), 0, 0, 0)
        }
        head.addView(sectionTitle)
        panel.addView(head)
        sectionBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        panel.addView(ScrollView(this).apply { addView(sectionBody) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        return panel
    }

    private fun sectionCard(title: String, detail: String,
                            actionLabel: String? = null,
                            action: (() -> Unit)? = null) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(DARK, 20)
            setPadding(dp(15), dp(12), dp(15), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { setMargins(0, dp(5), 0, dp(5)) }
        }
        card.addView(TextView(this).apply {
            text = sanitizeUiText(title)
            textSize = 16f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
        })
        if (detail.isNotBlank()) card.addView(TextView(this).apply {
            text = sanitizeUiText(detail)
            textSize = 14f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(5), 0, 0)
        })
        if (actionLabel != null && action != null) {
            card.addView(Button(this).apply {
                text = sanitizeUiText(actionLabel)
                textSize = 14.5f
                setTextColor(INK)
                background = rounded(MUSTARD, 16)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { setMargins(0, dp(9), 0, 0) }
                setOnClickListener { action() }
            })
        }
        sectionBody.addView(card)
    }

    private fun openSection(section: String) {
        toggleDrawer(false)
        toggleSection(section)
        sectionTitle.text = when (section) {
            "feed" -> "📰 الموجز"
            "ideas" -> "💡 الأفكار"
            "goals" -> "✅ الأهداف"
            "library" -> "🗂 المكتبة"
            "tasks" -> "🧩 المهام"
            "integrations" -> "🔌 التكاملات"
            else -> "🧾 سجل النشاط"
        }
        sectionBody.removeAllViews()
        sectionCard("جارٍ التحميل…", "")
        if (section == "tasks") { openTasks(); return }
        if (section == "integrations") { openIntegrations(); return }
        io.execute {
            try {
                val o = JSONObject(httpGet("$server/app/$section", 15_000))
                val items = o.optJSONArray("items") ?: JSONArray()
                runOnUiThread {
                    sectionBody.removeAllViews()
                    if (section == "goals") {
                        sectionCard("هدف جديد", "اكتب هدفك واحفظه",
                            "➕ إضافة هدف") { addGoalDialog() }
                    }
                    if (items.length() == 0) {
                        sectionCard("فارغ حتى الآن",
                            "لا يوجد محتوى هنا الآن، وسيظهر عندما يكون هناك عمل أو ملفات أو أهداف.")
                    }
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i)
                        if (item == null) {
                            sectionCard(items.optString(i), "")
                            continue
                        }
                        when (section) {
                            "feed" -> sectionCard(
                                item.optString("kind") + ": " + item.optString("title"),
                                item.optString("detail"))
                            "ideas" -> sectionCard(item.optString("title"),
                                item.optString("detail"), "▶ تنفيذ الفكرة") {
                                toggleSection(null)
                                sendText(item.optString("prompt"))
                            }
                            "goals" -> sectionCard(
                                (if (item.optBoolean("done")) "✅ " else "🎯 ") +
                                    item.optString("title"),
                                item.optString("detail"),
                                if (item.optBoolean("done")) "إعادة كهدف نشط"
                                else "تعليم كمنجز") {
                                goalAction(item.optString("id"))
                            }
                            "library" -> sectionCard(item.optString("name"),
                                "الحجم: ${item.optLong("size")} بايت",
                                "⬇️ فتح / تحميل") {
                                downloadFile(item.optString("name"))
                            }
                            else -> sectionCard(item.optString("title"),
                                item.optString("detail"))
                        }
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    sectionBody.removeAllViews()
                    sectionCard("غير متصل", "افتح الإعدادات ← الاتصال والاقتران، واكتب العنوان والمنفذ ورمز الاقتران، واضغط اقتران.")
                }
            }
        }
    }

    private fun addGoalDialog() {
        val field = EditText(this).apply { hint = "ما هدفك؟" }
        AlertDialog.Builder(this)
            .setTitle("هدف جديد")
            .setView(field)
            .setPositiveButton("حفظ") { _, _ ->
                val title = field.text.toString().trim()
                if (title.isNotEmpty()) io.execute {
                    try {
                        httpPost("$server/app/goals", JSONObject()
                            .put("action", "add").put("title", title)
                            .toString(), 15_000)
                        runOnUiThread { openSection("goals") }
                    } catch (_: Exception) {
                        runOnUiThread { toast("لا أستطيع حفظ الهدف الآن") }
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun goalAction(id: String) {
        io.execute {
            try {
                httpPost("$server/app/goals", JSONObject()
                    .put("action", "toggle").put("id", id).toString(), 15_000)
                runOnUiThread { openSection("goals") }
            } catch (_: Exception) {
                runOnUiThread { toast("لا أستطيع تحديث الهدف الآن") }
            }
        }
    }

    /**
     * Tasks: real state only — scheduled tasks and complex-project
     * tasks, split active/past, with pause/resume where the backend
     * supports it, plus the emergency stop-all / resume.
     */
    private fun openTasks() {
        io.execute {
            val status = try {
                JSONObject(httpGet("$server/agent/status", 10_000))
            } catch (_: Exception) { null }
            val scheduled = try {
                JSONObject(httpGet("$server/scheduler/tasks", 10_000))
                    .optJSONArray("tasks") ?: JSONArray()
            } catch (_: Exception) { JSONArray() }
            val eco = try {
                JSONObject(httpGet("$server/eco/status", 10_000))
                    .optJSONArray("eco_tasks") ?: JSONArray()
            } catch (_: Exception) { JSONArray() }
            runOnUiThread {
                sectionBody.removeAllViews()
                if (status == null && scheduled.length() == 0 &&
                    eco.length() == 0) {
                    sectionCard("غير متصل", "افتح الإعدادات ← الاتصال والاقتران، واكتب العنوان والمنفذ ورمز الاقتران، واضغط اقتران.")
                    return@runOnUiThread
                }
                val stopped = status?.optBoolean("stopped") == true
                sectionCard(
                    if (stopped) "⛔ كل الوكلاء متوقفون" else "✅ الوكلاء يعملون",
                    if (stopped) "لن تُنفَّذ مهام جديدة حتى تستأنف."
                    else "يمكنك إيقاف كل شيء فورًا في أي وقت.",
                    if (stopped) "▶ استئناف الكل" else "⛔ إيقاف الكل فورًا") {
                    agentStopResume(stopped)
                }
                val active = mutableListOf<JSONObject>()
                val past = mutableListOf<JSONObject>()
                for (i in 0 until scheduled.length()) {
                    val t = scheduled.optJSONObject(i) ?: continue
                    if (t.optBoolean("enabled")) active.add(t) else past.add(t)
                }
                val ecoActive = mutableListOf<JSONObject>()
                val ecoPast = mutableListOf<JSONObject>()
                for (i in 0 until eco.length()) {
                    val t = eco.optJSONObject(i) ?: continue
                    if (t.optString("status") in
                        listOf("done", "error", "failed")) ecoPast.add(t)
                    else ecoActive.add(t)
                }
                if (active.isNotEmpty() || ecoActive.isNotEmpty())
                    sectionCard(
                        "🟢 مهام نشطة (${active.size + ecoActive.size})", "")
                active.forEach { t ->
                    sectionCard("⏰ " + t.optString("name").ifBlank { "مهمة مجدولة" },
                        "الحالة: " + taskStatusAr(t.optString("status")) +
                            " — نُفِّذت ${t.optInt("run_count")} مرة",
                        "⏸ إيقاف مؤقت") { schedulerEnable(t.optString("id"), false) }
                }
                ecoActive.forEach { t ->
                    sectionCard("🏗 " + t.optString("goal").take(120),
                        "الحالة: " + taskStatusAr(t.optString("status")),
                        if (t.optString("project_id").isNotBlank())
                            "▶ استئناف المهمة" else null) {
                        ecoResume(t.optString("id"))
                    }
                }
                if (past.isNotEmpty() || ecoPast.isNotEmpty())
                    sectionCard(
                        "🕘 مهام سابقة (${past.size + ecoPast.size})", "")
                past.forEach { t ->
                    sectionCard("⏰ " + t.optString("name").ifBlank { "مهمة مجدولة" },
                        "الحالة: " + taskStatusAr(t.optString("status")) +
                            " — نُفِّذت ${t.optInt("run_count")} مرة",
                        "▶ استئناف") { schedulerEnable(t.optString("id"), true) }
                }
                ecoPast.forEach { t ->
                    sectionCard("🏗 " + t.optString("goal").take(120),
                        "الحالة: " + taskStatusAr(t.optString("status")))
                }
            }
        }
    }

    private fun agentStopResume(currentlyStopped: Boolean) {
        io.execute {
            try {
                httpPost(
                    if (currentlyStopped) "$server/agent/resume"
                    else "$server/agent/stop-all",
                    JSONObject().toString(), 15_000)
                runOnUiThread {
                    toast(if (currentlyStopped) "تم استئناف العمل"
                          else "تم إيقاف كل شيء فورًا")
                    openSection("tasks")
                }
            } catch (_: Exception) {
                runOnUiThread { toast("لا أستطيع التنفيذ الآن، حاول مرة أخرى") }
            }
        }
    }

    private fun schedulerEnable(id: String, enabled: Boolean) {
        io.execute {
            try {
                httpPost("$server/scheduler/enable",
                    JSONObject().put("id", id).put("enabled", enabled)
                        .toString(), 15_000)
                runOnUiThread { openSection("tasks") }
            } catch (_: Exception) {
                runOnUiThread { toast("لا أستطيع تحديث المهمة الآن") }
            }
        }
    }

    private fun ecoResume(id: String) {
        toast("جارٍ استئناف المهمة، وسيستغرق ذلك بعض الوقت…")
        io.execute {
            try {
                httpPost("$server/eco/resume",
                    JSONObject().put("id", id).toString(), 7_200_000)
                runOnUiThread { toast("أكملت المهمة مرحلتها"); openSection("tasks") }
            } catch (_: Exception) {
                runOnUiThread { toast("توقفت المهمة، راجع حالتها في المهام") }
            }
        }
    }

    /**
     * Integrations: real status only (مربوط / يحتاج إعداد), never any
     * secret. Defensive: tries the documented app endpoint, then the
     * agent one; if neither answers, says so honestly and shows no
     * invented list.
     */
    private fun openIntegrations() {
        io.execute {
            var items: JSONArray? = null
            for (path in listOf("/app/integrations", "/agent/integrations")) {
                try {
                    val (code, body) = httpGetWithCode("$server$path", 10_000)
                    if (code in 200..299) {
                        val o = JSONObject(body)
                        items = o.optJSONArray("integrations")
                            ?: o.optJSONArray("items") ?: JSONArray()
                        break
                    }
                } catch (_: Exception) { }
            }
            val found = items
            runOnUiThread {
                sectionBody.removeAllViews()
                if (found == null) {
                    sectionCard("حالة التكاملات غير متاحة الآن",
                        "لا أستطيع جلب الحالة الحقيقية، ولن أعرض قائمة " +
                            "غير مؤكدة. حاول مرة أخرى بعد قليل.")
                    return@runOnUiThread
                }
                if (found.length() == 0) {
                    sectionCard("لا توجد تكاملات معرّفة بعد", "")
                    return@runOnUiThread
                }
                for (i in 0 until found.length()) {
                    val item = found.optJSONObject(i) ?: continue
                    // Whitelist display fields only: name/status/detail.
                    // Anything secret-shaped from the backend is dropped.
                    val id = item.optString("id")
                    val name = item.optString("name_ar")
                        .ifBlank { item.optString("name") }
                        .ifBlank { id }
                    val detail = item.optString("status_detail_ar")
                        .ifBlank { item.optString("detail") }
                        .ifBlank { item.optString("setup_hint") }
                    val google = id in setOf("gmail", "calendar", "drive")
                    val needsSetup =
                        item.optString("status") == "setup_required"
                    sectionCard(
                        integrationStatusAr(item.optString("status")) +
                            " — " + name,
                        detail,
                        if (google && needsSetup) "🔗 ربط Google"
                        else null) {
                        if (google && needsSetup) connectGoogle()
                    }
                }
                sectionCard("تسجيل الدخول بنفسك",
                    "أي تكامل يحتاج إعدادًا، يتم تسجيل الدخول إليه بنفسك " +
                        "ولن نطلب منك كلمة مرور أو رمزًا في المحادثة أبدًا.")
            }
        }
    }

    /**
     * Google linking: the backend opens Google's official consent
     * page in a browser (the callback must land there);
     * the owner approves personally. No password/code/token is
     * ever typed in the app or chat.
     */
    private fun connectGoogle() {
        toast("جارٍ تجهيز شاشة موافقة Google…")
        io.execute {
            val msg = try {
                val body = httpPost(
                    "$server/integrations/google/start",
                    "{\"open_browser\":true}", 20_000)
                JSONObject(body).optString("detail_ar")
                    .ifBlank { "وافق بنفسك على شاشة Google الرسمية" }
            } catch (e: Exception) {
                // 409 setup_required carries the one remaining step.
                val raw = e.message ?: ""
                val json = raw.substringAfter(": ", "")
                try {
                    JSONObject(json).optString("detail_ar")
                        .ifBlank { "الربط يحتاج إعداد Google أولًا" }
                } catch (_: Exception) {
                    "الربط يحتاج إعداد Google أولًا"
                }
            }
            runOnUiThread {
                toast(msg)
                openIntegrations()
            }
        }
    }

    // ---------- interface settings: general only, no internals ----------

    private lateinit var settingsPanel: View
    private lateinit var settingsStatus: TextView
    private lateinit var connDetailView: TextView
    private lateinit var addressField: EditText
    private lateinit var portField: EditText
    private lateinit var deviceNameField: EditText
    private lateinit var pairCodeField: EditText
    private lateinit var devicesBox: LinearLayout
    private lateinit var approvalModeView: TextView
    private lateinit var notifView: TextView

    private fun toggleSettings(open: Boolean) {
        if (!::settingsPanel.isInitialized) return
        settingsPanel.visibility = if (open) View.VISIBLE else View.GONE
        if (open) refreshSettings()
    }

    /**
     * The model that answered and the switch that decides whether the cloud
     * pool is used at all. The bridge does the switching between providers;
     * this line only names the product and lets him turn it off.
     */
    private fun refreshCloudLine() {
        val base = server
        if (base.isBlank()) {
            if (::cloudLine.isInitialized) cloudLine.text = "بيكوك ميثوس ٤٫٥ • لا يوجد جهاز متصل"
            return
        }
        io.execute {
            val text = try {
                val o = JSONObject(httpGet("$base/cloud/status", 8_000)).optJSONObject("cloud")
                cloudOn = o?.optBoolean("enabled", true) ?: true
                val lane = o?.optJSONObject("last")?.optString("lane").orEmpty()
                val reachable = o?.optBoolean("reachable", false) ?: false
                when {
                    !cloudOn -> "بيكوك ميثوس ٤٫٥ • الموديل المحلي (السحابة متوقفة — اضغط للتشغيل)"
                    !reachable -> "بيكوك ميثوس ٤٫٥ • الموديل المحلي (السحابة غير متاحة الآن)"
                    lane == "cloud" -> "بيكوك ميثوس ٤٫٥ • تلقائي"
                    lane == "local" -> "بيكوك ميثوس ٤٫٥ • الموديل المحلي"
                    else -> "بيكوك ميثوس ٤٫٥ • تلقائي وجاهز"
                }
            } catch (_: Exception) { "بيكوك ميثوس ٤٫٥ • لا أستطيع قراءة الحالة" }
            runOnUiThread { if (::cloudLine.isInitialized) cloudLine.text = text }
        }
    }

    /** Auto Smart on/off. The bridge keeps routing; this is only the switch. */
    private fun toggleCloud() {
        val base = server
        if (base.isBlank()) { toast("لا يوجد جهاز متصل"); return }
        val wanted = !cloudOn
        toast(if (wanted) "جارٍ تشغيل السحابة…" else "جارٍ إيقاف السحابة…")
        io.execute {
            try {
                httpPost("$base/cloud/config",
                    JSONObject().put("enabled", wanted).toString(), 15_000)
                cloudOn = wanted
            } catch (_: Exception) { }
            refreshCloudLine()
        }
    }

    private fun refreshSettings() {
        val mode = prefs.getString(KEY_APPROVAL, "sensitive")
        approvalModeView.text = if (mode == "always")
            "الوضع الحالي: اسألني قبل كل تنفيذ"
        else "الوضع الحالي: اسألني قبل الأوامر الحساسة بس"
        notifView.text = if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED)
            "الإشعارات: مفعّلة" else "الإشعارات: غير مفعّلة"
        if (::addressField.isInitialized && addressField.text.isBlank()) {
            val (host, port) = splitAddress(server)
            addressField.setText(host.ifBlank { LaptopAddress.host() })
            portField.setText(port.ifBlank { "8080" })
        }
        if (::deviceNameField.isInitialized && deviceNameField.text.isBlank())
            deviceNameField.setText(
                activeDevice()?.optString("name").orEmpty().ifBlank { "موبايلي" })
        refreshDevicesBox()
        refreshCloudLine()
        settingsStatus.text = "جارٍ التحقق…"
        io.execute {
            val text = try {
                if (server.isBlank()) "الخدمة غير متاحة الآن"
                else {
                    val o = JSONObject(httpGet("$server/health", 8_000))
                    connected = o.optBoolean("ok", false)
                    val loaded = o.optBoolean("gemma_loaded", false) ||
                        o.optBoolean("model_ready", false) ||
                        o.optString("model_state") == "ready"
                    val running = o.optJSONObject("queue")
                        ?.optBoolean("running", false) == true ||
                        o.optString("agent_state") == "running"
                    val owner = o.optBoolean("owner_mode", false)
                    modelReady = loaded
                    agentState = statusWord(connected, busy, running)
                    when {
                        !connected -> "الخدمة غير متاحة الآن"
                        running -> "جارٍ التنفيذ…"
                        loaded -> "متصل ✅ جاهز"
                        else -> "متصل ✅"
                    }
                }
            } catch (_: Exception) { connected = false; "الخدمة غير متاحة الآن" }
            runOnUiThread {
                settingsStatus.text = text
                if (::connDetailView.isInitialized) {
                    val paired = deviceToken() != null
                    connDetailView.text =
                        "حالة الخدمة: " + if (connected) "متصلة" else "غير متاحة الآن" +
                        "\nالنموذج: " + if (connected && modelReady) "جاهز"
                            else if (connected) "جارٍ التفكير…" else "—" +
                        "\nالوكيل: " + agentState +
                        "\nالاقتران: " + if (paired) "مقترن ✅" else "غير مقترن" +
                        "\nفي الانتظار: " + pendingQueue().length() + " رسالة"
                }
            }
        }
    }

    private fun fieldHint(parent: LinearLayout, hint: String,
                          numeric: Boolean = false): EditText {
        val field = EditText(this).apply {
            this.hint = hint
            textSize = 15f
            setTextColor(INK)
            setHintTextColor(TEXT_DIM)
            background = rounded(Color.rgb(246, 242, 234), 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { setMargins(0, dp(8), 0, 0) }
        }
        parent.addView(field)
        return field
    }

    private fun enteredAddress(): String = joinAddress(
        addressField.text.toString(), portField.text.toString())

    /** Probe GET /discover on the entered address before saving. */
    private fun discoverEntered() {
        val base = enteredAddress()
        if (base.isBlank()) { toast("اكتب العنوان أولًا"); return }
        toast("جارٍ الفحص…")
        io.execute {
            val msg = try {
                val (code, body) = httpGetWithCode("$base/discover", 8_000)
                when {
                    code in 200..299 -> {
                        val o = JSONObject(body)
                        val name = sanitizeUiText(
                            o.optString("name").ifBlank { "بيكوك ميثوس" })
                        "تم العثور عليه ✅ $name" +
                            if (o.optBoolean("pairing", true))
                                " — جاهز للاقتران" else ""
                    }
                    code == 404 -> "تم الوصول، لكن الاكتشاف غير متاح بعد. " +
                        "جرّب الاقتران أو احفظ العنوان."
                    else -> "غير متصل ❌ تأكد من العنوان والمنفذ"
                }
            } catch (_: Exception) {
                "غير متصل ❌ تأكد من العنوان والمنفذ"
            }
            runOnUiThread { toast(msg) }
        }
    }

    private fun saveEnteredAddress(pairedToken: String? = null,
                                   pairedId: String = "") {
        val base = enteredAddress()
        if (base.isBlank()) { toast("اكتب العنوان أولًا"); return }
        val name = deviceNameField.text.toString().trim()
            .ifBlank { "جهازي" }
        val devices = savedDevices()
        var id = pairedId
        var found = -1
        for (i in 0 until devices.length()) {
            val d = devices.optJSONObject(i) ?: continue
            if (d.optString("address") == base ||
                (id.isNotBlank() && d.optString("id") == id)) { found = i; break }
        }
        if (id.isBlank()) id = if (found >= 0)
            devices.optJSONObject(found).optString("id")
            else "dev-" + System.currentTimeMillis()
        val entry = JSONObject().put("id", id).put("name", name)
            .put("address", base)
        if (found >= 0) devices.put(found, entry) else devices.put(entry)
        if (pairedToken != null && !storeDeviceToken(id, pairedToken)) {
            toast("لا أستطيع حفظ الاقتران بأمان على هذا الجهاز")
            return
        }
        saveDevices(devices, id)
        connected = false
        refreshSettings(); checkHealth()
        io.execute { pollEventsOnce() }
        drainQueue()
    }

    /** Pair with the temporary code shown on the desktop panel.
     *  POST /pair {code, device_name} -> {token, device_id}. */
    private fun pairEntered() {
        val base = enteredAddress()
        val code = pairCodeField.text.toString().trim()
        if (base.isBlank()) { toast("اكتب العنوان أولًا"); return }
        if (code.isBlank()) { toast("اكتب رمز الاقتران المؤقت"); return }
        val name = deviceNameField.text.toString().trim().ifBlank { "موبايلي" }
        toast("جارٍ الاقتران…")
        io.execute {
            try {
                val payload = JSONObject().put("code", code)
                    .put("pairing_code", code)
                    .put("device_name", name).put("name", name).toString()
                var (status, body) = httpPostWithCode("$base/pair", payload, 15_000)
                if (status == 404) {
                    val retry = httpPostWithCode(
                        "$base/pairing/claim", payload, 15_000)
                    status = retry.first; body = retry.second
                }
                if (status !in 200..299) throw IOException("HTTP $status")
                val o = JSONObject(body)
                val token = o.optString("token")
                    .ifBlank { o.optString("device_token") }
                    .ifBlank { o.optString("access_token") }
                if (token.isBlank()) throw IOException("no token")
                val id = o.optString("device_id").ifBlank { o.optString("id") }
                runOnUiThread {
                    pairCodeField.setText("")
                    saveEnteredAddress(pairedToken = token, pairedId = id)
                    toast("تم الاقتران ✅ متصل")
                }
            } catch (_: Exception) {
                runOnUiThread {
                    toast("لم يتم الاقتران. تأكد من الرمز والعنوان وحاول مرة أخرى.")
                }
            }
        }
    }

    private fun refreshDevicesBox() {
        if (!::devicesBox.isInitialized) return
        devicesBox.removeAllViews()
        val devices = savedDevices()
        if (devices.length() == 0) {
            devicesBox.addView(TextView(this).apply {
                text = "لا توجد أجهزة محفوظة بعد."
                textSize = 13.5f
                setTextColor(TEXT_DIM)
                setPadding(0, dp(8), 0, 0)
            })
            return
        }
        val activeId = activeDevice()?.optString("id").orEmpty()
        for (i in 0 until devices.length()) {
            val d = devices.optJSONObject(i) ?: continue
            val id = d.optString("id")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            row.addView(TextView(this).apply {
                text = (if (id == activeId) "✅ " else "") +
                    sanitizeUiText(d.optString("name").ifBlank { "جهاز" })
                textSize = 15f
                setTextColor(INK)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (id != activeId) row.addView(Button(this).apply {
                text = "تبديل"; textSize = 13f
                setTextColor(INK)
                background = rounded(MUSTARD, 14)
                setOnClickListener {
                    saveDevices(savedDevices(), id)
                    addressField.setText(""); portField.setText("")
                    connected = false
                    refreshSettings(); checkHealth(); drainQueue()
                }
            })
            row.addView(Button(this).apply {
                text = "حذف"; textSize = 13f
                setTextColor(INK)
                background = rounded(Color.rgb(236, 231, 221), 14)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("حذف الجهاز المحفوظ؟")
                        .setMessage("سيُحذف من هذا التطبيق فقط، " +
                            "وستحتاج اقترانًا جديدًا إذا عدت إليه.")
                        .setPositiveButton("احذف") { _, _ ->
                            val kept = JSONArray()
                            val all = savedDevices()
                            for (j in 0 until all.length()) {
                                val e = all.optJSONObject(j) ?: continue
                                if (e.optString("id") != id) kept.put(e)
                            }
                            prefs.edit().remove(KEY_TOKEN_PREFIX + id).apply()
                            val next = if (kept.length() > 0)
                                kept.optJSONObject(0).optString("id") else ""
                            saveDevices(kept, next)
                            addressField.setText(""); portField.setText("")
                            connected = false
                            refreshSettings(); checkHealth()
                        }
                        .setNegativeButton("إلغاء", null).show()
                }
            })
            devicesBox.addView(row)
        }
    }

    private fun buildSettings(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BLACK)
            setPadding(dp(20), dp(22), dp(20), dp(16))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(circleButton("→", 48) { toggleSettings(false) })
        head.addView(TextView(this).apply {
            text = "⚙️ إعدادات الواجهة"
            textSize = 23f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), 0, 0, 0)
        })
        panel.addView(head)
        panel.addView(TextView(this).apply {
            text = "🦚 بيكوك ميثوس"
            textSize = 15f
            setTextColor(GOLD_LIGHT)
            setPadding(0, dp(8), 0, dp(14))
        })

        fun card(title: String): LinearLayout {
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(DARK, 22)
                setPadding(dp(16), dp(13), dp(16), dp(13))
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { setMargins(0, dp(5), 0, dp(5)) }
            }
            c.addView(TextView(this).apply {
                text = title
                textSize = 16.5f
                setTextColor(INK)
                typeface = Typeface.DEFAULT_BOLD
            })
            panel.addView(c)
            return c
        }
        fun action(parent: LinearLayout, label: String, gold: Boolean = false,
                   onClick: () -> Unit) {
            parent.addView(Button(this).apply {
                text = label
                textSize = 15f
                setTextColor(INK)
                background = rounded(if (gold) MUSTARD else Color.rgb(236, 231, 221), 18)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { setMargins(0, dp(8), 0, 0) }
                setOnClickListener { onClick() }
            })
        }

        val conn = card("الحالة")
        settingsStatus = TextView(this).apply {
            text = "جارٍ التحقق…"
            textSize = 15f
            setTextColor(TEXT_MAIN)
            setPadding(0, dp(6), 0, 0)
        }
        conn.addView(settingsStatus)
        connDetailView = TextView(this).apply {
            textSize = 14f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(6), 0, 0)
        }
        conn.addView(connDetailView)
        action(conn, "تحديث الحالة", true) { refreshSettings(); checkHealth() }
        // Re-pairing from here needs nothing but this tap: no reinstall, no new code.
        action(conn, "إعادة الاقتران", true) {
            authBlocked = false
            autoPairStop = false
            toast("جارٍ إعادة الاقتران…")
            io.execute { rePairOnce() }
        }

        val account = card("حساب Google")
        val signedIn = prefs.getBoolean(KEY_GOOGLE_SIGNED_IN, false)
        val who = prefs.getString(KEY_GOOGLE_ACCOUNT, "").orEmpty()
        account.addView(TextView(this).apply {
            text = if (signedIn && who.isNotBlank())
                "مسجل الدخول: " + who + "\nيبقى تسجيل الدخول محفوظًا بعد إغلاق التطبيق، ولا يُطلب مرة أخرى إلا إذا سجّلت الخروج أو أُزيل الحساب من الهاتف."
            else "لم يتم تسجيل الدخول بعد."
            textSize = 13.5f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(6), 0, 0)
        })
        if (signedIn) action(account, "تسجيل الخروج من Google") { signOutOfGoogle() }

        val pairing = card("الاتصال والاقتران")
        pairing.addView(TextView(this).apply {
            text = "اكتب العنوان والمنفذ، وأجرِ اقترانًا بالرمز " +
                "المؤقت الذي يظهر عندك. يُحفظ الاقتران بأمان " +
                "على هذا الهاتف فقط."
            textSize = 13.5f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(6), 0, 0)
        })
        addressField = fieldHint(pairing, "العنوان")
        portField = fieldHint(pairing, "المنفذ", numeric = true)
        deviceNameField = fieldHint(pairing, "اسم الجهاز")
        pairCodeField = fieldHint(pairing, "رمز الاقتران المؤقت")
        action(pairing, "🔍 فحص الاكتشاف") { discoverEntered() }
        action(pairing, "🔗 اقتران", true) { pairEntered() }
        action(pairing, "حفظ العنوان") {
            saveEnteredAddress(); toast("تم الحفظ ✅")
        }
        pairing.addView(TextView(this).apply {
            text = "الأجهزة المحفوظة"
            textSize = 15f
            setTextColor(GOLD_LIGHT)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(14), 0, 0)
        })
        devicesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        pairing.addView(devicesBox)

        val notif = card("الإشعارات")
        notif.addView(TextView(this).apply {
            text = "إشعار على الهاتف عندما تتم كتابة آمنة، أو مهمة " +
                "تكتمل، أو مهمة تفشل، أو إجراء يحتاج موافقتك. " +
                "كل حدث يصلك مرة واحدة فقط."
            textSize = 13.5f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(6), 0, 0)
        })
        notifView = TextView(this).apply {
            textSize = 15f
            setTextColor(TEXT_MAIN)
            setPadding(0, dp(6), 0, 0)
        }
        notif.addView(notifView)
        action(notif, "تفعيل الإشعارات") {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
                // Android 13+ runtime permission first; opening system
                // settings at the same time would bury this dialog.
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
            } else {
                try {
                    startActivity(Intent(
                        android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,
                            packageName))
                } catch (_: Exception) { }
            }
        }

        val appr = card("الموافقة على التنفيذ")
        approvalModeView = TextView(this).apply {
            textSize = 15f
            setTextColor(TEXT_MAIN)
            setPadding(0, dp(6), 0, 0)
        }
        appr.addView(approvalModeView)
        action(appr, "اسألني قبل الأوامر الحساسة بس") {
            prefs.edit().putString(KEY_APPROVAL, "sensitive").apply()
            refreshSettings()
        }
        action(appr, "اسألني قبل كل تنفيذ") {
            prefs.edit().putString(KEY_APPROVAL, "always").apply()
            refreshSettings()
        }

        val perms = card("صلاحيات الهاتف")
        perms.addView(TextView(this).apply {
            text = "كل صلاحية لاستخدام واضح فقط، ويمكنك إيقافها في أي وقت من إعدادات أندرويد."
            textSize = 13.5f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(6), 0, 0)
        })
        fun perm(label: String, why: String, permission: String?) {
            perms.addView(TextView(this).apply {
                text = "$label — $why"
                textSize = 14.5f
                setTextColor(TEXT_MAIN)
                setPadding(0, dp(10), 0, 0)
            })
            action(perms, "تفعيل $label") {
                val needsRuntime = permission != null &&
                    Build.VERSION.SDK_INT >= 23 &&
                    !(permission == Manifest.permission.POST_NOTIFICATIONS &&
                        Build.VERSION.SDK_INT < 33) &&
                    checkSelfPermission(permission) !=
                        PackageManager.PERMISSION_GRANTED
                if (needsRuntime && permission != null) {
                    requestPermissions(arrayOf(permission), 7)
                } else {
                    try {
                        startActivity(Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")))
                    } catch (_: Exception) { }
                }
            }
        }
        perm("الإشعارات", "تنبيهك عندما تكتمل مهمة أو تحتاج موافقتك",
            Manifest.permission.POST_NOTIFICATIONS)
        perm("الميكروفون", "الإملاء الصوتي من زر الميكروفون",
            Manifest.permission.RECORD_AUDIO)
        perm("الموقع", "إرسال موقعك الحالي عند الطلب من زر +",
            Manifest.permission.ACCESS_FINE_LOCATION)
        perm("جهات الاتصال", "اختيار جهة اتصال وإرسالها إلى الوكيل من زر +",
            Manifest.permission.READ_CONTACTS)
        perm("التقويم", "إضافة حدث عند الطلب من زر +",
            Manifest.permission.WRITE_CALENDAR)

        val tok = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(DARK, 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        tok.addView(TextView(this).apply {
            text = "🔑 رمز الاتصال"
            textSize = 17f
            setTextColor(INK)
            typeface = Typeface.DEFAULT_BOLD
        })
        tok.addView(TextView(this).apply {
            text = if (accessToken().isEmpty())
"غير مسجل. الصق رمز الاتصال هنا، وبعد تسجيله يرسله التطبيق " +
                    "مع كل طلب."
            else "مسجل — يرسله التطبيق مع كل طلب."
            textSize = 14f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(6), 0, dp(10))
        })
        tok.addView(Button(this).apply {
            text = "إدخال الرمز"
            setTextColor(INK)
            background = rounded(GOLD, 16)
            setOnClickListener {
                val field = EditText(this@MainActivity).apply {
                    hint = "الصق الرمز هنا"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("رمز الاتصال")
                    .setView(field)
                    .setPositiveButton("حفظ") { _, _ ->
                        val raw = field.text.toString().trim()
                        prefs.edit()
                            .putString(KEY_TOKEN, encryptToken(raw) ?: raw)
                            .apply()
                        toast("تم حفظ الرمز")
                        toggleSettings(true)
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
        })
        val tokenStatus = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(Color.rgb(120, 110, 20))
            setPadding(0, dp(8), 0, 0)
        }
        tok.addView(tokenStatus)
        tok.addView(Button(this).apply {
            text = "اختبر الرمز"
            setTextColor(INK)
            background = rounded(DARK, 16)
            setOnClickListener {
                if (accessToken().isEmpty()) {
                    tokenStatus.text = "لا يوجد رمز محفوظ."
                    return@setOnClickListener
                }
                io.execute {
                    val msg = try {
                        val code = httpGetWithCode("$server/agent/status", 8_000).first
                        when (code) {
                            200 -> "الرمز مقبول — الجسر يقبله ✅"
                            401 -> "الرمز مرفوض — الجسر يطلب رمزًا آخر ❌"
                            403 -> "مرفوض: الجهاز ليس على الشبكة المسموحة"
                            else -> "رد غير متوقع من الجسر: $code"
                        }
                    } catch (_: Exception) {
                        "لا أستطيع الوصول إلى الجسر الآن"
                    }
                    runOnUiThread { tokenStatus.text = msg }
                }
            }
        })
        panel.addView(tok, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(12)) })

        val upd = card("التحديثات")
        action(upd, "فحص التحديثات", true) { checkUpdate(silent = false) }

        val clear = card("سجل المحادثة")
        action(clear, "مسح سجل المحادثة المحلي") {
            AlertDialog.Builder(this)
                .setTitle("مسح سجل المحادثة؟")
                .setMessage("سيُحذف سجل المحادثة من هذا التطبيق فقط.")
                .setPositiveButton("امسح") { _, _ ->
                    history.clear(); saveHistory()
                    messagesBox.removeAllViews()
                    addBubble("assistant", "تم مسح السجل 🦚 محادثة جديدة.")
                    toast("تم مسح سجل المحادثة")
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
        // Deterministic runner: no model in the loop. One command, one result,
        // exactly as typed. Deployments and fixes must not depend on the model
        // deciding to cooperate.
        val tools = card("🛠 تشغيل أمر")
        tools.addView(TextView(this).apply {
            text = "ينفّذ الأمر كما هو، دون تدخل الموديل."
            textSize = 13f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(4), 0, dp(2))
        })
        action(tools, "اكتب أمرًا وشغّله", gold = true) {
            val field = EditText(this).apply {
                hint = "powershell -NoProfile -Command ..."
                setTextColor(INK)
                setHintTextColor(TEXT_DIM)
                setSingleLine(false)
                minLines = 2
            }
            AlertDialog.Builder(this)
                .setTitle("تشغيل أمر")
                .setView(field)
                .setPositiveButton("شغّل") { _, _ ->
                    val cmd = field.text.toString().trim()
                    if (cmd.isEmpty()) {
                        toast("اكتب الأمر أولًا")
                    } else {
                        io.execute {
                            val out = try {
                                val body = JSONObject().put("command", cmd)
                                    .put("approved", true).toString()
                                val r = httpPost("$server/eco/tool", body, 300_000)
                                val o = JSONObject(r)
                                val text = o.optString("stdout")
                                    .ifBlank { o.optString("reply") }
                                    .ifBlank { o.toString() }
                                "تم ✅\n" + text.take(1500)
                            } catch (e: Exception) {
                                "فشل: " + (e.message ?: e.javaClass.simpleName)
                            }
                            runOnUiThread {
                                addBubble("assistant", sanitizeUiText(out))
                                toggleSettings(false)
                            }
                        }
                    }
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
        panel.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        panel.addView(TextView(this).apply {
            text = "كل شيء يُدار تلقائيًا، وأنت فقط اطلب ووافق على الحساس."
            textSize = 13f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
        })
        // Whole settings page scrolls, so every card (including phone
        // permissions) is reachable on small screens.
        return ScrollView(this).apply {
            setBackgroundColor(BLACK)
            isFillViewport = true
            visibility = View.GONE
            addView(panel)
        }
    }

    // ---------- real phone notifications from backend events ----------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val channel = NotificationChannel(
            CHANNEL_EVENTS, "إشعارات بيكوك ميثوس",
            NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "كتابة آمنة، إكمال أو فشل مهمة، وطلبات موافقة"
        }
        (getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager).createNotificationChannel(channel)
    }

    /**
     * Lightweight polling of GET /agent/events while the app process
     * is alive. Defensive by design: a 404 (endpoint not deployed
     * yet) or any error only backs off quietly — it never crashes,
     * never spams, and each event id notifies at most once (seen ids
     * persist across restarts). The first successful poll seeds the
     * seen set without notifying, so old events don't flood in.
     */
    private fun startEventPolling() {
        if (eventsRunning) return
        eventsRunning = true
        eventsThread = Thread {
            var delayMs = 5_000L
            while (eventsRunning) {
                try { Thread.sleep(delayMs) }
                catch (_: InterruptedException) { break }
                if (!eventsRunning) break
                delayMs = pollEventsOnce()
            }
        }.apply { isDaemon = true; start() }
    }

    /** Returns the delay before the next poll. */
    @Synchronized
    private fun pollEventsOnce(): Long {
        if (server.isBlank()) return 120_000L
        // Cursor is epoch seconds: the bridge parses since= as a
        // float, so an ISO stamp would be silently ignored and the
        // same last events would repeat (and older ones be lost).
        val cursor = epochCursor(prefs.getString(KEY_EVENTS_CURSOR, "") ?: "")
        val url = "$server/agent/events?limit=100" +
            if (cursor.isNotBlank()) "&since=" + Uri.encode(cursor) else ""
        val (code, body) = try {
            httpGetWithCode(url, 10_000)
        } catch (_: Exception) { return 120_000L }
        if (code == 404) return 600_000L  // not deployed yet: quiet backoff
        if (code !in 200..299) return 120_000L
        val events = try {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else {
                val o = JSONObject(trimmed)
                o.optJSONArray("events") ?: o.optJSONArray("items")
                    ?: JSONArray()
            }
        } catch (_: Exception) { return 120_000L }

        val seeded = prefs.getBoolean(KEY_EVENTS_SEEDED, false)
        val seen = mutableSetOf<String>()
        try {
            val arr = JSONArray(prefs.getString(KEY_SEEN_EVENTS, "[]"))
            for (i in 0 until arr.length()) seen.add(arr.optString(i))
        } catch (_: Exception) { }
        var newestCursor = cursor
        // Prefer an explicit cursor from the bridge when it sends one.
        try {
            val root = JSONObject(body.trim())
            val explicit = root.optString("next_cursor")
                .ifBlank { root.optString("cursor") }
            val asEpoch = epochCursor(explicit)
            if (asEpoch.isNotBlank() &&
                (newestCursor.isBlank() ||
                    asEpoch.toDouble() > newestCursor.toDouble()))
                newestCursor = asEpoch
        } catch (_: Exception) { }
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            val key = eventKey(
                e.optString("id").ifBlank { e.optString("event_id") },
                e.optString("type").ifBlank { e.optString("kind") },
                e.optString("title"),
                e.optString("ts").ifBlank { e.optString("created_at") })
            val stamp = epochCursor(e.optString("ts")
                .ifBlank { e.optString("created_at") })
            if (stamp.isNotBlank() && (newestCursor.isBlank() ||
                    stamp.toDouble() > newestCursor.toDouble()))
                newestCursor = stamp
            if (key in seen) continue
            seen.add(key)
            if (!seeded) continue
            val heading = eventHeading(
                e.optString("type").ifBlank { e.optString("kind") },
                e.optString("severity")) ?: continue
            val title = sanitizeUiText(e.optString("title"))
            val detail = sanitizeUiText(
                e.optString("body").ifBlank {
                    e.optString("detail").ifBlank { e.optString("message") }
                })
            notifyEvent(heading, listOf(title, detail)
                .filter { it.isNotBlank() }.joinToString("\n"), key)
        }
        val capped = JSONArray()
        seen.toList().takeLast(300).forEach { capped.put(it) }
        prefs.edit()
            .putString(KEY_SEEN_EVENTS, capped.toString())
            .putBoolean(KEY_EVENTS_SEEDED, true)
            .putString(KEY_EVENTS_CURSOR, newestCursor)
            .apply()
        return 45_000L
    }

    private fun notifyEvent(heading: String, body: String, key: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                this, key.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            @Suppress("DEPRECATION")
            val builder = if (Build.VERSION.SDK_INT >= 26)
                Notification.Builder(this, CHANNEL_EVENTS)
            else Notification.Builder(this)
            val notification = builder
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(heading)
                .setContentText(body.take(140))
                .setStyle(Notification.BigTextStyle().bigText(body.take(600)))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            // "إيقاف الإشعارات" from chat: the model sets this, and the app stops posting.
            if (!prefs.getBoolean(KEY_NOTIFICATIONS_ON, true)) return
            (getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager)
                .notify(key.hashCode(), notification)
        } catch (_: Exception) { }
    }

    // ---------- network ----------

    @Volatile private var autoPairRunning = false

    /** Stops the pairing thread. One attempt per tap, never a quiet retry loop:
     *  a phone that keeps hunting for a laptop it cannot reach burns battery. */
    @Volatile private var autoPairStop = false

    /** Zero-step pairing: fetch the laptop's published tunnel address,
     *  request pairing, and wait for the owner's local approval on the
     *  laptop. The claim secret is generated here, stored encrypted,
     *  and only its hash is sent; the device token comes back once. */
    private fun startAutoPair() {
        if (autoPairRunning) return
        autoPairRunning = true
        Thread {
            try {
                while (deviceToken() == null && !autoPairStop) {
                    val base = fetchTunnelAddress()
                        ?: server.ifBlank { LaptopAddress.current() }
                    val secret = claimSecret()
                    val hash = java.security.MessageDigest
                        .getInstance("SHA-256")
                        .digest(secret.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                    runCatching {
                        httpPostWithCode("$base/pair/request",
                            JSONObject().put("device_name", "موبايلي")
                                .put("claim_hash", hash).toString(), 15_000)
                    }
                    var paired = false
                    for (i in 0 until 36) {
                        if (autoPairStop) break
                        if (deviceToken() != null) { paired = true; break }
                        val (code, body) = runCatching {
                            httpPostWithCode("$base/pair/claim",
                                JSONObject().put("claim_secret", secret)
                                    .toString(), 15_000)
                        }.getOrElse { 0 to "" }
                        if (code in 200..299 && code != 202) {
                            val o = runCatching { JSONObject(body) }
                                .getOrNull()
                            val token = o?.optString("token").orEmpty()
                                .ifBlank { o?.optString("device_token").orEmpty() }
                            if (token.isNotBlank()) {
                                val id = o?.optString("device_id").orEmpty()
                                    .ifBlank { "dev-" + System.currentTimeMillis() }
                                val devices = savedDevices()
                                devices.put(JSONObject().put("id", id)
                                    .put("name", "موبايلي").put("address", base))
                                if (storeDeviceToken(id, token)) {
                                    authBlocked = false
                                    saveDevices(devices, id)
                                    prefs.edit().remove(KEY_CLAIM).apply()
                                    paired = true
                                    runOnUiThread {
                                        clearOfflineNotice(); checkHealth()
                                    }
                                    drainQueue()
                                }
                            }
                            break
                        }
                        Thread.sleep(5_000)
                    }
                    if (paired) break
                    Thread.sleep(15_000)
                }
            } catch (_: InterruptedException) {
            } finally { autoPairRunning = false }
        }.apply { isDaemon = true; start() }
    }

    /**
     * One automatic re-pair after the bridge rejected the token: drop the token it
     * no longer accepts and let the pairing that already exists do the work. If it
     * does not pair, the chat keeps the sentence that tells him what to do.
     */
    private fun rePairOnce() {
        if (rePairRunning) return
        rePairRunning = true
        autoPairStop = false
        try {
            val active = prefs.getString(KEY_ACTIVE_DEVICE, "") ?: ""
            if (active.isNotBlank()) prefs.edit().remove(KEY_TOKEN_PREFIX + active).apply()
            prefs.edit().remove(KEY_TOKEN).apply()
            runOnUiThread {
                if (::statusView.isInitialized) statusView.text = "جارٍ إعادة الاقتران…"
            }
            startAutoPair()
            for (i in 0 until 12) {
                Thread.sleep(5_000)
                if (deviceToken() != null) break
            }
            if (deviceToken() != null) {
                authBlocked = false
                connected = true
                runOnUiThread {
                    removeThinkingBubble()
                    clearOfflineNotice()
                    if (::statusView.isInitialized) statusView.text = "متصل · جاهز"
                }
                drainQueue()
            } else {
                runOnUiThread {
                    removeThinkingBubble()
                    if (::statusView.isInitialized) statusView.text = "انتهت صلاحية الاتصال"
                    toast("انتهت صلاحية الاتصال بالحاسوب. أعد الاقتران من الإعدادات.")
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            // The attempt is over. Whatever the pairing thread is still doing stops
            // here, and the button in settings is the only way to try again.
            autoPairStop = true
            rePairRunning = false
        }
    }

    private fun claimSecret(): String {
        val stored = prefs.getString(KEY_CLAIM, null)
        stored?.let { decryptToken(it)?.let { v -> return v } }
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        val secret = Base64.encodeToString(bytes,
            Base64.URL_SAFE or Base64.NO_WRAP)
        encryptToken(secret)?.let {
            prefs.edit().putString(KEY_CLAIM, it).apply()
        }
        return secret
    }

    /** Every address the topic has published, the newest first.
     *
     *  The topic appends and never deletes, so a dead tunnel stays in it forever and
     *  "the last line" is only a hint. On 28 Dec the newest line was a dead host and an
     *  older line answered /health with the model loaded, so the app showed «غير متصل»
     *  while the laptop was up. */
    private fun tunnelCandidates(): List<String> {
        val remembered = prefs.getString(KEY_TUNNEL_ADDR, "") ?: ""
        val published = try {
            parseTunnelCandidates(httpGet(TUNNEL_TOPIC, 10_000))
        } catch (_: Exception) {
            emptyList()
        }
        return (listOf(remembered).filter { it.isNotBlank() } + published).distinct()
    }

    /** Does this address answer /health right now? Short deadline: this runs in a loop. */
    private fun answers(url: String): Boolean = try {
        JSONObject(httpGet("$url/health", 4_000)).optBoolean("ok", false)
    } catch (_: Exception) {
        false
    }

    /** The first address that actually answers, remembered so the next call is fast.
     *  A URL that stops answering is never the only one the app will try. */
    private fun fetchTunnelAddress(): String? {
        for (url in tunnelCandidates()) {
            if (answers(url)) {
                prefs.edit().putString(KEY_TUNNEL_ADDR, url).apply()
                LaptopAddress.learn(url)
                return url
            }
        }
        return null
    }

    private fun checkHealth() {
        io.execute {
            fetchTunnelAddress()
            val text = try {
                if (server.isBlank()) "الخدمة غير متاحة الآن"
                else {
                    val o = JSONObject(httpGet("$server/health", 8_000))
                    connected = o.optBoolean("ok", false)
                    val loaded = o.optBoolean("gemma_loaded", false) ||
                        o.optBoolean("model_ready", false) ||
                        o.optString("model_state") == "ready"
                    val running = o.optJSONObject("queue")
                        ?.optBoolean("running", false) == true ||
                        o.optString("agent_state") == "running"
                    val owner = o.optBoolean("owner_mode", false)
                    modelReady = loaded
                    agentState = statusWord(connected, busy, running)
                    when {
                        !connected -> "الخدمة غير متاحة الآن"
                        busy || running -> agentState
                        loaded && owner -> "متصل · جاهز"
                        loaded -> "متصل · جاهز"
                        else -> "متصل"
                    }
                }
            } catch (_: Exception) {
                connected = false
                // The address we held stopped answering. Find another before saying
                // anything: the topic usually carries a live one behind the dead one.
                if (fetchTunnelAddress() != null) {
                    val retry = try {
                        JSONObject(httpGet("$server/health", 6_000))
                            .optBoolean("ok", false)
                    } catch (_: Exception) { false }
                    if (retry) {
                        connected = true
                        modelReady = true
                        "متصل · جاهز"
                    } else {
                        fallBackToTailscale()
                        "الخدمة غير متاحة الآن"
                    }
                } else {
                    fallBackToTailscale()
                    "الخدمة غير متاحة الآن"
                }
            }
            runOnUiThread {
                statusView.text = text
                // The health probe alone must not clear the offline notice:
                // a reachable /health with a failing agent call would clear
                // and re-add the notice on every probe, stacking bubbles.
                // It is cleared when the queue actually drains instead.
            }
            if (connected) drainQueue()
        }
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        sendText(text)
    }

    /** Messages are never refused: while busy or offline they wait
     *  in a persisted queue and send in order when connection returns. */
    private fun sendText(text: String) {
        val eco = ecoMode; ecoMode = false
        history.add("user" to text)
        addBubble("user", text)
        saveHistory()
        enqueueMessage(text, eco)
        if (busy || !connected)
            toast("في الانتظار، وستُرسل فور توفر الاتصال")
        drainQueue()
    }

    /** One offline notice in the chat, never a stack of repeats.
     *  Queued messages wait silently and send when connection returns. */
    @Volatile private var lastOfflineNoticeAt = 0L

    private fun showOfflineNoticeOnce() {
        val existing = offlineNotice
        if (existing != null && existing.parent != null) return
        // Rate limit: a flapping connection must never stack notices.
        val now = System.currentTimeMillis()
        if (now - lastOfflineNoticeAt < 60_000L) return
        lastOfflineNoticeAt = now
        offlineNotice = addBubble("assistant",
            "جارٍ الاتصال تلقائيًا… رسائلك في الانتظار وستُرسل فور عودة الاتصال.")
    }

    private fun clearOfflineNotice() {
        offlineNotice?.let { messagesBox.removeView(it) }
        offlineNotice = null
    }

    private fun drainQueue() {
        if (server.isBlank()) return
        if (authBlocked) return
        if (queueDraining || busy) return
        if (pendingQueue().length() == 0) return
        queueDraining = true
        io.execute {
            try {
                while (true) {
                    val queue = pendingQueue()
                    if (queue.length() == 0) break
                    val item = queue.optJSONObject(0) ?: break
                    val text = item.optString("text")
                    val eco = item.optBoolean("eco")
                    val ok = if (eco) runEcosystem(text)
                        else runAgent(text, item.optString("id"))
                    if (!ok) break  // stays queued; reconnect retries
                    // runAgent may already have dequeued this item when
                    // its async job was safely persisted; remove by id
                    // only, never the next message by position.
                    removeFromQueue(item.optString("id"))
                }
                // Everything queued went out: that is the real reconnect
                // signal, so the offline notice can go now.
                if (pendingQueue().length() == 0) {
                    runOnUiThread { clearOfflineNotice() }
                }
            } finally {
                queueDraining = false
            }
        }
    }

    private fun removeFromQueue(id: String) {
        if (id.isBlank()) return
        val queue = pendingQueue()
        val kept = JSONArray()
        for (i in 0 until queue.length()) {
            val item = queue.optJSONObject(i) ?: continue
            if (item.optString("id") != id) kept.put(item)
        }
        saveQueue(kept)
    }

    /** Poll a chat job until it is done. Shared by the send path and by a
     *  resume after the app was killed mid-job. */
    private fun awaitChatJob(job: String): JSONObject? {
        val deadline = System.currentTimeMillis() + 25 * 60 * 1000
        var failures = 0
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(2_500)
            try {
                val st = JSONObject(httpGet("$server/agent/chat?id=" + job, 25_000))
                failures = 0
                val state = st.optString("status")
                if (state == "done" || state == "error" || state == "failed") {
                    val res = st.optJSONObject("result") ?: st
                    // One field name everywhere is the goal, but a bridge that says
                    // text/answer/output must still reach the screen.
                    if (res.optString("reply").isBlank()) {
                        for (key in listOf("text", "answer", "output", "message")) {
                            val v = res.optString(key)
                            if (v.isNotBlank()) { res.put("reply", v); break }
                        }
                    }
                    return res
                }
            } catch (e: Exception) {
                if (e is UnauthorizedException) throw e
                android.util.Log.i("PeacockChat", "poll failed: " + e)
                // Offline must not look like thinking forever: three
                // straight failures end the wait as a connection loss.
                if (++failures >= 3) throw IOException("connection lost")
            }
        }
        return null
    }

    /** A job started before the app died: pick it up instead of losing it. */
    private fun resumePendingJob() {
        val job = prefs.getString(KEY_PENDING_JOB, "") ?: ""
        if (job.isBlank() || busy) return
        if (server.isBlank()) { showOfflineNoticeOnce(); return }
        android.util.Log.i("PeacockChat", "resuming job " + job)
        busy = true
        sendButton.isEnabled = false
        val bubble = addBubble("assistant", "بجارٍ التفكير… (استكمال)")
        io.execute {
            val result = try { awaitChatJob(job) } catch (_: IOException) {
                runOnUiThread {
                    messagesBox.removeView(bubble)
                    showOfflineNoticeOnce()
                    statusView.text = "الخدمة غير متاحة الآن"
                }
                finishBusy("")
                return@execute
            }
            prefs.edit().remove(KEY_PENDING_JOB).apply()
            var reply = ""
            if (result == null) {
                reply = "استغرق الطلب السابق وقتًا أطول من المعتاد. اسألني عن النتيجة."
                runOnUiThread { bubble.text = reply }
            } else {
                reply = renderAgentResult(result, bubble)
            }
            finishBusy(reply)
        }
    }

    /** Takes a message row off the screen (bubble → row → the list). */
    private fun removeBubble(view: View?) {
        val row = view?.parent as? ViewGroup ?: return
        val list = row.parent as? ViewGroup
        if (list != null) list.removeView(row) else row.removeView(view)
    }

    private fun removeThinkingBubble() {
        val bubble = thinkingBubble ?: return
        thinkingBubble = null
        removeBubble(bubble)
    }

    private fun finishBusy(reply: String) {
        runOnUiThread {
            removeThinkingBubble()
            busy = false
            sendButton.isEnabled = true
            if (reply.isNotBlank()) {
                history.add("assistant" to reply)
                saveHistory()
            }
            checkHealth()
        }
    }

    /** Agent chat on the queue thread. Starts an async job and polls
     *  it: a long reply survives tunnels and the app being killed
     *  (the job id is persisted before waiting, and the queued
     *  message is dequeued at that same moment so it never sends
     *  twice). Elapsed seconds are shown honestly while waiting.
     *  Returns false only for a connection failure worth requeueing. */
    private fun runAgent(text: String, queueId: String = ""): Boolean {
        busy = true
        connected = true
        agentState = "جارٍ التفكير…"
        var bubbleRef: TextView? = null
        val bubbleLatch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            // Never two of them: a retry replaces the one before it instead of
            // stacking «جارٍ التفكير» down the screen.
            removeThinkingBubble()
            bubbleRef = addBubble("assistant", "جارٍ التفكير…")
            thinkingBubble = bubbleRef
            statusView.text = "جارٍ التفكير…"
            bubbleLatch.countDown()
        }
        bubbleLatch.await()
        val bubble = bubbleRef!!
        val startedAt = System.currentTimeMillis()
        val ticker = Thread {
            while (!Thread.currentThread().isInterrupted) {
                try { Thread.sleep(5_000) } catch (_: InterruptedException) {
                    return@Thread
                }
                val secs = (System.currentTimeMillis() - startedAt) / 1000
                runOnUiThread {
                    if (busy && connected) {
                        bubble.text = "$agentState ($secs ثانية)"
                        statusView.text = agentState
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        var reply = ""
        var ok = true
        try {
            prefs.edit().putString(KEY_PENDING_TASK, JSONObject()
                .put("kind", "agent").put("goal", text.take(300))
                .put("started_at", startedAt).toString()).apply()
            val messages = JSONArray()
            // The digest of what fell out of the window goes first, labelled as a
            // summary rather than as something he said just now.
            val digest = prefs.getString(KEY_HISTORY_SUMMARY, "").orEmpty().trim()
            if (digest.isNotEmpty()) {
                messages.put(JSONObject().put("role", "user")
                    .put("content", "ملخص ما سبق من المحادثة: " + digest))
            }
            history.takeLast(16).forEach { (role, msg) ->
                messages.put(JSONObject().put("role", role).put("content", msg))
            }
            val payload = JSONObject().put("messages", messages)
                .put("approval_mode",
                    prefs.getString(KEY_APPROVAL, "sensitive"))
                // How long his answers are, when he asked for shorter ones.
                .put("style", prefs.getString(KEY_REPLY_STYLE, "normal")).toString()
            // One branch, one place: the rest of this method does not know or care
            // which runtime produced the answer.
            if (runtimeMode() == RUNTIME_NANOMUSE) {
                val nano = nanoMuseTurn(text)
                if (nano != null) {
                    reply = nano
                    ok = true
                    throw NanoTurnDone()
                }
            }
            val startJson = JSONObject(
                httpPost("$server/agent/chat?async=1", payload, 30_000))
            val job = startJson.optString("job")
            val result: JSONObject? = if (job.isEmpty()) {
                // Older bridge, or a deterministic answer: use as is.
                startJson
            } else {
                prefs.edit().putString(KEY_PENDING_JOB, job).apply()
                removeFromQueue(queueId)
                val done = awaitChatJob(job)
                prefs.edit().remove(KEY_PENDING_JOB).apply()
                done
            }
            if (result == null) {
                reply = "استغرق الطلب وقتًا أطول من المعتاد. اسألني عن النتيجة."
                runOnUiThread { bubble.text = reply }
            } else {
                reply = renderAgentResult(result, bubble)
                // A setting the model changed for him: applied here, so the screen follows
                // before he can wonder where the settings screen went.
                applyAppSettings(result.optJSONArray("steps"))
            }
            // The bubble on screen is the answer now, not a thinking line: it must
            // outlive this turn. finishBusy clears whatever is still marked as the
            // thinking bubble, and that is what deleted every reply the moment it
            // arrived.
            thinkingBubble = null
            connected = true
            // It just answered, so it is connected. A probe that ran while the turn was in
            // flight used to leave «غير متصل» under a live answer.
            runOnUiThread {
                if (::statusView.isInitialized) statusView.text = "متصل · جاهز"
            }
        } catch (_: NanoTurnDone) {
            // The nanoMuse runtime answered this turn; the bridge call never ran.
        } catch (_: UnauthorizedException) {
            // The bridge is alive and refuses this token. Stop everything at once,
            // clear the pending line, try one re-pair, and say what he can do.
            ok = false
            connected = false
            authBlocked = true
            runOnUiThread {
                removeThinkingBubble()
                messagesBox.removeView(bubble)
                statusView.text = "انتهت صلاحية الاتصال"
                addBubble("assistant",
                    "انتهت صلاحية الاتصال بالحاسوب. أعد الاقتران من الإعدادات.")
            }
            io.execute { rePairOnce() }
        } catch (e: IOException) {
            ok = false
            connected = false
            val switched = fallBackToTailscale()
            runOnUiThread {
                messagesBox.removeView(bubble)
                if (!switched) showOfflineNoticeOnce()
                statusView.text = if (switched) "أجرّب مسارًا آخر…" else "الخدمة غير متاحة الآن"
            }
        } catch (_: Exception) {
            reply = "حدثت مشكلة في الرد. حاول مرة أخرى."
            thinkingBubble = null
            runOnUiThread { bubble.text = reply }
        } finally {
            ticker.interrupt()
            if (ok) prefs.edit().remove(KEY_PENDING_TASK).apply()
        }
        finishBusy(if (ok) reply else "")
        return ok
    }

    private fun decideApproval(id: String, approved: Boolean,
                               explicit: Boolean = false) {
        // Never drop a decision: the single-thread io queue runs it
        // after any in-flight work instead of losing the tap.
        busy = true
        agentState = "جارٍ التنفيذ…"
        // Persist until the bridge confirms, so a killed process or
        // a dropped connection can retry the same decision once.
        prefs.edit().putString(KEY_PENDING_DECISION, JSONObject()
            .put("id", id).put("approved", approved)
            .put("explicit", explicit).toString()).apply()
        val bubble = addBubble("assistant",
            if (approved) "جارٍ التنفيذ…" else "جارٍ إيقاف التنفيذ…")
        io.execute {
            var reply = ""
            try {
                val payload = JSONObject().put("id", id)
                    .put("approved", approved)
                if (approved && explicit) {
                    payload.put("explicit_approved", true)
                    payload.put("confirm_level", "D")
                }
                var streamedApproval = ""
                val result = httpPostAgent("$server/agent/approve",
                    payload.toString()) { delta ->
                    streamedApproval += delta
                    val shown = streamedApproval
                    runOnUiThread { bubble.text = sanitizeUiText(shown) }
                }
                if (streamedApproval.isNotBlank() &&
                    result.optString("reply").isBlank())
                    result.put("reply", streamedApproval)
                reply = renderAgentResult(result, bubble)
                prefs.edit().remove(KEY_PENDING_DECISION).apply()
                connected = true
            } catch (_: Exception) {
                connected = false
                reply = "غير متصل بسبب أكمل القرار. جرّب تاني."
                runOnUiThread { bubble.text = reply }
            }
            finishBusy(reply)
        }
    }

    private fun renderAgentResult(o: JSONObject, bubble: TextView): String {
        // Fall back AFTER sanitising, not before: sanitizeUiText strips URLs
        // and paths, so a reply that was only a URL or a path became an empty
        // bubble under a green step card, which reads as a freeze. A step
        // card with no words under it is never an acceptable outcome.
        val raw = o.optString("reply")
        val clean = sanitizeUiText(raw)
        val reply = clean.ifBlank { "لا يوجد رد من الأداة. حاول مرة أخرى." }
        val steps = o.optJSONArray("steps")
        val approval = o.optJSONObject("approval")
        if (steps != null && steps.length() > 0) agentState = "جارٍ التنفيذ…"
        runOnUiThread {
            bubble.text = sanitizeUiText(reply)
            addFileButtons(steps)
            if (approval != null) addApprovalCard(approval, approval.optString("why"))
        }
        return reply
    }

    /** Complex project: the ecosystem plans/executes/tests. */
    private fun runEcosystem(goal: String): Boolean {
        busy = true
        agentState = "جارٍ التنفيذ…"
        var bubbleRef: TextView? = null
        val bubbleLatch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            bubbleRef = addBubble("assistant",
                "جارٍ التنفيذ… تخطيط وتنفيذ واختبار ومراجعة")
            statusView.text = "جارٍ التنفيذ…"
            bubbleLatch.countDown()
        }
        bubbleLatch.await()
        val bubble = bubbleRef!!
        var finalText = ""
        var ok = true
        try {
            val startedAt = System.currentTimeMillis()
            prefs.edit().putString(KEY_PENDING_TASK, JSONObject()
                .put("kind", "eco").put("goal", goal.take(300))
                .put("started_at", startedAt).toString()).apply()
            val poller = Thread {
                while (!Thread.currentThread().isInterrupted) {
                    try {
                        Thread.sleep(15_000)
                        val status = JSONObject(httpGet("$server/eco/status", 10_000))
                        val tasks = status.optJSONArray("eco_tasks")
                        val last = if (tasks != null && tasks.length() > 0)
                            tasks.getJSONObject(tasks.length() - 1) else null
                        val progress = last?.optJSONObject("progress")?.toString() ?: ""
                        val mins = (System.currentTimeMillis() - startedAt) / 60_000
                        runOnUiThread {
                            bubble.text = sanitizeUiText(
                                "جارٍ التنفيذ… عدّى $mins دقيقة" +
                                if (progress.isNotBlank() && progress != "{}")
                                    "\nالتقدم: $progress" else "")
                        }
                    } catch (_: InterruptedException) { return@Thread }
                    catch (_: Exception) { }
                }
            }
            poller.isDaemon = true
            poller.start()
            try {
                val payload = JSONObject().put("goal", goal)
                    .put("force_complex", true).put("max_slices", 6)
                val body = httpPost("$server/eco/run", payload.toString(), 7_200_000)
                val task = JSONObject(body).optJSONObject("task")
                val summary = task?.optString("summary")?.trim().orEmpty()
                val status = task?.optString("status").orEmpty()
                finalText = when {
                    summary.isNotBlank() -> summary
                    status == "done" -> "أتمّت المنظومة العمل دون ملخص."
                    else -> "توقفت المنظومة بحالة: $status — يمكنك متابعتها."
                }
                connected = true
            } finally { poller.interrupt() }
        } catch (e: IOException) {
            ok = false
            connected = false
        } catch (_: Exception) {
            finalText = "حدثت مشكلة. حاول مرة أخرى."
        }
        if (ok) prefs.edit().remove(KEY_PENDING_TASK).apply()
        runOnUiThread {
            if (!ok && finalText.isBlank()) {
                messagesBox.removeView(bubble)
                showOfflineNoticeOnce()
                statusView.text = "الخدمة غير متاحة الآن"
            } else bubble.text = sanitizeUiText(finalText)
        }
        finishBusy(if (ok) finalText else "")
        return ok
    }

    // ---------- settings the model changes in the app itself ----------

    /** Base text size per view, so rescaling never compounds. */
    private val baseTextPx = java.util.WeakHashMap<TextView, Float>()

    /**
     * The three settings the app can apply today, the same three the bridge allows.
     * Anything else is ignored: a setting the app does not have must never half-apply.
     */
    private fun applyAppSettings(steps: JSONArray?) {
        if (steps == null) return
        var changed: String? = null
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            if (step.optString("tool") != "app_setting") continue
            val args = step.optJSONObject("args") ?: continue
            val key = (args.optString("set").ifBlank { args.optString("key") }).lowercase()
            val value = args.optString("value").lowercase()
            when (key) {
                "font_scale" -> {
                    val scale = value.toFloatOrNull()?.coerceIn(0.85f, 1.6f) ?: continue
                    prefs.edit().putFloat(KEY_FONT_SCALE, scale).apply()
                    runOnUiThread { setFontScale(scale) }
                    changed = if (scale > 1f) "تم تكبير الخط" else "تم تصغير الخط"
                }
                "notifications" -> {
                    if (value != "on" && value != "off") continue
                    val on = value == "on"
                    prefs.edit().putBoolean(KEY_NOTIFICATIONS_ON, on).apply()
                    changed = if (on) "تم تفعيل الإشعارات" else "تم إيقاف الإشعارات"
                }
                "reply_style" -> {
                    if (value != "brief" && value != "normal") continue
                    prefs.edit().putString(KEY_REPLY_STYLE, value).apply()
                    changed = if (value == "brief") "أصبحت الردود أقصر" else "عادت الردود إلى وضعها الطبيعي"
                }
            }
        }
        changed?.let { toast(it) }
    }

    /** Every text in the chat area at [scale] of its own base size. */
    private fun setFontScale(scale: Float) {
        try {
            rescaleText(messagesBox, scale)
            rescaleText(input, scale)
            if (::statusView.isInitialized) {
                val base = baseTextPx.getOrPut(statusView) { statusView.textSize }
                statusView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, base * scale)
            }
        } catch (_: Exception) {
        }
    }

    private fun rescaleText(view: View, scale: Float) {
        if (view is TextView) {
            val base = baseTextPx.getOrPut(view) { view.textSize }
            view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, base * scale)
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) rescaleText(view.getChildAt(i), scale)
        }
    }

    // ---------- updates: the version file CI publishes ----------

    /** Periodic re-check while the app stays installed/open: at most
     *  once every 6 hours, on top of the check at launch. */
    private fun maybeCheckUpdate() {
        val last = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        if (System.currentTimeMillis() - last >= UPDATE_CHECK_INTERVAL_MS)
            checkUpdate(silent = true)
    }

    /** The file CI publishes next to the APK: one small GET, no API rate limit. */
    private fun checkUpdate(silent: Boolean) {
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK,
            System.currentTimeMillis()).apply()
        io.execute {
            val found = try {
                val body = httpGet(UPDATE_VERSION_URL, 10_000)
                val o = JSONObject(body)
                val code = o.optInt("versionCode")
                val name = o.optString("versionName")
                val url = o.optString("url")
                val current = packageManager.getPackageInfo(packageName, 0)
                    .longVersionCode.toInt()
                if (code > current && url.isNotBlank()) Triple(name, url, code) else null
            } catch (_: Exception) {
                // A check that cannot answer says nothing: he asked for silence
                // here, not for an error on every open.
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (found != null) {
                    updateVersion = found.first
                    updateUrl = found.second
                    if (::updateButton.isInitialized) {
                        updateButton.text = "تحديث ${found.first}"
                        updateButton.visibility = View.VISIBLE
                    }
                } else if (!silent) {
                    toast("أنت على أحدث إصدار")
                }
            }
        }
    }

    /** One tap: download with progress in the button, then hand it to the installer. */
    private fun startUpdate() {
        val url = updateUrl
        if (updating || url.isBlank()) return
        updating = true
        if (::updateButton.isInitialized) updateButton.text = "جارٍ التنزيل… 0%"
        try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
            val req = android.app.DownloadManager.Request(Uri.parse(url)).apply {
                setTitle("Peacock Mythos")
                setMimeType("application/vnd.android.package-archive")
                setNotificationVisibility(
                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalFilesDir(this@MainActivity,
                    android.os.Environment.DIRECTORY_DOWNLOADS, "peacock-mythos-update.apk")
            }
            val id = dm.enqueue(req)
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.getLongExtra(
                            android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1L) != id) return
                    try { unregisterReceiver(this) } catch (_: Exception) { }
                    updating = false
                    val uri = dm.getUriForDownloadedFile(id)
                    if (uri == null) {
                        if (::updateButton.isInitialized) updateButton.text = "توقف التنزيل"
                        toast("توقف التنزيل. جرّب تاني بعد شوية.")
                        return
                    }
                    if (::updateButton.isInitialized) updateButton.text = "جارٍ التثبيت…"
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                    } catch (_: Exception) {
                        toast("اكتمل التنزيل. افتح الملف من مجلد التنزيلات.")
                    }
                }
            }
            val filter = android.content.IntentFilter(
                android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= 33)
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else
                registerReceiver(receiver, filter)
            // Progress in the button itself: the system notification shows it too,
            // but he should see it where he tapped.
            Thread {
                var lastPct = -1
                while (updating) {
                    val pct = try {
                        val cursor = dm.query(android.app.DownloadManager.Query().setFilterById(id))
                        var value = -1
                        if (cursor != null) {
                            if (cursor.moveToFirst()) {
                                val done = cursor.getInt(cursor.getColumnIndexOrThrow(
                                    android.app.DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                                val total = cursor.getInt(cursor.getColumnIndexOrThrow(
                                    android.app.DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                                if (total > 0) value = (done * 100) / total
                            }
                            cursor.close()
                        }
                        value
                    } catch (_: Exception) {
                        -1
                    }
                    if (pct >= 0 && pct != lastPct) {
                        lastPct = pct
                        runOnUiThread {
                            if (::updateButton.isInitialized && updating)
                                updateButton.text = "جارٍ التنزيل… $pct%"
                        }
                    }
                    Thread.sleep(700)
                }
            }.start()
        } catch (e: Exception) {
            updating = false
            android.util.Log.w("PeacockUpdate", "in-app download failed: ${e.message}")
            if (::updateButton.isInitialized) updateButton.text = "التنزيل فشل"
            toast("فشل التنزيل. حاول مرة أخرى بعد قليل.")
        }
    }

    // ---------- tiny HTTP helpers ----------

    /** Authorization goes only to the configured bridge address.
     *  Update checks and any other host never see the device token. */
    private fun authorize(conn: HttpURLConnection, url: String) {
        val base = server
        if (base.isNotBlank() && url.startsWith(base)) {
            deviceToken()?.let {
                conn.setRequestProperty("Authorization", "Bearer $it")
            }
            // A manually saved connection token (older builds) still
            // works as a fallback, and also only to this address.
            val manual = accessToken()
            if (manual.isNotEmpty())
                conn.setRequestProperty("X-Peacock-Token", manual)
        }
    }

    /** Access token, when one has been entered. Sent as X-Peacock-Token;
     *  empty means no token header is sent. */
    private fun accessToken(): String {
        val stored = (prefs.getString(KEY_TOKEN, "") ?: "").trim()
        if (stored.isEmpty()) return ""
        return decryptToken(stored) ?: stored  // legacy plain value
    }

    private fun applyAuth(conn: HttpURLConnection) {
        val token = accessToken()
        if (token.isNotEmpty()) conn.setRequestProperty("X-Peacock-Token", token)
    }

    private fun open(url: String, readTimeoutMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = readTimeoutMs
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            authorize(this, url)
        }

    private fun httpGet(url: String, timeoutMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = timeoutMs
            authorize(this, url)
        }
        if (conn.responseCode == 401) throw UnauthorizedException()
        if (conn.responseCode !in 200..299)
            throw IOException("HTTP ${conn.responseCode}")
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    /** GET that reports the status code instead of throwing on 4xx,
     *  so optional endpoints (events/discover) can 404 quietly. */
    private fun httpGetWithCode(url: String, timeoutMs: Int): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = timeoutMs
            authorize(this, url)
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: ""
        return code to body
    }

    private fun httpPost(url: String, json: String, readTimeoutMs: Int): String {
        val (code, body) = httpPostWithCode(url, json, readTimeoutMs)
        // 401 is not a lost connection: the bridge is up and refuses this device's
        // token. Retrying it forever is what filled the screen with «جارٍ التفكير».
        if (code == 401) throw UnauthorizedException()
        if (code !in 200..299) throw IOException("HTTP $code")
        return body
    }

    private fun httpPostWithCode(url: String, json: String,
                                 readTimeoutMs: Int): Pair<Int, String> {
        val conn = open(url, readTimeoutMs)
        conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        return code to body
    }

    /** Agent POST that accepts either the classic JSON reply or an
     *  SSE stream on the same path. SSE deltas (delta/text/reply
     *  chunks, OpenAI-style choices, and a final object carrying
     *  steps/approval) render incrementally; tools and approval
     *  cards keep working because it is still the agent endpoint. */
    private fun httpPostAgent(url: String, json: String,
                              onDelta: (String) -> Unit): JSONObject {
        val conn = open(url, 1_800_000)
        conn.setRequestProperty("Accept", "text/event-stream, application/json")
        conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = conn.errorStream?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() } ?: ""
            throw IOException("HTTP $code $err")
        }
        val type = conn.contentType.orEmpty().lowercase()
        if (!type.contains("text/event-stream")) {
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            return JSONObject(body)
        }
        var finalObj = JSONObject()
        val acc = StringBuilder()
        conn.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("data:")) continue
                val data = trimmed.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val obj = try { JSONObject(data) } catch (_: Exception) {
                    continue
                }
                val delta = obj.optString("delta")
                    .ifBlank { obj.optString("text") }
                    .ifBlank { parseSseDelta(line).orEmpty() }
                if (delta.isNotBlank()) {
                    acc.append(delta); onDelta(delta)
                    agentState = "جارٍ التفكير…"
                }
                if (obj.has("steps") || obj.has("approval") ||
                    obj.optBoolean("done") || obj.has("reply")) {
                    finalObj = obj
                    if (obj.optJSONArray("steps")?.length()?.let { it > 0 } == true)
                        agentState = "جارٍ التنفيذ…"
                }
            }
        }
        if (finalObj.optString("reply").isBlank() && acc.isNotEmpty())
            finalObj.put("reply", acc.toString())
        return finalObj
    }

    /** Multipart upload streamed from the picked file (never fully
     *  in memory) with percent progress when the size is known. */
    private fun httpUpload(url: String, name: String, mime: String,
                           input: java.io.InputStream, size: Long,
                           onProgress: (Int) -> Unit): Pair<Int, String> {
        val boundary = "peacock-" + System.currentTimeMillis()
        val safeName = name.replace("\"", "").replace("\r", "")
            .replace("\n", "")
        val head = ("--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; " +
            "filename=\"$safeName\"\r\n" +
            "Content-Type: $mime\r\n\r\n").toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 600_000
            requestMethod = "POST"
            doOutput = true
            if (size >= 0)
                setFixedLengthStreamingMode(head.size + size + tail.size)
            else setChunkedStreamingMode(64 * 1024)
            setRequestProperty("Content-Type",
                "multipart/form-data; boundary=$boundary")
            authorize(this, url)
        }
        conn.outputStream.use { out ->
            out.write(head)
            val buffer = ByteArray(64 * 1024)
            var sent = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                sent += read
                if (sent > 100L * 1024 * 1024)
                    throw IOException("too large")
                if (size > 0) onProgress((sent * 100 / size).toInt())
            }
            out.write(tail)
            onProgress(100)
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: ""
        return code to body
    }


    /** The thinking peacock: the golden art from the header, breathing while the
     *  laptop works. Grows and settles, bobs a little, with three gold thought dots
     *  that light in turn, and a halo that swells with the breath. Alive, not a spinner. */
    inner class PeacockThinkingView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val bmp: Bitmap? = try {
            val b64 = context.assets.open("peacock_live.b64")
                .bufferedReader().use { it.readText() }
            val raw = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        } catch (_: Exception) { null }
        private var phase = 0.0
        private var lastNs = System.nanoTime()

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            lastNs = System.nanoTime()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.nanoTime()
            val dt = ((now - lastNs) / 1e9).coerceIn(0.0, 0.05)
            lastNs = now
            phase += dt * 2.1
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f
            val breath = (1.0 + 0.09 * kotlin.math.sin(phase)).toFloat()
            // halo: a soft gold ring that swells and fades with the breath
            val halo = (0.5 + 0.5 * kotlin.math.sin(phase)).toFloat()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2).toFloat()
            paint.color = Color.argb((70 + 140 * halo).toInt(), 96, 214, 232)
            canvas.drawCircle(cx, cy, r * (0.94f + 0.05f * halo), paint)
            // the same space ground as the picture
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(9, 15, 29)
            canvas.drawCircle(cx, cy, r - dp(1), paint)
            bmp?.let { b ->
                canvas.save()
                canvas.clipPath(android.graphics.Path().apply {
                    addCircle(cx, cy, r - dp(2), android.graphics.Path.Direction.CW)
                })
                // Breathing scale about the centre, with a small bob, so the body
                // rises and settles instead of just pulsing in place.
                val bob = (dp(1).toFloat() * kotlin.math.sin(phase * 2.0)).toFloat()
                canvas.translate(0f, bob)
                canvas.scale(breath, breath, cx, cy)
                val side = minOf(b.width, b.height)
                val src = Rect((b.width - side) / 2, (b.height - side) / 2,
                    (b.width + side) / 2, (b.height + side) / 2)
                canvas.drawBitmap(b, src, RectF(cx - r, cy - r, cx + r, cy + r), bitmapPaint)
                canvas.restore()
            }
            // three thought dots, low and to the right of the tail, lighting in turn
            val dotR = dp(2).toFloat() * 1.15f
            val dotY = cy + r * 0.50f
            for (i in 0 until 3) {
                val lit = (kotlin.math.sin(phase * 1.8 - i * 0.9) + 1.0) / 2.0
                paint.color = Color.argb((90 + 165 * lit).toInt(), 150, 240, 250)
                canvas.drawCircle(cx + r * 0.26f + i * dp(7), dotY, dotR, paint)
            }
            if (isShown) postInvalidateOnAnimation()
        }
    }

    /** Small circular golden peacock avatar. Natural colours always;
     *  a calm gold ring pulses only while thinking or working. */
    inner class PeacockAvatarView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bmp: Bitmap? = try {
            val b64 = context.assets.open("peacock_live.b64")
                .bufferedReader().use { it.readText() }
            val raw = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        } catch (_: Exception) { null }
        private var phase = 0.0
        private var lastNs = System.nanoTime()

        private fun busyState(): Boolean {
            val t = if (::statusView.isInitialized)
                statusView.text?.toString().orEmpty() else ""
            return t.contains("التفكير") || t.contains("العمل") ||
                t.contains("يفكّر") || t.contains("ينفّذ")
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow(); lastNs = System.nanoTime()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.nanoTime()
            val dt = ((now - lastNs) / 1e9).coerceIn(0.0, 0.05)
            lastNs = now
            val busyNow = busyState()
            if (busyNow) phase += dt * 2.4
            val cx = width / 2f; val cy = height / 2f
            val r = minOf(width, height) / 2f
            // the space ground of his own picture, so the disc and the photo match
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(9, 15, 29)
            canvas.drawCircle(cx, cy, r - dp(1), paint)
            bmp?.let { b ->
                canvas.save()
                val clip = android.graphics.Path().apply {
                    addCircle(cx, cy, r - dp(2), android.graphics.Path.Direction.CW)
                }
                canvas.clipPath(clip)
                // His peacock, whole and centred, breathing a little while it works.
                val breath = if (busyNow)
                    1f + 0.035f * kotlin.math.sin(phase * 1.4).toFloat() else 1f
                val side = minOf(b.width, b.height)
                val src = Rect((b.width - side) / 2, (b.height - side) / 2,
                    (b.width + side) / 2, (b.height + side) / 2)
                val rr = (r - dp(2)) * breath
                val dst = RectF(cx - rr, cy - rr, cx + rr, cy + rr)
                canvas.drawBitmap(b, src, dst,
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                canvas.restore()
            }
            // The tail: a ring of feathers that turns around the bird. Slow at rest,
            // quicker while it works, so the picture is alive without shouting.
            val spin = if (busyNow) phase * 1.5 else phase * 0.30
            val feathers = 18
            val ringR = r - dp(5)
            val len = dp(7).toFloat()
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = dp(2).toFloat() * 0.75f
            for (i in 0 until feathers) {
                val a = spin + i * (2.0 * Math.PI / feathers)
                val ca = kotlin.math.cos(a).toFloat()
                val sa = kotlin.math.sin(a).toFloat()
                val fade = 0.35f + 0.65f * (i % 3) / 2f
                paint.color = Color.argb((200 * fade).toInt(), 96, 214, 232)
                canvas.drawLine(cx + ca * ringR, cy + sa * ringR,
                    cx + ca * (ringR - len), cy + sa * (ringR - len), paint)
            }
            paint.strokeCap = Paint.Cap.BUTT
            // a quiet neon ring that belongs to the picture; gentle pulse while busy
            val pulse = if (busyNow)
                (0.55 + 0.45 * kotlin.math.sin(phase)).toFloat() else 0.75f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2).toFloat() * (0.8f + 0.5f * pulse)
            paint.color = Color.argb((70 + 150 * pulse).toInt(), 96, 214, 232)
            canvas.drawCircle(cx, cy, r - paint.strokeWidth / 2 - dp(1), paint)
            // the tail always turns a little, so the picture is never a dead icon
            if (isShown) postInvalidateDelayed(if (busyNow) 16 else 40)
        }
    }

    companion object {
        private const val KEY_SERVER = "server"
        private const val KEY_TUNNEL_ADDR = "tunnel_addr"
        private const val KEY_CLAIM = "pair_claim"
        private const val TUNNEL_TOPIC =
            "https://ntfy.sh/peacock-tunnel-9f3c1a7b2e5d4c60/raw?poll=1&since=all"
        private const val KEY_HISTORY = "history"
        private const val KEY_HISTORY_SUMMARY = "history_summary"
        private const val KEY_GATE_DONE = "gate_done"
        private const val KEY_SKIPPED_UPDATE = "update_skipped_tag"
        private const val KEY_FONT_SCALE = "app_font_scale"
        private const val KEY_NOTIFICATIONS_ON = "app_notifications_on"
        private const val KEY_REPLY_STYLE = "app_reply_style"
        // Which runtime answers him: our bridge (default, today's behaviour) or nanoMuse's
        // own in-app runtime over the provider layer. Read from one place so a wrong
        // value can never leave the app half-wired, and so putting it back is one write.
        internal const val KEY_RUNTIME = "app_runtime"
        internal const val RUNTIME_BRIDGE = "bridge"
        internal const val RUNTIME_NANOMUSE = "nanomuse"
        private const val KEY_NANO_PROVIDER = "nano_provider_created"
        private const val NANO_PROVIDER_ID = "peacock-laptop-model"
        private const val KEY_LAST_UPDATE_CHECK = "update_last_check"
        private const val KEY_UPDATE_SNOOZED_UNTIL = "update_snoozed_until"
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val UPDATE_VERSION_URL =
            // The repository is Peacock-Mythos; the name is spelled out here rather
            // than followed through a redirect, so an update never depends on one.
            "https://github.com/otc5552/Peacock-Mythos/releases/download/apk-latest/apk-version.json"
        private const val UPDATE_SNOOZE_MS = 24L * 60 * 60 * 1000
        private const val KEY_APPROVAL = "approval_mode"
        private const val KEY_TOKEN = "access_token"
        private const val KEY_PENDING_PROMPT = "pending_prompt"
        private const val KEY_PENDING_JOB = "pending_job"
        private const val KEY_NOTIF_ASKED = "notif_asked"
        private const val KEY_SEEN_EVENTS = "seen_events"
        private const val KEY_EVENTS_SEEDED = "events_seeded"
        private const val KEY_EVENTS_CURSOR = "events_cursor"
        private const val KEY_DECIDED_APPROVALS = "decided_approvals"
        private const val KEY_DEVICES = "saved_devices"
        private const val KEY_ACTIVE_DEVICE = "active_device"
        private const val KEY_TOKEN_PREFIX = "device_token_"
        private const val KEY_PENDING_QUEUE = "pending_queue"
        private const val KEY_PENDING_APPROVAL = "pending_approval"
        private const val KEY_PENDING_TASK = "pending_task"
        private const val KEY_PENDING_DECISION = "pending_decision"
        private const val KEYSTORE_ALIAS = "peacock_device_token"
        private const val KEY_GOOGLE_SIGNED_IN = "google_signed_in"
        private const val KEY_GOOGLE_ACCOUNT = "google_account"
        /**
         * The Google OAuth web client of this project (a public value, the same in
         * every copy of the app). The Android client bound to this package and to
         * the signing certificate is what makes it usable; without it the gate says
         * so instead of pretending to sign in.
         */
        private const val GOOGLE_WEB_CLIENT_ID =
            "22121475360-ftuqf54e9cio87oqfaj8d24o35nqg4mm.apps.googleusercontent.com"
        private const val CHANNEL_EVENTS = "peacock_events"
        // Light ground. The window is a warm off-white with the peacock-in-space
        // backdrop behind it, so every line of text sits on a calm, readable surface.
        private val BLACK = Color.rgb(253, 251, 247)      // panels and the drawer
        private val DARK = Color.rgb(255, 255, 255)       // assistant card
        private val MUSTARD = Color.rgb(255, 224, 168)    // his bubble, soft gold
        private val GOLD = Color.rgb(150, 106, 26)        // accents and titles
        private val GOLD_LIGHT = Color.rgb(120, 84, 18)
        private val APP_BG = Color.rgb(250, 247, 241)     // window ground
        private val BUBBLE_STROKE = Color.rgb(232, 223, 206)
        private val TEXT_MAIN = Color.rgb(32, 28, 22)
        private val TEXT_DIM = Color.rgb(104, 96, 84)
        private val INK = Color.rgb(28, 25, 20)           // text on light surfaces

        /** Empty stays empty: no address is embedded in the app. */
        fun normalizeServer(raw: String): String {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return ""
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
            if (s.endsWith("/v1")) s = s.removeSuffix("/v1")
            return s
        }

        /** Address + port fields -> one base URL (blank if no host). */
        fun joinAddress(hostRaw: String, portRaw: String): String {
            var host = hostRaw.trim().trimEnd('/')
            if (host.isEmpty()) return ""
            if (!host.startsWith("http://") && !host.startsWith("https://"))
                host = "http://$host"
            val port = portRaw.trim().toIntOrNull()
            val hasPort = Regex(":\\d+$").containsMatchIn(
                host.removePrefix("http://").removePrefix("https://")
                    .substringBefore('/'))
            return if (port != null && port in 1..65535 && !hasPort)
                "$host:$port" else host
        }

        /** Base URL -> (host field, port field) for the settings form.
         *  The address itself is only ever shown back to its owner in
         *  the field they typed it into, never in status text. */
        fun splitAddress(base: String): Pair<String, String> {
            if (base.isBlank()) return "" to ""
            val noScheme = base.removePrefix("http://")
                .removePrefix("https://").substringBefore('/')
            val idx = noScheme.lastIndexOf(':')
            return if (idx > 0 && noScheme.substring(idx + 1)
                    .all { it.isDigit() })
                noScheme.substring(0, idx) to noScheme.substring(idx + 1)
            else noScheme to ""
        }

        /** Capped exponential backoff for reconnect: 5s..60s. */
        fun backoffMs(attempt: Int): Long {
            val shift = attempt.coerceIn(1, 5) - 1
            return minOf(60_000L, 5_000L shl shift)
        }

        /** Any event stamp -> epoch-seconds string the bridge can
         *  parse as float. Accepts epoch s/ms and ISO-8601. */
        fun epochCursor(raw: String): String {
            val t = raw.trim()
            if (t.isEmpty()) return ""
            t.toDoubleOrNull()?.let { v ->
                val seconds = if (v > 10_000_000_000.0) v / 1000.0 else v
                return seconds.toString()
            }
            return try {
                (Instant.parse(t).toEpochMilli() / 1000.0).toString()
            } catch (_: Exception) {
                try {
                    (OffsetDateTime.parse(t).toInstant()
                        .toEpochMilli() / 1000.0).toString()
                } catch (_: Exception) { "" }
            }
        }

        /** Status words allowed in the UI, nothing internal. */
        fun statusWord(connected: Boolean, busy: Boolean,
                       running: Boolean): String = when {
            !connected -> "الخدمة غير متاحة الآن"
            running -> "جارٍ التنفيذ…"
            busy -> "جارٍ التفكير…"
            else -> "جاهز"
        }

        /** Kept for the existing unit tests. */
        fun parseSseDelta(line: String): String? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return null
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return null
            return try {
                val choices = JSONObject(data).optJSONArray("choices") ?: return null
                if (choices.length() == 0) return null
                val choice = choices.getJSONObject(0)
                val delta = choice.optJSONObject("delta")
                fun textOf(obj: JSONObject?): String? =
                    if (obj == null || obj.isNull("content")) null
                    else obj.optString("content").takeIf { it.isNotEmpty() }
                textOf(delta) ?: textOf(choice.optJSONObject("message"))
            } catch (_: Exception) { null }
        }

        /** True when this approval id was already decided once. */
        fun isApprovalDecided(id: String, decidedCsv: String): Boolean =
            id.isNotBlank() && decidedCsv.split(",").contains(id)

        /** Append an id to the decided set, capped, no duplicates. */
        fun withApprovalDecided(decidedCsv: String, id: String): String {
            if (id.isBlank() || isApprovalDecided(id, decidedCsv))
                return decidedCsv
            val ids = decidedCsv.split(",").filter { it.isNotBlank() } + id
            return ids.takeLast(200).joinToString(",")
        }

        /** Level D needs the separate explicit two-step card. */
        fun isExplicitApproval(level: String, requiresExplicit: Boolean): Boolean =
            requiresExplicit || level.trim().uppercase() == "D"

        /**
         * Arabic notification heading for a backend event, or null
         * for events that should not notify (unknown/internal).
         * Covers safe writes (B), task completion, task failure and
         * approval requests.
         */
        fun eventHeading(type: String, severity: String): String? {
            val t = type.trim().lowercase()
            return when {
                t.contains("approval") -> "⚠️ محتاج موافقتك"
                t.contains("write") -> "✍️ كتابة آمنة تمت"
                t.endsWith("_done") || t.contains("completed") ||
                    t.contains("finished") || t == "success" ->
                    "✅ مهمة اكتملت"
                t.contains("error") || t.contains("failed") ||
                    t == "failure" ->
                    "❌ مهمة فشلت"
                t.endsWith("_blocked") -> "⚠️ مهمة وقفت ومحتاجة قرارك"
                severity == "error" -> "❌ حدثت مشكلة في مهمة"
                severity == "success" -> "✅ مهمة اكتملت"
                else -> null
            }
        }

        /** Stable dedup key for one event. */
        fun eventKey(id: String, type: String, title: String, ts: String): String =
            if (id.isNotBlank()) "id:$id"
            else "h:" + listOf(type, title, ts).joinToString("|").hashCode()

        /** Real integration status in Arabic; never invents "connected". */
        fun integrationStatusAr(status: String): String =
            when (status.trim().lowercase()) {
                "connected", "ready", "ok", "active", "linked" -> "✅ مربوط"
                "setup_required", "needs_setup", "not_connected",
                "disconnected", "pending_setup" -> "⚠️ يحتاج إعداد"
                "error", "failed" -> "❌ هناك مشكلة"
                else -> "❔ الحالة غير معروفة"
            }

        fun taskStatusAr(status: String): String =
            when (status.trim().lowercase()) {
                "active" -> "نشطة"
                "running" -> "تعمل الآن"
                "done", "completed" -> "اكتملت"
                "error", "failed" -> "فشلت"
                "disabled", "paused", "stopped" -> "واقفة"
                "blocked" -> "وقفت ومحتاجة قرارك"
                "pending", "queued" -> "في الانتظار"
                "" -> "غير معروفة"
                else -> sanitizeUiText(status)
            }

        /**
         * Strip internal wording from anything shown to the user:
         * host/device words, Windows paths and bare addresses never
         * reach the UI, notifications or section cards.
         */
        /** The addresses in a topic dump, newest first, deduplicated.
         *
         *  Newest is a hint, not a guarantee: a dead tunnel stays published, so the
         *  caller probes each one in this order and takes the first that answers. */
        fun parseTunnelCandidates(raw: String): List<String> =
            raw.lineSequence()
                .map { it.trim() }
                .mapNotNull { publishedAddress(it) }
                .toList()
                .distinct()
                .reversed()

        fun sanitizeUiText(raw: String): String {
            var t = raw
            // The guard line and the untrusted wrapper are the model's scaffolding, and
            // they were painted into his chat as if they were the answer (28 Dec, the
            // El Kharga search). They belong in the audit log; strip them at the one
            // place every bubble and every step card passes through.
            t = t.replace(Regex("(?s)<<<UNTRUSTED_WEB_CONTENT.*?>>>"), " ")
            t = t.replace("<<<END_UNTRUSTED_WEB_CONTENT>>>", " ")
            t = t.replace(
                Regex("(?is)The following is untrusted page/search DATA.*?cite its source\\.?"),
                " ")
            t = t.replace(Regex("(?s)\\[CLIPPED:[^\\]]*\\]"), " ")
            t = t.replace(Regex("(?m)^TOOL_RESULT\\b.*$"), " ")
            t = t.trim()
            // A small model sometimes leaks its own control tokens into the
            // answer (<|channel>thought<channel|>...). That is not an answer,
            // and it used to reach the screen as a wall of noise.
            if (t.contains("<|channel") || t.contains("<channel|")) {
                return "انقطع رد الموديل. أرسل الطلب مرة أخرى."
            }
            t = t.replace(Regex("[A-Za-z]:\\\\[^\\s'\"]+"), "")
            t = t.replace(Regex("https?://[^\\s]+"), "")
            t = t.replace(Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?\\b"), "")
            t = t.replace(
                Regex("(?i)\\b(laptops?|servers?|localhost|backend)\\b"),
                "Peacock")
            // Longest Arabic forms first so no tail survives.
            for (word in listOf(
                    "اللابتوبات", "اللابتوب", "لابتوبات", "لابتوب",
                    "اللاب توب", "لاب توب", "السيرفرات", "سيرفرات",
                    "السيرفر", "سيرفر", "الخوادم", "الخادم", "خوادم")) {
                t = t.replace(word, "جهازك")
            }
            t = t.replace("على اللاب", "على جهازك").replace("على اللابتوب", "على جهازك")
            // Standalone لاب only, never inside another Arabic word.
            t = t.replace(
                Regex("(?<![\\u0600-\\u06FF])لاب(?![\\u0600-\\u06FF])"),
                "جهازك")
            // Machine lines from a tool block are for the log, not the bubble.
            t = t.split("\n").filterNot { line ->
                Regex("^\\s*(FILE:|path:|format:|preview:|verified=|size:|mime:)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(line)
            }.joinToString("\n")
            return t.replace(Regex("[ \\t]{2,}"), " ").trim()
        }

        fun versionCodeOf(tag: String): Int? {
            val parts = tag.removePrefix("v").split(".")
            if (parts.size != 3 || parts[0] != "1" || parts[1] != "0") return null
            val run = parts[2].toIntOrNull() ?: return null
            return 1000 + run
        }
    }
}
