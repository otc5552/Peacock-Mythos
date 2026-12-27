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
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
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
    private var peacockStage: PeacockStageView? = null
    private lateinit var scroll: ScrollView
    private lateinit var messagesBox: LinearLayout
    private lateinit var input: EditText
    private lateinit var sendButton: Button
    private lateinit var drawer: View
    private lateinit var scrim: View
    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val history = mutableListOf<Pair<String, String>>()
    @Volatile private var busy = false
    private var ecoMode = false
    @Volatile private var eventsRunning = false
    private var eventsThread: Thread? = null
    @Volatile private var reconnectRunning = false
    private var reconnectThread: Thread? = null
    @Volatile private var connected = false
    @Volatile private var agentState = "جاهز"
    @Volatile private var modelReady = false
    @Volatile private var queueDraining = false

    // Peacock Mythos: connection is user-configured and paired, never
    // embedded. A saved device (name + address) is selected in
    // settings; its token lives only as Keystore-encrypted text.
    private val server: String
        get() = normalizeServer(activeDevice()?.optString("address").orEmpty()
            .ifBlank { prefs.getString(KEY_SERVER, "") ?: "" })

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
        window.statusBarColor = BLACK
        window.navigationBarColor = BLACK
        setContentView(buildUi())
        loadHistory()
        if (history.isEmpty()) {
            addBubble("assistant",
                "أهلًا  🦚 أنا Peacock Mythos 4.5، بنفّذ أوامر فعلًا: ملفات وأوامر وبحث ومنظومة. اكتب طلبك، والأمر الحساس هيظهرلك بطاقة موافقة قبل ما يتنفذ.")
        } else {
            history.forEach { (role, text) -> addBubble(role, text) }
        }
        createNotificationChannel()
        requestPhonePermissions()
        explainNotificationsOnce()
        restorePendingState()
        startEventPolling()
        startReconnectLoop()
        checkHealth()
        checkUpdate(silent = true)
        if (server.isBlank()) {
            addBubble("assistant",
                "محتاج إعداد الاتصال مرة واحدة: افتح الإعدادات، " +
                "اكتب العنوان والمنفذ، وبعدين اعمل اقتران بالرمز المؤقت.")
        }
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
                    addBubble("assistant", "في موافقة كانت مستنياك:")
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
                    "في مهمة كانت شغالة قبل ما التطبيق يقفل: " +
                    sanitizeUiText(task.optString("goal").take(160)) +
                    "\nهتابع حالتها أول ما الاتصال يرجع.")
            }
        } catch (_: Exception) { }
        try {
            val rawDecision = prefs.getString(KEY_PENDING_DECISION, "") ?: ""
            if (rawDecision.isNotBlank()) {
                val d = JSONObject(rawDecision)
                addBubble("assistant", "في قرار موافقة كان مستني الاتصال، هبعته دلوقتي.")
                decideApproval(d.optString("id"), d.optBoolean("approved"),
                    d.optBoolean("explicit"))
            }
        } catch (_: Exception) { }
        val queued = pendingQueue().length()
        if (queued > 0) addBubble("assistant",
            "في $queued رسالة في الانتظار، هتتبعت أول ما الاتصال يرجع.")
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
            .setTitle("🔔 إشعارات Peacock")
            .setMessage("هنبعتلك إشعار على الموبايل لما: تتم كتابة آمنة، " +
                "أو مهمة تخلص، أو مهمة تفشل، أو إجراء يحتاج موافقتك. " +
                "تقدر تقفل الإشعارات أي وقت من إعدادات أندرويد.")
            .setPositiveButton("فعّل الإشعارات") { _, _ ->
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
            }
            .setNegativeButton("مش دلوقتي", null)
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
            setTextColor(Color.WHITE)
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
        val frame = FrameLayout(this).apply { setBackgroundColor(BLACK) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BLACK)
        }

        // Header: side circles, centre avatar + name pill
        val header = FrameLayout(this).apply { setPadding(dp(12), dp(10), dp(12), 0) }
        val leftBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(circleButton("✏️") { newChat() })
            addView(circleButton("⚙️") { toggleSettings(true) })
        }
        header.addView(leftBtns, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP))
        header.addView(circleButton("☰") { toggleDrawer(true) },
            FrameLayout.LayoutParams(dp(52), dp(52), Gravity.END or Gravity.TOP))

        val centre = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        peacockStage = PeacockStageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(230), dp(148))
            contentDescription = "طاووس بيكوك الحي"
        }
        centre.addView(peacockStage)
        val namePill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(DARK, 26)
            setPadding(dp(22), dp(7), dp(22), dp(8))
            layoutParams = LinearLayout.LayoutParams(-2, -2)
                .apply { topMargin = -dp(10) }
        }
        namePill.addView(TextView(this).apply {
            text = "Peacock Mythos 4.5"
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        statusView = TextView(this).apply {
            text = "بيتحقق…"
            textSize = 12.5f
            setTextColor(Color.rgb(190, 190, 200))
            gravity = Gravity.CENTER
        }
        statusView.addTextChangedListener(object : TextWatcher {
            private var rewriting = false
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(e: Editable?) {
                if (rewriting) return
                val mapped = when (e?.toString()) {
                    "يفكر…" -> "جاري التفكير..."
                    "بينفّذ…" -> "جاري العمل..."
                    "جاهز" -> "متصل · جاهز"
                    else -> null
                } ?: return
                rewriting = true
                statusView.text = mapped
                rewriting = false
            }
        })
        namePill.addView(statusView)
        centre.addView(namePill)
        header.addView(centre, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL))
        root.addView(header)

        // Quick action chips
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(8), dp(10), dp(2))
        }
        listOf(
            "🖥 الحالة" to "اعرض التاريخ والوقت وحالة Peacock",
            "🐙 افحص GitHub" to "افحص مستودعاتي على GitHub واعرض آخر نشاط",
            "📁 ملفاتي" to "اعرض ملفاتي",
            "🧠 المنظومة" to "اعرض حالة Peacock: الذاكرة والمهام والمشاريع"
        ).forEach { (label, prompt) ->
            chips.addView(Button(this).apply {
                text = label
                textSize = 13f
                setTextColor(GOLD_LIGHT)
                background = rounded(DARK, 20, Color.rgb(90, 74, 20))
                minWidth = 0; minimumWidth = 0
                setPadding(dp(14), dp(4), dp(14), dp(4))
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                    .apply { setMargins(dp(3), 0, dp(3), 0) }
                setOnClickListener { sendText(prompt) }
            })
        }
        chips.addView(Button(this).apply {
            text = "🏗 مشروع معقد"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = rounded(MUSTARD, 20)
            minWidth = 0; minimumWidth = 0
            setPadding(dp(14), dp(4), dp(14), dp(4))
            setOnClickListener {
                ecoMode = !ecoMode
                toast(if (ecoMode) "وضع المشروع المعقد: المنظومة هتخطط وتنفذ وتختبر"
                      else "رجعنا لوضع التنفيذ العادي")
            }
        })
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        })

        messagesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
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
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(180, 180, 190))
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
            setTextColor(Color.WHITE)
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
        return frame
    }

    private fun buildDrawer(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BLACK)
            setPadding(dp(20), dp(26), dp(20), dp(16))
        }
        panel.addView(TextView(this).apply {
            text = "Peacock Mythos 4.5"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        panel.addView(TextView(this).apply {
            text = "الأقسام"
            textSize = 13f
            setTextColor(Color.rgb(150, 150, 160))
            setPadding(0, dp(18), 0, dp(10))
        })
        fun item(icon: String, label: String, selected: Boolean = false,
                 action: () -> Unit): View =
            TextView(this).apply {
                text = "$icon   $label"
                textSize = 18f
                setTextColor(Color.WHITE)
                if (selected) background = rounded(DARK, 18)
                setPadding(dp(16), dp(13), dp(16), dp(13))
                setOnClickListener { toggleDrawer(false); action() }
            }
        panel.addView(item("💬", "دردشة أساسية", true) { })
        panel.addView(item("✏️", "محادثة جديدة") { newChat() })
        panel.addView(item("🧠", "الذاكرة") {
            sendText("استرجع من ذاكرتك أهم المعلومات المحفوظة عني وعن مشاريعي واعرضها") })
        panel.addView(item("📁", "ملفاتي") {
            sendText("اعرض ملفاتي") })
        panel.addView(item("🐙", "GitHub") {
            sendText("افحص مستودعاتي على GitHub واعرض آخر نشاط") })
        panel.addView(item("🏗", "مشروع معقد") {
            ecoMode = true
            toast("اكتب هدف المشروع وابعته، المنظومة هتبنيه")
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
            text = "كل قسم هنا بيتنفذ فعلًا."
            textSize = 14f
            setTextColor(Color.rgb(170, 170, 180))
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
            setTextColor(Color.WHITE)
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
                    0 -> sendText("اعرض التاريخ والوقت وحالة Peacock")
                    1 -> sendText("افحص مستودعاتي على GitHub واعرض آخر نشاط")
                    2 -> sendText("اعرض ملفاتي")
                    3 -> { input.setText("ابحث في الويب عن: ")
                           input.setSelection(input.text.length); input.requestFocus() }
                    4 -> { ecoMode = true
                           toast("اكتب هدف المشروع وابعته، المنظومة هتبنيه")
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
                                "موعد من Peacock")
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
            toast("فعّل صلاحية الموقع وبعدين جرّب تاني")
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
            } else toast("الموقع لسه مش جاهز، شغّل GPS وجرّب تاني")
        } catch (_: Exception) { toast("مش قادر أقرأ الموقع دلوقتي") }
    }

    private fun voiceInput() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7)
            toast("فعّل صلاحية الميكروفون للإملاء الصوتي وبعدين جرّب تاني")
            return
        }
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "اتكلم")
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, 42)
        } catch (_: Exception) {
            toast("التعرف الصوتي مش متاح على الجهاز ده")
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
            input.setText("جهة الاتصال اللي اخترتها: $name — ")
            input.setSelection(input.text.length)
        }
    }

    /** Real attachment upload: multipart to the bridge upload point
     *  with the paired device token and honest percent progress.
     *  Falls back to /upload only when /agent/upload is absent. */
    private fun uploadAttachment(uri: Uri) {
        if (server.isBlank()) { toast("اعمل إعداد الاتصال الأول من الإعدادات"); return }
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
            toast("الملف أكبر من ١٠٠ ميجا، مش هقدر أرفعه"); return
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val bubble = addBubble("assistant", "بيرفع المرفق… ٠٪")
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
                                bubble.text = "بيرفع المرفق… $pct٪"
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
                    bubble.text = "اترفع المرفق ✅ " + sanitizeUiText(stored)
                    val prefix = "المرفق المرفوع: " + stored +
                        (if (ref.isNotBlank()) " (مرجع: $ref)" else "") +
                        "\nحلّل المرفق ده وقولي أهم ما فيه: "
                    input.setText(prefix + input.text.toString())
                    input.setSelection(input.text.length)
                    input.requestFocus()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    bubble.text = "مش قادر أرفع المرفق دلوقتي. " +
                        "اتأكد إنك متصل وجرّب تاني."
                }
            }
        }
    }

    /** Authenticated download through the system download manager:
     *  the token travels in a header, never in the visible address. */
    private fun downloadFile(fname: String) {
        if (server.isBlank()) { toast("اعمل إعداد الاتصال الأول من الإعدادات"); return }
        try {
            val request = DownloadManager.Request(
                Uri.parse("$server/agent/file?name=" + Uri.encode(fname)))
                .setTitle(sanitizeUiText(fname))
                .setDescription("Peacock Mythos 4.5")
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
        } catch (_: Exception) { toast("مش قادر أبدأ التنزيل دلوقتي") }
    }

    private fun addBubble(role: String, text: String): TextView {
        val mine = role == "user"
        val bubble = TextView(this).apply {
            this.text = sanitizeUiText(text)
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            background = rounded(if (mine) MUSTARD else DARK, 26)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            maxWidth = (resources.displayMetrics.widthPixels * 0.84).toInt()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.START else Gravity.END
            setPadding(0, dp(4), 0, dp(4))
            addView(bubble)
        }
        messagesBox.addView(row)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        return bubble
    }

    /** Tool execution steps card, gold-edged, under the reply. */
    private fun addStepsCard(steps: JSONArray?) {
        if (steps == null || steps.length() == 0) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.rgb(20, 18, 10), 20, Color.rgb(120, 96, 24))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { setMargins(0, dp(4), 0, dp(6)) }
        }
        card.addView(TextView(this).apply {
            text = "⚙️ خطوات التنفيذ"
            textSize = 14f
            setTextColor(GOLD_LIGHT)
            typeface = Typeface.DEFAULT_BOLD
        })
        for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i) ?: continue
            val mark = when (s.optString("status")) {
                "done" -> "✅"; "error" -> "❌"; else -> "⏳"
            }
            card.addView(TextView(this).apply {
                text = "$mark ${sanitizeUiText(s.optString("summary"))}"
                textSize = 14f
                setTextColor(Color.rgb(235, 230, 215))
                setPadding(0, dp(5), 0, 0)
            })
            val out = s.optString("output").trim()
            val fileMatch = Regex("FILE:([^\\n]+)").find(out)
            val fname = fileMatch?.groupValues?.get(1)?.trim().orEmpty()
            if (fileMatch != null) {
                card.addView(Button(this).apply {
                    text = "⬇️ فتح / تحميل ${sanitizeUiText(fname)}"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    background = rounded(MUSTARD, 16)
                    layoutParams = LinearLayout.LayoutParams(-1, -2)
                        .apply { setMargins(0, dp(6), 0, dp(2)) }
                    setOnClickListener { downloadFile(fname) }
                })
            }
            if (out.contains("SOURCES:")) {
                card.addView(TextView(this).apply {
                    text = "🔗 المصادر:\n" +
                        sanitizeUiText(out.substringAfter("SOURCES:").trim())
                    textSize = 12.5f
                    setTextColor(GOLD_LIGHT)
                    setTextIsSelectable(true)
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                })
            }
            if (fileMatch != null) {
                // A file step carries machine lines: FILE:, verified=true,
                // path: C:\... The path is stripped by sanitizeUiText, so the
                // card used to read "path: " with nothing after it. Say what
                // happened in one line and leave the machine text out.
                val sizeMatch = Regex("(\\d+)\\s*bytes").find(out)
                val sizeText = sizeMatch?.groupValues?.get(1)
                    ?.let { "$it بايت" }.orEmpty()
                val verified = out.contains("verified=true")
                card.addView(TextView(this).apply {
                    text = "تم إنشاء $fname" +
                        (if (sizeText.isNotEmpty()) " ($sizeText)" else "") +
                        (if (verified) " والتحقق منه" else "")
                    textSize = 12.5f
                    setTextColor(Color.rgb(170, 165, 150))
                    setTextIsSelectable(true)
                    setPadding(dp(8), dp(2), dp(8), dp(4))
                })
            } else if (out.isNotEmpty()) card.addView(TextView(this).apply {
                text = sanitizeUiText(out.take(700))
                textSize = 12f
                setTextColor(Color.rgb(170, 165, 150))
                setTextIsSelectable(true)
                setPadding(dp(8), dp(2), dp(8), dp(4))
            })
        }
        messagesBox.addView(card)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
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
            else rounded(Color.rgb(34, 24, 6), 22, GOLD)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { setMargins(0, dp(5), 0, dp(7)) }
        }
        card.addView(TextView(this).apply {
            text = if (explicit)
                "⛔ موافقة صريحة منفصلة — إجراء لا يمكن التراجع عنه"
            else "⚠️ محتاج موافقتك قبل التنفيذ"
            textSize = 16f
            setTextColor(if (explicit) Color.rgb(255, 150, 140) else GOLD_LIGHT)
            typeface = Typeface.DEFAULT_BOLD
        })
        if (explicit) card.addView(TextView(this).apply {
            text = "ده إجراء خطير: حذف نهائي أو دفع أو حاجة حساسة، " +
                "ومش هينفع نرجع فيه بعد التنفيذ. اقرأ التفاصيل كويس، " +
                "وموافقتك هنا منفصلة عن أي موافقة عادية."
            textSize = 14.5f
            setTextColor(Color.rgb(255, 215, 210))
            setPadding(0, dp(6), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = sanitizeUiText(approval.optString("summary")) +
                if (why.isNotBlank()) "\n" + sanitizeUiText(why) else ""
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, dp(6), 0, dp(10))
        })
        val status = TextView(this).apply {
            textSize = 13.5f
            setTextColor(Color.rgb(255, 190, 180))
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(status)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val approveBtn = Button(this).apply {
            text = if (explicit) "أنا موافق صراحة" else "✅ وافق ونفّذ"
            setTextColor(Color.WHITE)
            background = rounded(
                if (explicit) Color.rgb(150, 35, 28) else MUSTARD, 20)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { setMargins(dp(4), 0, dp(4), 0) }
        }
        val rejectBtn = Button(this).apply {
            text = "⛔ ارفض ووقّف"
            setTextColor(Color.WHITE)
            background = rounded(Color.rgb(70, 70, 78), 20)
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
                status.text = "خطوة أخيرة: دوس «تأكيد نهائي» عشان يتنفذ، " +
                    "أو «ارفض ووقّف» عشان يتلغي خالص."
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
                history.add(o.getString("role") to o.getString("text"))
            }
        } catch (_: Exception) { history.clear() }
    }

    private fun saveHistory() {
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
        messagesBox.removeAllViews()
        addBubble("assistant", "محادثة جديدة  🦚 اكتب طلبك وهنفّذ.")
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
            setTextColor(Color.WHITE)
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
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        if (detail.isNotBlank()) card.addView(TextView(this).apply {
            text = sanitizeUiText(detail)
            textSize = 14f
            setTextColor(Color.rgb(205, 205, 215))
            setPadding(0, dp(5), 0, 0)
        })
        if (actionLabel != null && action != null) {
            card.addView(Button(this).apply {
                text = sanitizeUiText(actionLabel)
                textSize = 14.5f
                setTextColor(Color.WHITE)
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
        sectionCard("بيحمّل…", "")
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
                        sectionCard("فاضي لسه",
                            "مفيش محتوى هنا دلوقتي، هيظهر لما يبقى فيه شغل أو ملفات أو أهداف.")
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
                                if (item.optBoolean("done")) "إرجاع كهدف نشط"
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
                    sectionCard("مش متصل", "افتح الإعدادات ← الاتصال والاقتران، واكتب العنوان والمنفذ ورمز الاقتران، واضغط اقتران.")
                }
            }
        }
    }

    private fun addGoalDialog() {
        val field = EditText(this).apply { hint = "هدفك ايه؟" }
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
                        runOnUiThread { toast("مش قادر أحفظ الهدف دلوقتي") }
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
                runOnUiThread { toast("مش قادر أحدّث الهدف دلوقتي") }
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
                    sectionCard("مش متصل", "افتح الإعدادات ← الاتصال والاقتران، واكتب العنوان والمنفذ ورمز الاقتران، واضغط اقتران.")
                    return@runOnUiThread
                }
                val stopped = status?.optBoolean("stopped") == true
                sectionCard(
                    if (stopped) "⛔ كل الوكلاء واقفين" else "✅ الوكلاء شغالين",
                    if (stopped) "مفيش مهام جديدة هتتنفذ لحد ما تستأنف."
                    else "تقدر توقف كل حاجة فورًا في أي وقت.",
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
                            " — اتنفذت ${t.optInt("run_count")} مرة",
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
                            " — اتنفذت ${t.optInt("run_count")} مرة",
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
                    toast(if (currentlyStopped) "استؤنف الشغل"
                          else "اتوقف كل حاجة فورًا")
                    openSection("tasks")
                }
            } catch (_: Exception) {
                runOnUiThread { toast("مش قادر أنفّذ دلوقتي، جرّب تاني") }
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
                runOnUiThread { toast("مش قادر أحدّث المهمة دلوقتي") }
            }
        }
    }

    private fun ecoResume(id: String) {
        toast("المهمة بتستأنف، هتاخد وقتها…")
        io.execute {
            try {
                httpPost("$server/eco/resume",
                    JSONObject().put("id", id).toString(), 7_200_000)
                runOnUiThread { toast("المهمة خلّصت مرحلتها"); openSection("tasks") }
            } catch (_: Exception) {
                runOnUiThread { toast("المهمة وقفت، شوف حالتها في المهام") }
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
                    sectionCard("حالة التكاملات مش متاحة دلوقتي",
                        "مش قادر أجيب الحالة الحقيقية، فمش هعرض قائمة " +
                            "مش مؤكدة. جرّب تاني بعد شوية.")
                    return@runOnUiThread
                }
                if (found.length() == 0) {
                    sectionCard("مفيش تكاملات معرّفة لسه", "")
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
                        if (google && needsSetup) "🔗 اربط Google"
                        else null) {
                        if (google && needsSetup) connectGoogle()
                    }
                }
                sectionCard("تسجيل الدخول بنفسك",
                    "أي تكامل يحتاج إعداد، تسجيل دخوله بيتم بنفسك " +
                        "ومش هنطلب منك كلمة سر أو كود في الشات أبدًا.")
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
        toast("بنجهز شاشة موافقة Google…")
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
                        .ifBlank { "الربط لسه محتاج إعداد Google الأول" }
                } catch (_: Exception) {
                    "الربط لسه محتاج إعداد Google الأول"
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

    private fun refreshSettings() {
        val mode = prefs.getString(KEY_APPROVAL, "sensitive")
        approvalModeView.text = if (mode == "always")
            "الوضع الحالي: اسألني قبل كل تنفيذ"
        else "الوضع الحالي: اسألني قبل الأوامر الحساسة بس"
        notifView.text = if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED)
            "الإشعارات: مفعّلة" else "الإشعارات: مش مفعّلة"
        if (::addressField.isInitialized && addressField.text.isBlank()) {
            val (host, port) = splitAddress(server)
            addressField.setText(host); portField.setText(port)
        }
        if (::deviceNameField.isInitialized && deviceNameField.text.isBlank())
            deviceNameField.setText(activeDevice()?.optString("name").orEmpty())
        refreshDevicesBox()
        settingsStatus.text = "بيتحقق…"
        io.execute {
            val text = try {
                if (server.isBlank()) "غير متصل ❌"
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
                        !connected -> "غير متصل ❌"
                        running -> "بينفّذ…"
                        loaded -> "متصل ✅ جاهز"
                        else -> "متصل ✅"
                    }
                }
            } catch (_: Exception) { connected = false; "غير متصل ❌" }
            runOnUiThread {
                settingsStatus.text = text
                if (::connDetailView.isInitialized) {
                    val paired = deviceToken() != null
                    connDetailView.text =
                        "الاتصال: " + if (connected) "متصل" else "غير متصل" +
                        "\nالنموذج: " + if (connected && modelReady) "جاهز"
                            else if (connected) "يفكر…" else "—" +
                        "\nالوكيل: " + agentState +
                        "\nالاقتران: " + if (paired) "مقترن ✅" else "مش مقترن" +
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
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(160, 160, 170))
            background = rounded(Color.rgb(24, 24, 28), 14)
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
        if (base.isBlank()) { toast("اكتب العنوان الأول"); return }
        toast("بيفحص…")
        io.execute {
            val msg = try {
                val (code, body) = httpGetWithCode("$base/discover", 8_000)
                when {
                    code in 200..299 -> {
                        val o = JSONObject(body)
                        val name = sanitizeUiText(
                            o.optString("name").ifBlank { "Peacock" })
                        "لقيناه ✅ $name" +
                            if (o.optBoolean("pairing", true))
                                " — جاهز للاقتران" else ""
                    }
                    code == 404 -> "وصلنا، بس الاكتشاف مش متاح لسه. " +
                        "جرّب الاقتران أو احفظ العنوان."
                    else -> "مش متصل ❌ اتأكد من العنوان والمنفذ"
                }
            } catch (_: Exception) {
                "مش متصل ❌ اتأكد من العنوان والمنفذ"
            }
            runOnUiThread { toast(msg) }
        }
    }

    private fun saveEnteredAddress(pairedToken: String? = null,
                                   pairedId: String = "") {
        val base = enteredAddress()
        if (base.isBlank()) { toast("اكتب العنوان الأول"); return }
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
            toast("مش قادر أحفظ الاقتران بأمان على الجهاز ده")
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
        if (base.isBlank()) { toast("اكتب العنوان الأول"); return }
        if (code.isBlank()) { toast("اكتب رمز الاقتران المؤقت"); return }
        val name = deviceNameField.text.toString().trim().ifBlank { "موبايلي" }
        toast("بيقترن…")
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
                    toast("الاقتران ما تمش. اتأكد من الرمز والعنوان وجرّب تاني.")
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
                text = "مفيش أجهزة محفوظة لسه."
                textSize = 13.5f
                setTextColor(Color.rgb(190, 190, 200))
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
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (id != activeId) row.addView(Button(this).apply {
                text = "تبديل"; textSize = 13f
                setTextColor(Color.WHITE)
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
                setTextColor(Color.WHITE)
                background = rounded(Color.rgb(70, 70, 78), 14)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("حذف الجهاز المحفوظ؟")
                        .setMessage("هيتمسح من التطبيق ده بس، " +
                            "وهتحتاج اقتران جديد لو رجعتله.")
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
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), 0, 0, 0)
        })
        panel.addView(head)
        panel.addView(TextView(this).apply {
            text = "🦚 Peacock Mythos 4.5"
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
                setTextColor(Color.WHITE)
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
                setTextColor(Color.WHITE)
                background = rounded(if (gold) MUSTARD else Color.rgb(58, 58, 66), 18)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { setMargins(0, dp(8), 0, 0) }
                setOnClickListener { onClick() }
            })
        }

        val conn = card("الحالة")
        settingsStatus = TextView(this).apply {
            text = "بيتحقق…"
            textSize = 15f
            setTextColor(Color.rgb(220, 220, 228))
            setPadding(0, dp(6), 0, 0)
        }
        conn.addView(settingsStatus)
        connDetailView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(200, 200, 210))
            setPadding(0, dp(6), 0, 0)
        }
        conn.addView(connDetailView)
        action(conn, "تحديث الحالة", true) { refreshSettings(); checkHealth() }

        val pairing = card("الاتصال والاقتران")
        pairing.addView(TextView(this).apply {
            text = "اكتب العنوان والمنفذ، واعمل اقتران بالرمز " +
                "المؤقت اللي بيظهر عندك. الاقتران بيتحفظ بأمان " +
                "على الموبايل ده بس."
            textSize = 13.5f
            setTextColor(Color.rgb(190, 190, 200))
            setPadding(0, dp(6), 0, 0)
        })
        addressField = fieldHint(pairing, "العنوان")
        portField = fieldHint(pairing, "المنفذ", numeric = true)
        deviceNameField = fieldHint(pairing, "اسم الجهاز")
        pairCodeField = fieldHint(pairing, "رمز الاقتران المؤقت")
        action(pairing, "🔍 فحص الاكتشاف") { discoverEntered() }
        action(pairing, "🔗 اقتران", true) { pairEntered() }
        action(pairing, "حفظ العنوان") {
            saveEnteredAddress(); toast("اتحفظ ✅")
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
            text = "إشعار على الموبايل لما تتم كتابة آمنة، أو مهمة " +
                "تخلص، أو مهمة تفشل، أو إجراء يحتاج موافقتك. " +
                "كل حدث بيوصلك مرة واحدة بس."
            textSize = 13.5f
            setTextColor(Color.rgb(190, 190, 200))
            setPadding(0, dp(6), 0, 0)
        })
        notifView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.rgb(220, 220, 228))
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
            setTextColor(Color.rgb(220, 220, 228))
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

        val perms = card("صلاحيات التليفون")
        perms.addView(TextView(this).apply {
            text = "كل صلاحية لاستخدام واضح بس، وتقدر تقفلها أي وقت من إعدادات أندرويد."
            textSize = 13.5f
            setTextColor(Color.rgb(190, 190, 200))
            setPadding(0, dp(6), 0, 0)
        })
        fun perm(label: String, why: String, permission: String?) {
            perms.addView(TextView(this).apply {
                text = "$label — $why"
                textSize = 14.5f
                setTextColor(Color.rgb(230, 230, 238))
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
        perm("الإشعارات", "تنبيهك لما مهمة تخلص أو تحتاج موافقتك",
            Manifest.permission.POST_NOTIFICATIONS)
        perm("الميكروفون", "الإملاء الصوتي من زر الميكروفون",
            Manifest.permission.RECORD_AUDIO)
        perm("الموقع", "إرسال موقعك الحالي لما تطلب من زر +",
            Manifest.permission.ACCESS_FINE_LOCATION)
        perm("جهات الاتصال", "اختيار جهة اتصال وإرسالها للوكيل من زر +",
            Manifest.permission.READ_CONTACTS)
        perm("التقويم", "إضافة حدث لما تطلب من زر +",
            Manifest.permission.WRITE_CALENDAR)

        val tok = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(DARK, 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        tok.addView(TextView(this).apply {
            text = "🔑 رمز الاتصال"
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        tok.addView(TextView(this).apply {
            text = if (accessToken().isEmpty())
"مش متسجل. الصق رمز الاتصال هنا، وبعد ما يتسجل التطبيق " +
                    "بيبعته مع كل طلب."
            else "متسجل — التطبيق بيبعته مع كل طلب."
            textSize = 14f
            setTextColor(Color.rgb(170, 170, 180))
            setPadding(0, dp(6), 0, dp(10))
        })
        tok.addView(Button(this).apply {
            text = "إدخال الرمز"
            setTextColor(Color.WHITE)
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
                        toast("اتحفظ الرمز")
                        toggleSettings(true)
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
        })
        val tokenStatus = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(Color.rgb(200, 200, 120))
            setPadding(0, dp(8), 0, 0)
        }
        tok.addView(tokenStatus)
        tok.addView(Button(this).apply {
            text = "اختبر الرمز"
            setTextColor(Color.WHITE)
            background = rounded(DARK, 16)
            setOnClickListener {
                if (accessToken().isEmpty()) {
                    tokenStatus.text = "مفيش رمز محفوظ."
                    return@setOnClickListener
                }
                io.execute {
                    val msg = try {
                        val code = httpGetWithCode("$server/agent/status", 8_000).first
                        when (code) {
                            200 -> "الرمز مقبول — البريدج بيقبله ✅"
                            401 -> "الرمز مرفوض — البريدج بيطلب رمز تاني ❌"
                            403 -> "مرفوض: الجهاز مش على الشبكة المسموحة"
                            else -> "رد غير متوقع من البريدج: $code"
                        }
                    } catch (_: Exception) {
                        "مش قادر أوصل للبريدج دلوقتي"
                    }
                    runOnUiThread { tokenStatus.text = msg }
                }
            }
        })
        panel.addView(tok, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(12)) })

        val upd = card("التحديثات")
        action(upd, "فحص التحديثات", true) { checkUpdate(silent = false) }

        val clear = card("سجل الشات")
        action(clear, "مسح سجل الشات المحلي") {
            AlertDialog.Builder(this)
                .setTitle("مسح سجل الشات؟")
                .setMessage("هيتمسح سجل المحادثة من التطبيق ده بس.")
                .setPositiveButton("امسح") { _, _ ->
                    history.clear(); saveHistory()
                    messagesBox.removeAllViews()
                    addBubble("assistant", "اتمسح السجل  🦚 محادثة جديدة.")
                    toast("اتمسح سجل الشات")
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
        // Deterministic runner: no model in the loop. One command, one result,
        // exactly as typed. Deployments and fixes must not depend on the model
        // deciding to cooperate.
        val tools = card("🛠 تشغيل أمر")
        tools.addView(TextView(this).apply {
            text = "بينفّذ الأمر زي ما هو، من غير ما الموديل يتدخل."
            textSize = 13f
            setTextColor(Color.rgb(150, 150, 160))
            setPadding(0, dp(4), 0, dp(2))
        })
        action(tools, "اكتب أمر وشغّله", gold = true) {
            val field = EditText(this).apply {
                hint = "powershell -NoProfile -Command ..."
                setTextColor(Color.WHITE)
                setHintTextColor(Color.rgb(140, 140, 150))
                setSingleLine(false)
                minLines = 2
            }
            AlertDialog.Builder(this)
                .setTitle("تشغيل أمر")
                .setView(field)
                .setPositiveButton("شغّل") { _, _ ->
                    val cmd = field.text.toString().trim()
                    if (cmd.isEmpty()) {
                        toast("اكتب الأمر الأول")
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
            text = "كل حاجة بتتدار تلقائيًا، وانت بس اطلب ووافق على الحساس."
            textSize = 13f
            setTextColor(Color.rgb(150, 150, 160))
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
            CHANNEL_EVENTS, "إشعارات Peacock",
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
            (getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager)
                .notify(key.hashCode(), notification)
        } catch (_: Exception) { }
    }

    // ---------- network ----------

    private fun checkHealth() {
        io.execute {
            val text = try {
                if (server.isBlank()) "غير متصل"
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
                        !connected -> "غير متصل"
                        busy || running -> agentState
                        loaded && owner -> "متصل · جاهز · تنفيذ مباشر"
                        loaded -> "متصل · جاهز"
                        else -> "متصل"
                    }
                }
            } catch (_: Exception) {
                connected = false
                "غير متصل"
            }
            runOnUiThread { statusView.text = text }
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
            toast("في الانتظار، هتتبعت أول ما يفضى الاتصال")
        drainQueue()
    }

    private fun drainQueue() {
        if (server.isBlank()) return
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
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(2_500)
            try {
                val st = JSONObject(httpGet("$server/agent/chat?id=" + job, 25_000))
                if (st.optString("status") == "done") {
                    return st.optJSONObject("result") ?: JSONObject().put("reply", "")
                }
            } catch (e: Exception) {
                android.util.Log.i("PeacockChat", "poll failed: " + e)
            }
        }
        return null
    }

    /** A job started before the app died: pick it up instead of losing it. */
    private fun resumePendingJob() {
        val job = prefs.getString(KEY_PENDING_JOB, "") ?: ""
        if (job.isBlank() || busy) return
        android.util.Log.i("PeacockChat", "resuming job " + job)
        busy = true
        sendButton.isEnabled = false
        val bubble = addBubble("assistant", "بيفكر… (استكمال)")
        io.execute {
            val result = awaitChatJob(job)
            prefs.edit().remove(KEY_PENDING_JOB).apply()
            var reply = ""
            if (result == null) {
                reply = "الطلب اللي فات خد وقت أطول من المعتاد. جرّب تسألني النتيجة."
                runOnUiThread { bubble.text = reply }
            } else {
                reply = renderAgentResult(result, bubble)
            }
            finishBusy(reply)
        }
    }

    private fun finishBusy(reply: String) {
        runOnUiThread {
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
        agentState = "يفكر…"
        var bubbleRef: TextView? = null
        val bubbleLatch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            bubbleRef = addBubble("assistant", "يفكر…")
            statusView.text = "يفكر…"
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
                    bubble.text = "$agentState ($secs ثانية)"
                    statusView.text = agentState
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
            history.takeLast(16).forEach { (role, msg) ->
                messages.put(JSONObject().put("role", role).put("content", msg))
            }
            val payload = JSONObject().put("messages", messages)
                .put("approval_mode",
                    prefs.getString(KEY_APPROVAL, "sensitive")).toString()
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
                reply = "الطلب خد وقت أطول من المعتاد. جرّب تسألني النتيجة."
                runOnUiThread { bubble.text = reply }
            } else {
                reply = renderAgentResult(result, bubble)
            }
            connected = true
        } catch (e: IOException) {
            ok = false
            connected = false
            runOnUiThread {
                bubble.text = "غير متصل دلوقتي. لو دي أول مرة، افتح الإعدادات ← الاتصال والاقتران واعمل اقتران. رسالتك في الانتظار " +
                    "وهتتبعت أول ما الاتصال يرجع."
                statusView.text = "غير متصل"
            }
        } catch (_: Exception) {
            reply = "حصلت مشكلة في الرد. جرّب تاني."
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
        agentState = "بينفّذ…"
        // Persist until the bridge confirms, so a killed process or
        // a dropped connection can retry the same decision once.
        prefs.edit().putString(KEY_PENDING_DECISION, JSONObject()
            .put("id", id).put("approved", approved)
            .put("explicit", explicit).toString()).apply()
        val bubble = addBubble("assistant",
            if (approved) "بينفّذ…" else "بيوقف التنفيذ…")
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
                reply = "غير متصل عشان أكمل القرار. جرّب تاني."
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
        val reply = clean.ifBlank { "مفيش رد من الأداة. جرّب تاني." }
        val steps = o.optJSONArray("steps")
        val approval = o.optJSONObject("approval")
        if (steps != null && steps.length() > 0) agentState = "بينفّذ…"
        runOnUiThread {
            bubble.text = sanitizeUiText(reply)
            addStepsCard(steps)
            if (approval != null) addApprovalCard(approval, approval.optString("why"))
        }
        return reply
    }

    /** Complex project: the ecosystem plans/executes/tests. */
    private fun runEcosystem(goal: String): Boolean {
        busy = true
        agentState = "بينفّذ…"
        var bubbleRef: TextView? = null
        val bubbleLatch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            bubbleRef = addBubble("assistant",
                "بينفّذ… تخطيط وتنفيذ واختبار ومراجعة")
            statusView.text = "بينفّذ…"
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
                                "بينفّذ… عدّى $mins دقيقة" +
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
                    status == "done" -> "المنظومة خلّصت من غير ملخص."
                    else -> "المنظومة وقفت بحالة: $status — تقدر تكملها."
                }
                connected = true
            } finally { poller.interrupt() }
        } catch (e: IOException) {
            ok = false
            connected = false
            finalText = "غير متصل دلوقتي. المشروع في الانتظار " +
                "وهيبدأ أول ما الاتصال يرجع."
        } catch (_: Exception) {
            finalText = "حصلت مشكلة. جرّب تاني."
        }
        if (ok) prefs.edit().remove(KEY_PENDING_TASK).apply()
        runOnUiThread { bubble.text = sanitizeUiText(finalText) }
        finishBusy(if (ok) finalText else "")
        return ok
    }

    /** ينزّل الـAPK بنفسه ويسلّمه لشاشة التثبيت لما يخلص.
     *  قبل كده كان بيفتح متصفح ويقفل، والمستخدم يفضل يدور على الملف. */
    private fun downloadUpdate(url: String) {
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
                    val uri = dm.getUriForDownloadedFile(id)
                    if (uri == null) {
                        toast("التنزيل وقف. افتح الرابط في المتصفح لو حصل تاني.")
                        return
                    }
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                    } catch (_: Exception) {
                        toast("التنزيل خلص. افتح الملف من مجلد التنزيلات.")
                    }
                }
            }
            val filter = android.content.IntentFilter(
                android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= 33)
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else
                registerReceiver(receiver, filter)
            toast("بيتنزّل… شاشة التثبيت هتفتح لوحدها لما يخلص")
        } catch (e: Exception) {
            // Silently falling back to a browser hid a real reason: some
            // devices have no DownloadManager at all. Say which it is.
            val why = e.message ?: e.javaClass.simpleName
            android.util.Log.w("PeacockUpdate", "in-app download failed: $why")
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                toast("التنزيل من التطبيق مش متاح هنا ($why). فتحت الرابط في المتصفح.")
            } catch (_: Exception) {
                toast("مش قادر أفتح رابط التحديث")
            }
        }
    }

    // ---------- updates: same GitHub Releases path ----------

    /** Periodic re-check while the app stays installed/open: at most
     *  once every 6 hours, on top of the check at launch. */
    private fun maybeCheckUpdate() {
        val last = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        if (System.currentTimeMillis() - last >= UPDATE_CHECK_INTERVAL_MS)
            checkUpdate(silent = true)
    }

    private fun checkUpdate(silent: Boolean) {
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK,
            System.currentTimeMillis()).apply()
        io.execute {
            try {
                val body = httpGet(
                    "https://api.github.com/repos/otc5552/Peacock-Mythos-App/releases?per_page=10",
                    10_000)
                val releases = JSONArray(body)
                var bestTag: String? = null
                var bestCode = -1
                var bestUrl: String? = null
                for (i in 0 until releases.length()) {
                    val rel = releases.getJSONObject(i)
                    if (rel.optBoolean("draft") ||
                        rel.optBoolean("prerelease")) continue
                    val tag = rel.optString("tag_name")
                    val code = versionCodeOf(tag) ?: continue
                    if (code <= bestCode) continue
                    val assets = rel.optJSONArray("assets") ?: continue
                    for (j in 0 until assets.length()) {
                        val asset = assets.getJSONObject(j)
                        if (asset.optString("name") == "app-debug.apk") {
                            bestTag = tag; bestCode = code
                            bestUrl = asset.optString("browser_download_url")
                        }
                    }
                }
                val current = packageManager.getPackageInfo(packageName, 0)
                    .longVersionCode.toInt()
                val skipped = prefs.getString(KEY_SKIPPED_UPDATE, "") ?: ""
                val snoozedUntil = prefs.getLong(KEY_UPDATE_SNOOZED_UNTIL, 0L)
                val snoozed = bestTag == skipped &&
                    System.currentTimeMillis() < snoozedUntil
                if (bestTag != null && bestCode > current && bestUrl != null
                    && (!silent || !snoozed)) {
                    val url = bestUrl
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        AlertDialog.Builder(this)
                            .setTitle("في تحديث جديد")
                            .setMessage("إصدار $bestTag جاهز. هينزل في التنزيلات، وأول ما يخلص هيفتحلك شاشة التثبيت — توافق عليها زي أي تحديث، وبيتثبت فوق النسخة الحالية من غير حذف.")
                            .setPositiveButton("تحديث دلوقتي") { _, _ -> downloadUpdate(url) }
                            .setNegativeButton("بعدين") { _, _ ->
                                // "بعدين" snoozes this version for a day:
                                // no nagging on every resume, but the
                                // update is offered again tomorrow instead
                                // of being hidden forever.
                                prefs.edit()
                                    .putString(KEY_SKIPPED_UPDATE, bestTag)
                                    .putLong(KEY_UPDATE_SNOOZED_UNTIL,
                                        System.currentTimeMillis() +
                                            UPDATE_SNOOZE_MS)
                                    .apply()
                            }
                            .show()
                    }
                } else if (!silent) {
                    runOnUiThread { toast("انت على أحدث إصدار") }
                }
            } catch (_: Exception) {
                if (!silent) runOnUiThread { toast("مش قادر أفحص التحديثات دلوقتي") }
            }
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
                    agentState = "يفكر…"
                }
                if (obj.has("steps") || obj.has("approval") ||
                    obj.optBoolean("done") || obj.has("reply")) {
                    finalObj = obj
                    if (obj.optJSONArray("steps")?.length()?.let { it > 0 } == true)
                        agentState = "بينفّذ…"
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


    /** Live golden peacock typing on a laptop; speed follows real state.
     *  Drawn/animated in the UI (not a video). Pauses when not shown. */
    inner class PeacockStageView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bmp = try {
            val raw = Base64.decode(PEACOCK_IMG_B64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        } catch (_: Exception) { null }
        private var startNs = System.nanoTime()
        private var phase = 0.0
        private var lastNs = System.nanoTime()

        private fun state(): Int {
            val t = if (::statusView.isInitialized)
                statusView.text?.toString().orEmpty() else ""
            return when {
                t.contains("غير متصل") || t.contains("مش متصل") -> 0
                t.contains("التفكير") || t.contains("يفكر") -> 2
                t.contains("العمل") || t.contains("بينفّذ") -> 3
                else -> 1
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow(); lastNs = System.nanoTime()
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.nanoTime()
            val dt = ((now - lastNs) / 1e9).coerceIn(0.0, 0.05)
            lastNs = now
            val st = state()
            val speed = when (st) { 0 -> 0.15; 2 -> 1.6; 3 -> 5.2; else -> 0.8 }
            phase += dt * speed
            val w = width.toFloat(); val h = height.toFloat()
            val u = h / 148f
            // soft golden glow
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(if (st == 0) 14 else 34, 212, 175, 55)
            canvas.drawOval(RectF(w*0.08f, h*0.10f, w*0.92f, h*0.96f), paint)
            // desk
            paint.color = Color.rgb(58, 44, 18)
            canvas.drawRoundRect(RectF(w*0.10f, h*0.88f, w*0.94f, h*0.93f),
                6*u, 6*u, paint)
            // laptop screen (right side)
            val sx = w*0.55f; val sy = h*0.30f
            val sw = w*0.36f; val sh = h*0.44f
            paint.color = Color.rgb(18, 18, 22)
            canvas.drawRoundRect(RectF(sx, sy, sx+sw, sy+sh), 8*u, 8*u, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 2.2f*u
            paint.color = if (st == 0) Color.rgb(90, 90, 90) else GOLD
            canvas.drawRoundRect(RectF(sx, sy, sx+sw, sy+sh), 8*u, 8*u, paint)
            paint.style = Paint.Style.FILL
            // code lines on screen
            for (i in 0 until 5) {
                val frac = when (st) {
                    0 -> 0.25f
                    3 -> ((phase*0.9 + i*0.37) % 1.0).toFloat()*0.75f + 0.15f
                    2 -> 0.35f + 0.2f*kotlin.math.sin(phase + i).toFloat()
                    else -> 0.55f
                }
                paint.color = when {
                    st == 0 -> Color.rgb(80, 80, 80)
                    i % 2 == 0 -> Color.rgb(212, 175, 55)
                    else -> Color.rgb(120, 200, 190)
                }
                val ly = sy + sh*(0.16f + i*0.17f)
                canvas.drawRoundRect(
                    RectF(sx+sw*0.10f, ly, sx+sw*(0.10f+0.8f*frac), ly+4.5f*u),
                    2*u, 2*u, paint)
            }
            // keyboard base
            paint.color = Color.rgb(30, 30, 36)
            val kb = android.graphics.Path().apply {
                moveTo(sx-sw*0.06f, sy+sh+3*u); lineTo(sx+sw*1.06f, sy+sh+3*u)
                lineTo(sx+sw*1.14f, h*0.89f); lineTo(sx-sw*0.14f, h*0.89f); close()
            }
            canvas.drawPath(kb, paint)
            for (r in 0 until 2) for (c in 0 until 7) {
                val flash = st == 3 &&
                    ((phase*3).toInt() + r*7 + c) % 7 == 0
                paint.color = if (flash) GOLD else Color.rgb(70, 64, 44)
                val kx = sx + sw*(0.02f + c*0.135f)
                val ky = sy + sh + (7 + r*8)*u
                canvas.drawRoundRect(RectF(kx, ky, kx+sw*0.10f, ky+4.5f*u),
                    1.5f*u, 1.5f*u, paint)
            }
            // peacock (user's golden peacock image), bobbing/tilting
            val bob = when (st) {
                0 -> 0f
                3 -> kotlin.math.sin(phase*2.2).toFloat()*2.2f*u
                2 -> kotlin.math.sin(phase).toFloat()*1.4f*u
                else -> kotlin.math.sin(phase).toFloat()*1.0f*u
            }
            val tilt = when (st) {
                0 -> 0f
                2 -> kotlin.math.sin(phase*0.7).toFloat()*2.5f
                3 -> kotlin.math.sin(phase*2.2).toFloat()*1.6f
                else -> kotlin.math.sin(phase*0.6).toFloat()*1.0f
            }
            bmp?.let { b ->
                val pw = w*0.46f; val ph = h*0.94f
                val px = w*0.10f; val py = h*0.02f + bob
                val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                if (st == 0) {
                    val m = ColorMatrix(); m.setSaturation(0.15f)
                    p.colorFilter = ColorMatrixColorFilter(m); p.alpha = 150
                }
                canvas.save()
                canvas.rotate(tilt, px+pw/2, py+ph*0.75f)
                canvas.drawBitmap(b, Rect(0, 0, b.width, b.height),
                    RectF(px, py, px+pw, py+ph), p)
                canvas.restore()
            }
            // typing wings reaching to the keyboard
            if (st != 0) {
                val tapA = kotlin.math.abs(kotlin.math.sin(phase*2.2)).toFloat()
                val tapB = kotlin.math.abs(kotlin.math.cos(phase*2.2)).toFloat()
                val amp = if (st == 3) 7f*u else if (st == 2) 2.5f*u else 1.5f*u
                paint.color = Color.rgb(196, 148, 38)
                canvas.save()
                canvas.rotate(-18f, w*0.47f, h*0.72f)
                canvas.drawOval(RectF(w*0.40f, h*0.68f - tapA*amp,
                    w*0.60f, h*0.76f - tapA*amp), paint)
                canvas.restore()
                paint.color = Color.rgb(164, 118, 28)
                canvas.save()
                canvas.rotate(-10f, w*0.49f, h*0.78f)
                canvas.drawOval(RectF(w*0.42f, h*0.75f - tapB*amp,
                    w*0.63f, h*0.83f - tapB*amp), paint)
                canvas.restore()
            }
            // thought bubbles while thinking
            if (st == 2) {
                paint.color = Color.argb(200, 230, 210, 140)
                for (i in 0 until 3) {
                    val r = (3f + i*2.2f)*u
                    val yy = h*0.20f - i*h*0.075f +
                        kotlin.math.sin(phase*1.4 + i).toFloat()*2f*u
                    canvas.drawCircle(w*(0.40f + i*0.045f), yy, r, paint)
                }
            }
            if (isShown) postInvalidateOnAnimation()
        }
    }

    companion object {
        private const val KEY_SERVER = "server"
        private const val KEY_HISTORY = "history"
        private const val KEY_SKIPPED_UPDATE = "update_skipped_tag"
        private const val KEY_LAST_UPDATE_CHECK = "update_last_check"
        private const val KEY_UPDATE_SNOOZED_UNTIL = "update_snoozed_until"
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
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
        private const val CHANNEL_EVENTS = "peacock_events"
        private val BLACK = Color.rgb(5, 5, 5)
        private val DARK = Color.rgb(38, 38, 38)
        private val MUSTARD = Color.rgb(176, 132, 10)
        private val GOLD = Color.rgb(212, 160, 32)
        // User-supplied golden peacock (transparent PNG, base64).
        private const val PEACOCK_IMG_B64 =
                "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" +
                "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" +
                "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" +
                "Rben02grcnkbM9wc7cxfexPsdEmOQyAWex0RQqhiYfpUOj9CpBRSgh8ofD8ijEJkFJEy4cAuk6khj7TukbJNMimbqalJxsZG8BvXaGzNfotSyopHArHY61BucOolkZ0MwEBJRRQqfC/EEAYCRRSFZCzFgYkkI0VwTEgmHKpbNcIwIOm08VsX39CrXnn312JFXxwCsdjXmTmy93J+cPd8MpFGsfOoMAogCiJUGOH2eiihY4o2WaeJZbg4dhJdSxB4EaXBDH3Oiik3b/zA7Kyy4xCIxV5/asnS7meKpQkiqZCBwg3A9yRECiUjwqiHUC1mpg2K2RZR0MO0MuhalkyqhKHV0HtX7hu1T/0fcQjEYq/DukC2b+JZpzClUBpSQhAKeq7C7YUITRH6PSxdoEV1BrJN8qkajqWhpIUfgpFMYFvXNS28/s/Wbl27Mw6BWOx1Jjt5/Dk7O7ltWAlcKQlD8ENwPYVQAiklQahQMsTRm0yOeAz375xWXN+o7UwfqGLJC8W0Pv8bq7duTcQhEIu9ntjZuVxx5GoiWSSSgBCESuIHgk47REXg+gphpkhlMyTSPqhF0oketAOaa2VUYBGEa2SSN49nzPLPKKX0OARisdfPlCBKjR97Ol2YQQ8FUaSQCpSh0/MFUaTjewFBN4BwZzVhMhGQH7AojGSJvB697S3CTp2gfgnb2PjA5tL1t8UhEIu9juT3nfyjzNiRimUlUVKipEBGgjAQtFo+ujDxui6deguv3SIM2phOQKJkkxoaJNINZK9D1NjACm9aCWPjn5cXysNxCMRirxdW8Up2cPeZZDoHKGQEgQ8y1Gk3A3rdgMiX6IAMduoBbmMJ6W+RzGexi2NEpPHbHmHjMtnE+nHTWf+F559XiTgEYrHX/nwAIYQq9I98qTA0DqFCSkEQ7kwLolBDEya+H+G6AYHno6kIK3Tx62tEXgvdSpMu7UFPjNBr1Ynq50ibG9+yb/rKv1XqtRMEcQjEYv8jamehnz2w+8nUwB7P1gAlUEAYhEgJ3V6I6yt6rsLrhfQ6Ln7PQ3othFdDeS0QGsm+UYzEMN3GBqr9Mhk19wP15bMfikMgFnsdSJaOr1nZ/rJhGUQyIgwkQaAII4Hnaniuhu+DCkGGkl63jaYCgs42eFVk0EQKhZUaQhcJZG8VQ91AROV/urF060gcArHYaz4FqGCP3bKTxZ3GImpnL0EQhPhhhFQGSul4vRAh2Nl5GPngtjHCHkIFyMBHMwx0O0nQDQi6G+QK1amUsfVfVldX++IQiMVe06UB4RZ33f4nybE7MSKQgYaKBH4EQRQRhBGur9HqGvQ6YOoaUSgJ3R7KbyGCDkJ5oAnMRD9Ooo+g0yTcOk3aLp90ovqPfKPPBY5DIBb7X+g79tAn+6fvvGmZ6a80GVMEkSCMwA8knieRoYbXlrTqHoErEVGIdJuo7jbK7yCjgAgTYacxdYfQbSDda6SStR+qrN14TxwCsdhrejSgrScKuz6eKI4CkkgJIimIpE4QQRSBkmAaFoGrU692cdtdok6bsLWNbNdQXhMlPYRhYVgpDCOB35rDFlfSKbP8ryvLy2NxCMRir1mK1Oi+TyX6Jj1NM5CRjpICJQVhoAgiaLYD6i0fCUQSfF/R63YhCog6FaLuNiroEoUBwnDQrQK6ZhHVr+MYqzOa2P4/lVJaHAKx2GtUYd/dF3LTJ+ctK4lU0c6jwigkVAovCAgl+AE0GgHdlsLvKQIvwHWbqKiB8luYykf26kReB6kZCCuDEAZ0b5J1Kh+prc9/OA6BWOy1qzU0c/uTyb5dCCmRUYRUAqUEYQhS6QSRjpQGvqvoNH3clkfQaaLCLkRtlFdD+C2IAoSmgZYgEiZhUEfX5syEWf2ZWnn19jgEYrHXZF1AqOTQgb9IDO4JNH3nzlFCI5IakdTpdANabUmrE2KnEhiWSegrgq6H324jvRb4LaJOHbwO0vfQMBBCR0Y+YfsGjr00YWvb/65SqWTjEIjFXoOckf2vZAam5hLJNJquI6UkjBRBpAgijSASRBJcz6frhQSRQEkNyzDw3SbK7xC5XaTXBK8DUu5MBzBQfg86syTM6sNOuPVDcQjEYq/N0UB1aNfxL+ZKo0gZESlJBEg0hKajdA0pxM6egt5OcTCMABUh3TZ+u0rYayMjHxn2iCIfKUyEZqGh43fLqPAaprX941vL1x6JQyAWew3KTO77nFHaHelCQ9M0lFJIJUGHCEUoBd1esNOFqBchA0Gn2sKMFHroo4IeKvRQoYcMXISSaMJECgPd0Ik6q1jmRjZld3/u1q1qLg6BWOw1Jjlx59PJ0SNXrEQKobETAjKi54d0XUWnK+l5Csu20HQNXWiEfoTv+wR+F015KL+JFnbQwg4ichECEAYaJkIpZGcB26md7E+v/cM4BGKx196UoFEYO/KUkx1EIUBqCGWAMiHc2WLs+qBbFsmEjZIBuqahQkW9WiWMeqgoQIQuWtRFhD1QAqElkBKUCpH+Nlp0A8ds/Nj2xvw9cQjEYq8xqb6pM0ZqCACFQEkdpI5QAg2NKNRoNLoEoSAMdLzAR8mQTqtJ0OuiQo/Ib/+3qYGQEiF0lNjZQyBkRNhdx7TKRUOr/uzqqkrGIRCLvYak+wYvGNlRTxegNIXSJEHgE0kJmgCpkCH4rqLeCPF8RbvVRRcQuh1U0EH5HQg7CNlDRR5CSYRmoImdMFFRl8hdIGmVH8roVz8Yh0As9lqqCwzvXij0j88lnATC0FACdF0CERBgmEAk8fwQ141AJfF6ELohKvLxug2k30X6PVTo7hQKldqZXqBQUkAkUWETQ6toptH+6a2tlX1xCMRirx3V9ODYs+n8GFJKhCZA1xG6QNM00HbWCwRugFQazYZPEIDbCwiDABn6BEGX0G2j3BZEPZT0d0YEmoEwNDQh0EIf6a3iJLcmEqL9PbxKJxzHIRCLfZWEEKp/bN+Lib49oBS6DkoAmobStJ2jy5RAIjBME6kkmiawLJMojFAqQoY+SB/pdyHqQNRDUyEoidA1hKahZIAMmhDOYdm1jzTKq/fEIRCLvUboI0dfMAvjddO2kbrYKeppAiXYWTBk6JiWhhIhlmUACssy0A0NiHa++YMeIuiB10ZEbQg9ZOix85gABBFaFCB7ZUxzrWTo1Z/e2lKZOARisdeATGl4MZUbuOUkM0SaBgIUCiUUConSJMLUcFImnu/i+QFSSgxDJ4oilAyRobtTF/A7EPZAhqgo3KkPKHZGBUKgQonsrmFolYft6NoH4xCIxV4bXN0u3nCcLEQ7N6th6KAUQkAooRdEeF6IYZqgNKJIIpUiDCUqkqgoAkJCr4vyXZABKgpQKoKdDCCIQqQKkEELyy7byOZ3qHnlxCEQi33j6wLSdDKrRiqHVKAbOmjazmNCoeH5Es9TtDshmmagaQIZKZRUaEIn9AOkDIkiDyL/v48GQhcR+Ts1A0Db6XGOCtpE7gq23bijad98XxwCsdhrgJ0rrEgriaFrO+v+lSRC4UcBCkUkFZGCMFREkdpZECRBhjv9yGTkEUkfGXkor4cM2mjKhygA1M4fKdGkhKhF4K5jWRuGblT/r63FxZE4BGKxb7BkKrXpOFmlWyaGrqMhEEph6AaavlMnEAg8P9wJAxXiBwFKgUQgZYQMFUKCCj3wOoSdOvht9MgH30PJHjLqoEkXLagT9uZI2I3dutH49jgEYrFvMCuTCJO2g6YLdMNACIGuCQQKZIRp6mg6SCS6qRMphabrO+cVoKHpGho6MlI7IwO3iwjaRG4T6XcRMkCTEUq6hGEXLewSdZfR1BwJs/NOpb42y4njEIjF/rakphumLhCKSIZohkAzddAUpqVhGArDFGg6KHYe+2maDppOFEmiQKIJDRSoMEREAVoUoMkAJV1QPpoMETJCEwoZSUTQQfUWMFXjSHXt5gNxCMRi30BBFFiObWGaBrqpY5ommq5hGBqGKRCawjQFlq0hoxBN3znLEKEhEEi5c3SZQKDCAC2K" +
                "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" +
                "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" +
                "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" +
                "Yag+/I5gaGCMUrGfa9eu0up1GBsZ4q2PP8bwYD/tdp10OkUylaHZbHP69EX++A/+hMGBHO99/1vZv2cv21tbzM/dZGCgyMhgiSvXbzF7c5mN1S3WVtbo6yvQ8zxqlQaWHvHd3/MhVje3+dOPfppO28WwdWzbIvB8NAWpjEM2nyafdZgaG2NhbpWllRWKpQJ33HmYY0cPsLm+iGUEDA8OUeofxAtCWu0O7WaXC+evceP6DaYmhzh4eA/7Z2aYvXKeudmbuL5GpVbl0bfcz6G7jxFqXdz1izh6C8/rIUwTw05DGKKEjkzmsbM53NUr6MVp7PHH8Tv7/p09ftePxYXB2NfV+vzZXStzZ389aKyNCSGpVSp0uh3mopAvt1v0uj6m42CYSSZ3TfO2dzzC5HgWiyamvoElTBqtGq2FDkqaFIuDVLcUt588Rl+hRH17mwMH91CpNum02/zlpz6FlBG+6zE1Ncm+fdNM75rg6KEpzu7fxdmzl/nVX/ldJsfGuePYEWq1MrXtKrYuOXJ4DyfvOo7bC1iYX6S/v0iz0eHsmavcunGT5198ng988L309+f51Kc+Szqbp39wACklpq6TsDXuuucE6aSNFoZ0eh1On75Es9VhbW2JTFJQzOcYGOhDoFi4OUet1uL69TkWV7bIJZMcnJnk7ntvo1DM0m3VsE3B+Pgoju1QGDzG+N5hCBtIt8rm/A2SKUkyXyCTHUQkSvjNGjKoooI6kbfTLyHqdLAjDymjv3Hb8XgkEPuaFQK3brz8x7cuP//O7c0lhkemCXo9XLdNqVhgaXGJ9fUy/cNDzBzYTzrl4IfbVDZm0VVIJqfIJXsIoZi91eTFs8u0eg5rqz2EdKhVtpkY6+fxR9+A73X58pe+BMD4xBQvvnia0A1xEhq7xgb5tg9/gGwhxysvn+fll0+ztLROu+PS6/XYu2uc247tZtf0CLtn9pBKZ/F6HZrNbfoG+kg4NoHnU9mqcu3KFQqlAn2DAwhhMjQ8gmHqmIZJ6PVYXy/zhc9+kYnRAe598AS2k0HTbZZXVnjmqec59dIFTNMk6Zi4bo/QC7AMA10XHD8wyYMPHsUwFY2ay7nz5zh6ZD+jk8Mo6eOHddI5k8Dr0Kqsokct0qU0KpnHHtiDDAVhp47yVzCMiMAaRzcL+G6LzPCduOqOX0xM3P+P45FA7OsVAGJl9vQ/vXH+2XdcOvsKlco2vSdeYmN9g0iGPPrIfeydGmHyxH4S2TS61iTqrpJxmjgln0AlCKMezWqPerPO5ctrLCxWiFQRpMPM3j3IqQkGSxmy6TSjM6PM7B7mySeeZffu3Rzau5cL569QKuUgDLhx7SYDwwM88sh9HDmyj2a9TaPV4uzZCzz1pRdZXF4nk0syMFAgk04xNjxMELjYCTh0cC+WoVOvbJNJZNi77wC6ruN5Pp1GHbfXY2FhiblbK7zw0iU2N8ucuH0G2zEp9vWxvLLJ8y+c4eb8OoaRIJUQ9A8NMN03TWVzjUzSYtfECPmsxWZ5C00I5udWqG31uHJ+lqDrI1WbbEGgG1nsVAbbTuEkJHrCIUSA5xOFFppw6LYahMpHG96HUdyDXl+GbhdhU4tHArGvm8VbF9585st/8ReLV087KyubnDl9kbHhUUZHS2wsb5BNKh5/y0mO3rYPxwmxdReh+YTdJu3GNvVOC88PSSVSbDV8nn5pmUxpjOHhGTRVpNf2yOWSLM3N0uu2eOjB+5nYNUnH9bh48Ty5RJLPfOZJOh2fyYlxWo0a83O3uOOO2zhweD8ICMM2d9xxhC8/fZrnn3uFRq1Lq91GaBr1ehNTdzB0SSZl4dhgmzrJRJri0BCWbeK2O3Q6HXquz9raFjIIOHh4D9PT41S2KqytbdBsd6k3WkztGmdyepJDxw4yNlykr5jDsUxuXb/GtYvnueeuExiGw59/4rPM3Vpm/75J7j6xn+bWNp7fJerUmDmwi9L+SQzHRkRdPHcJU+/iuRHC6EPT8yi/gVe/ROQrskffgVU6iCrPoqksncxDP5Hedf+/iUMg9uqPAur16Se/+NFPbs6dORx2W5i6zezsPKsbZQZLeYaKGsMDkoceO0km61BenKVR3cL1I6TboJBWGEmDYnEAXbe4uVxjq52h2jTYrOjM7L0DFUVkUkky6QQXL57nxZdOMTO9h7vuuYORoRKOLqg223z+i8+ysbzK1OQ4m5UKlcoWq0tr+FLjwN5dfOTD72JofIBer0el0mB2dpbx8XHOnLtIu+PSaXUQKuLIoX3ksmk+/bmnOHvxJpFUWDqkHIN0Mkkuk+HokWkef+wN9A/k8fyAJ594gT/9008zvWec7/meb2dyzzR+ELC8sMjl8xeZvzVLMZvg8KEZRkZHePaZ8zz99Cs4iRSmHnBg3wQzU1OYhobXqXDg2DR2wabT2SY3ug/NMHG3T6HcMk5qmNBVBEqiRxXcriJ3+C2I5ABydZYoLCiv9Mh7s1N3/XkcArFXeRpQLy5duvwHc2efe/zCudPMXr3MzK4JUimT9Y0VyitL3HvnAI+86RCFgSzzN28xe+kGjYZPMp3m4N4SQyWNRMLC9Ty6rRa1RkgnGuTygmCzniOTH2BxaYHA99m7d5qHH7yXz33hSb70xJcxBBw+sI/H3nQ/J04eRzMsyhsVfvO//jb3PnA/M7snuX5jjr/6zJe4dvk648MD3HHiMIcOTDM6OkwkI4LQY2BwAE0TdDotej0PGURoIkQpxRNPnaLnRtiG5OCeMYYH+tgqbxKisbpSJgoD8gWHUqmI64Xs3b8Hz/dZWCxz7sJlbl6fx+t0GRxI8/ib72Xf3j3U2z5PPfksa8tlCn15JqZGaNa7zF67CTJk9/5BPvjBx+i2yljJHKmJwwjLpLv+LKa7StQLqLVcBg7cR7exgvQhO30SVIiobOMbM9VW30MP9I3svRKHQOzVrAPoK1de+Y9P/MVHf+jM81+i1qgj0FheWOHQTB9vfGgfu0ZNxoZtNEeRyOS4duEayUSedNqmbyCDitr4nQq2Luh1A6rlbSoVn/mNBJ3kYa4tNAn8iETSZnFhkV6nxf133c7jjz7M2XMXee75V7h69QajQ328+cG72TU1Ts/3+eSnn6DV6vIPPvQO3vTYwywurvLlp17gYx/7FCiBYxnYlo1uWPiBx779EwyUsui6QaXcYGlhiVIhxXd85D2MTQ4iAb/rc+vKFSKvh2lrnL80z+yNVZrNLtlUkoceuouRsQHKmxucPXeVlZUylmNTLOU5fnQv07uGyGSSXL08x8uvXGByuEQum6fR7XDynhOYlsWli7O0Oz0OHJoEr8beo/uxCn1IM4kydDR/HVl+idbKTaLMNH3H307U3iJsNzFTSSK3iuXadDMPXKscePe9k0L8jeoC8Vbi2N/K933be7/v7ItP/F/d+rqmIkW5ss34UB+7RxIc3G1z7z1DpJMRc/O3GB6fxnKKlAZHSSbAokIiIdF0HycpkCpkcW6N61e3uL7QIbJ3ceC2N3Dn7Xdw/Ohe7jp5Asfc6eE/P7/CrtFB3vH2t3Lw0F6EiFhZ3eDSpatcuzLL/n17WV7eYHFxk/mVRWxdMjkxwuHDM0xODDAyWOSRh+/Dckw2tzbJ5AtcuXKLyxfnuHlzmZWVCr2Oz/Z2i/m5ZWxLo1bepFKpsTi/zMbaGqPDwxw5fIBDR/ZhJyyEJlhZXqZeq5LQYHrXCLfdvo977j7KXXcdoa+YZXNziy8++RLPvXCRwAvYu3uMO04eZWlpjWe+/BKuH3D7ydvYPT3J+YuXOXPuKicfeiOu18WtVTBTWTTDpL5+AUvvkezbi16cgshAtqp0Gmto0sfUivQS+54dKO3+nX/xL/4FcQjEXhVea/vQ9VNf+q+nnvlMdmV1Fbe5yUQJZsYVjz88wInjeTa3NphfqrL74DGShWFCdIShIYMO5fnLJBwwbAW6i+4oHAHdnsFK1WK1nqTaVGysLiMiRbVS49C+GWzb5sXTp5lfXGO7UmF6aoT7" +
                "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" +
                "ThBGWAlVOcNVIEQB5Sbp1tfQwy0Cv81M+jhyAbX6Qy/UH/6xdwnx72czfqQJHOHf4oF/gxDE5PbLP5Osf+lvBfnXoiIYIYMQRzbR2QGj/V0c30W5LlIb0tJQVgYhHZLMUtqCWuBRq/nEkylR4FBay2hzhqkqknFGrRZR5QWjcYZbWyNqL/P002dYWOzy2S89x4svvc4v/Yvf5Cd/7Hs5deIYD91zP/Woxhc//zm21zf48AeeYTwe8+blW/zWp79Mq13j+p0NnnvxEp/64iukSc7i8hzve9/TpGPD1cvXqdXqvPuJ+3jisYt89cU3ee6lNyg1REHAdGeDpbkG0zRDOQ7H1xY5f+YYnXaDV1+9xDTO2dkbsH53i0//9tdI45hTp1aZTg7wPIeLFy/SatUpsoIXXrzEZJJy/4Nn6HW77G7coOEm1AOL75W4ngNOiBf0yEtLaVMMEiMlZTbDVAWO8CiyGViNcS2VMWiboZSPsAZZzDDTIb5bw3p1ZF7g1E9jm6u/+HshgKNM4Aj/FvZf/MSfU9OX/xrFujutN9iZWRa8lK6ziR3fYOfOXXzPx/MCrBEM4xwtAxLZ4fVJnfVMsNAwPLGqWBIj5loKyoKD3T4Liy3yLMd3HCajGS++esAL19t0Tj3B2fOrNIMaGo+/+/f+V+5ubrO2NM9kOCCI6oRhjc31dU6fWODHfuSDRKHiNz/2LL/1yRd55j0P8JM/9n187gvP8corl9nrTxlNEhxpuXD2GPUoYDAc8MTbH+HM6eOcOX0CIwJub27xq7/6Me5cu8ozT9zD0089SrfbYm6+x/7ggN2dHU4eX6HIKoR0GQ1HxHHCjVsbfPGrr1GkGZ1WnXa3TbPRIplOGQ72GSclC8sdFjsRyy3Bu584Sy0ySFVhXYUbLeDWj2OcLjkuynFwXIfZLMZzHKQwhy5DoQ9K4fkRUnLYf0CFPniefOsl6vVjpI5DVVqC5Q8fqJM/+o5gYeHq7+W5HwmDRwAh6b/5mT+X7b/wV7ED72W9xv/81ZR4knJPd0zd7uKY+LBslVUM+zO2hzmqsUzRPM9Xxif5rY1Vntud40a1yrC0nO4IFuoWRxpcNyCNx1DA3s6Y8dRyEHe4vuPw5RevcOvGOvUo4uK5M6ysLHD9+jXOnjjOM08/QV7lbO/vM0kLhnHGG69dIkRzYrWD5/uEUcDxY3M8ev9ZHn/sXh596AyBJ4mTnFt3tsiLHIPLF776Ki+/fp1Lb1zjS19+nk984rfReczDD5xjYb5LMhkRhh5Xbmzwy7/+Rb7ytUvUPJeD/QMcJWjWfQLHYouEeuSTFhVJmmGMYjCYsLLS5H3PPMDSXJ1eN+LkcocnHziFS4bjS/zQQ8oAN5zDOA2MlBijkbbCVBlYjZJgihxhSgQVUip8L8ToispkSBKy/mWIU1TYI7UZfusULDz9K+Gxh//Bv++swBEJHOHfIYDRa5/5C3rn+b8eu4nzawdz/J0vDvF9xfeem7Ckr9AKDI406KKkvxczzi1L5y4SLJ3kjbjDr99Z4col0HuaoQhZWPF4+3LOsbqlKGI8z+Ngr0+RWK5dnbIzgGDuIYLucbK8YLR9wOVLV9lc36Lba9Fpt7h1/RZL3Trf9d6neOJt9zA6OCAeJ6R5gdYlPoZuq86Lr1zjKy9doT8dE/kOJ1cWePSh+zl5Yg3f1dxz8hhVPiMMHKLAYzSccHdzmwcuHOcnP/JBzp49wbPPvshLr7zBYDTi8tV1Dg4SFno9VheX+OILV3j+5RvcublFNh2y2G1w4fRx1o6vMounPHDuJMcXGqwu1jh3aoFTaz3OnlyiEfjcvHKDIJLMLzaoLDjhHEY1MSrCCoGpKpQFUyYU6RQlJGU6xXFdtM5xlUIApU5R5EgzIdu7jS0keCFlVUH3HbEz9+Sf8przm7/XEDjSBP4wv/9CcvDaZ/7Ps92X/kpc7slnxyFfvN3nybM+37My4FR1idBLQQRYHCqtqM3N0250oNFjv3JJrMsIn7zRwItyVuYzHlkoOdmqkKbEGovWBfG4ZLCbMEldXr0543zd4b6H7uf+By5y/dKbvPDiG9zZWsdvhtSikI2tXW7d3ebu+jZ/5PvezX/1x3+I5158k49/4lkmg5SyndMOHB46t8xnX7nBr3z0WZ577hLHl7qcOH6cyXCMpMS4KY88eIqHH30QY+G116/hRz7nTi6yv7vNq69fpxX5PPT+d7O40OHGxpRbN27w7sfPY4Xi5p1ddgcp7cjh+LG3U5Tw2qXrSLfBscUV2pHDymIbx5fM4ph6LcJqw43rt+kfjHjw8ROUukB6TXDrVMJFIg/P32qwEmsydDYCZYgnQ1qdOYxNQUOazlCORlQzVDmgjGOC2jyO6xIEa6jmvf8kWr7wgrVW/Ic2CR1pAkcgufvSD4zXv/SLs/HLwZ4juZto6kGNi+GEVnwJXY2ptzt4rosjFaN+TJyWGKmIVQ8aZ9iZaD6+0+B61iEwmrfNDfkj50Yc4zaizMiSlHSccOvaPldvzrg7UEzscfrTCuk4rC4v8sTjD7O/u0mz0aUR1Wm363z1a6/wsU8/S5pMuffsSS5cWOPU2eOUheWFr36FBy+sETqSqDnPl1+7wQuXNpgmGWmcIEzBykKb82eOU6/XqDdCmvWQne09dnYPeOZdT+HKgp2NdRbm5wgCnzCq85WXLvOpZ1/l1NoCP/497+TZr7zAbgyvvHmbMsupSckH33c/i4sST3n0uvPUQ0G76aCtpCo1uqzI8oSsMBw/sUazFpOVOWFjFet2sMpHSBdtLUZrlHSo9IgymVKLIkZJgi5LpJPSbi+A9BFmhqPH2Hidwd4eUec8VrbRvSfuLtz7Q8/I3todY7T6Nys8RyRwhH+f0qC/88qvfLrc/8Q7EpFhnICmk+FMduiv36IqhiwudekuLeL6DkbD1vo+g70p2ub4i/dA5x6UrRgXln5VUnNK7p0TzDkD4oM7hL7LaH9CMpqxvZNw6XbJ82/mXHj0/YDlxedfZlZYkApTahZ6C+ztbvHoo/fx0MUzhJ7HL/6rj7Ox38cVDnlesbK8QORK3veexwg9xXQ849ixJRKt+dwXX2Z3+4BZMuEnPvL9KAR//5/8CuM4wRiL53oIo6kFivMXTv9vxh9pWWKkx97uAXNtnx/40Hsokhmf+tSXCcKIMHR48J41Xn19g8Ek5z/7yBOcOztPmgp2tndZnqsjhUUKhTE5UV0RNFo4rkc2uY0KGnjRKlo00ICUEoPFGgsWtInBaFDeYT+ATcnzA8Kwju96VGWMLzOm+zepSonnHiOvPWb9U+/7E7173/33/2Nj4eg68Ic1C7jz7E/a6aUnrYyZr7epZjHbb7zB3TcvEYSSY8c6WCtR0iHPE6oZ6Fyzu9mn2w1RsyGluYoTdVh04WSU0266qGLM8PZdqnSG36tT5Cmu7+N5Fb5vkbLCc33e8fRjPP7wA0ySnFu3N/jcF5+l12tz6+46//LjX+Lmjdv8+Pd/F//ZR36ET37hWXa3NvC8kGmheeHyLfaTBCpDzY84tnKXlWMLPPPUw9RrHnFScO3KDdrNiD/xMx/mzSs32d4dMN/tUmYDep0uG/sTcmNIM9jtp4wn+7Qjl3c8/gC2ynn9yg3e9c4n2N++w2OPnOHcWsgDpwJ+9Teu8onPvMGrbza4fqeP1RXve/ocp491EVWBVCVzS2s4rkeRTikyTbPZxsgAhIPEYC0YU6KEQBtDVVmksChjEThIpcBIhM7JshGuJyjKmCydgVa4bgev9+BvdO955p9+I2LhSBj8Q4jZYOtEsvnCPzb9lzuyKunfXuflLz7L+tUbtNtNFlYb2HpI6swxnKRvbQv2KWYzZuMZlJIqTzHFkEhNccoRXj6lmu4y2txmur9PLTAoJVGeT5xrtFUM4pK7u4art4ZkpSHNcuLJiPvuOUvgK555x32cPrHK7Vvr3N464AsvvEYcj7n3zAquTXj68Xu57+JJNje3SZOYUhsm05TXL6/z" +
                "0mu3ePHlK6ANp0/N84//0UcZTBLuu3ice8+f5OK5Y1w4u8byQo9Xr93BkZI//pM/QKAEk+Eujz10nkfvPc7TTz7KL/3yx7lyq8/x1Tm+/3se4cRKhKwSPHdG4BnipMD3azzy+H184EPvJp1l7O/30Sajt9Ck2WlgjSWJh7iejxvNoVWIVg7KERhdYG2JMIai1FSlRgqFBHSVUKQjXKXReYIUJZ5riYf7zGYxykbo+Xfv1y5+z0/5jfb2N0QbOnol/vAh3rv+PcMbz/1GsvEm4/XXuXHp0+R5zNkLJ6jNNaj16lzTXZ6/lbBYbvAjT63R7fj0b95m+84W+3sZeQFu1CLXJWWq6USWE6sNBvtDTp7pETQECIV2faapYjopeeXyDje2umzsuKzv7BNPZ3Q7bZqNBnt7B6yttviZn/oB8rziE599noODIe3Ix6ZTHnvkfuZ6TRYWegxHY7Jcc3djm4PBiGlWsr07Znlpibt31nnfex5lPJjxha++xNJShw98x1PUawG37m7z2uvXeOXybRZ7Pb7n/Y9w6vQJhJJ02zXypOBTn/4Cg0nGaJrRawj+5E++G1ekSGOwesZwuI/TXKa3fALrRoTNRapcUiYDsukdfL9ESoHQlmSyT72zhAqWME4dqyTKMeTJCIkFI0iSAiEVjhIIUaKLIdLOcERBniTUGwHIgtHeFlmc4sw/Y+Yf+WN/oXXhA3/jGxUPR9eBP3wlATItHnIaa9Zp9UV2s49wNBfOn6G1UEe2GyReh1c2O3xhJ+WnL7So1xysjlEio9Pxkcqyt23ZWZ/ihgqdlrTnalR5yuJyg+Z8RG4K0llJ6NdptmokyQRlBU899jBu7SRfe/kVrl69Tl4YkiQm14YrNw/4+//go7zv/e/gh773vWzcuEFRKX79E1/g1z71IvW6x/JCi2Yr4vTpk6yeWObChWP4jsvzL72JqeBSnPAr/+pL/PRPfDdP8ACf+OxL7A0+i9UVe/sjpNB0ey0macbf/aefpNepcc+5FZ5+2718+pNfw/UcfvAHPkBRxNhySOAYjLVIR2NLRbuzSNhdoNICKUOyWYUVmqpKqKqEKPQQQlDqjLAWId0IY9Rhyi8leRpjTAkITGWpygzPjzCmQpCiixmebynTFFuVmMohjmOmoxjXW8VbeObjzfPf+f/4RobEEQn84RID1Xj39b8Qb136b8dbV4SdvorRd7jn/uPU6iFuFJCoDq/uu3zxzT2sLTm14OOIGTYrcJRibqlFq+ugxJSFhZCo4VDzXXyvosgrmp0WUvlYbcmznKgu8HyHoBbhuC6hI2i1BO9/+j4urHUPffe9kF/5zS/QH45p1kP+p//5l7j//jOIKufE8RVKo7mzc4AVDi9d3UAKaNTfoBF4XDy1xjROGYwmfOgDb+fRhy/wsc++zD/9F5/kv/iZ76fZbvFLv/xp2o0a3/ddT3Hr+g2efvohmp05PvO5ryCl5emnHmOhXQdHsb4z4JOf+QrzTYcnHl3E2hLH8RDGklcZblRHG421FVaVUKSUZcb4YINGVFGV6rDH35TIsIbBozIgXEmlc/LZFNcVICTxZIrrBIcJuTDoIkOh0UVONosJlUM8jDnY32M6kRx76rvi5Ufe9wtCiOIbGRdHmsAfogzgz37kgz83W3/95zavfM1TageqW/TCinojwApF5Xa4k9b4xOUJ+xPJPQuKB+fGrDQdsAaMxa8F+KGi1hB0lgJaXQ/HKfF9RRgG5EYjPQ8hfDY2CjSKqO4SRSG7+zNmM5f9nV1Go33W7+7x6iuXaLd9Lp47hSkKHrnnLNs7u7xwaZ2NvREnlxd5z5MPsLpQ4/z502zvHTBNSorSUpQFlS25vr7H9l6MNTnvfudjXLuzw42NAbasOH9ujTy1iCrjBz70FI89dh7P1Zw9fYInH3+QR9/2EDdvbPDrv/bbBEHI1sY+0+mA++5d5KH7VnAUKBRVmVKUFX7UItfgSBeLRuuCfDamLPo06h6OPFT4BRqlQjQ+FhchDHkywLElCCiykiIr8P0QsGAyTDEmVAWjwTZKgItie2+H4WTI4vkfZOHhH/nvasce/Wff6NA4IoE/JNjdfPO78ruv/e3N66+6W7ai162I9A6iTA+328iQvrPAZ+9qXliXEEtqFNy3UHF6oY41JVJYcBRC+biBj+O5WANKKhzlk6QlRCFes0WWFxS2xmc/t45FMN9tM8tDpL9Io9lmZXmJ1dUlhHprhl5XbG2uU/MqLt57igfvPUGk4IWXrhLWAu45v8rbHjlHt1tHolG25PGHz/LOx89zcnWOwXjErdu7nDy+xNpKj529A67f2OSlV64xneW0OzV8VzO/tMBgVPDPf/VzrO8O+OIXvsYLX3mR+8+sstarc/Zkhw+87x7e+fazOMKAFGBKJpMDlBchnBrCDUE6FFWJRTNLYqyZEXkeEkWeJ7iuCzKgtAIpLFk8xpoKpRSmqkiTlDAIEdJibY4uJ7jMKGcDiqIA4zEYZBwc7NCce4jOoz/20aWHvufP//zP/Vx1RAJH+A/GdOfGg+nNV/7x7tblxdemBarmccwdEK+/QRj4zLTFRPO8Mm7y6as1rl42bOxoOi3F+y9KjnUUeTzEdf91uGjyfIaSDkK6SJ2RTDPGpUc0v0JQr1GVKfOrXXb3Mj7xqTsMJz6TxKHZO87K8ZOYsgBbsbC8wNlTp5jr1llebLG01GZpqc3p43OcO73MoD/gU1+4zNZgyjRJWZzr8vC9p7jn4mm+8MXXybKKH/jud/HMk/fhuA5Xr93ie77rnbz3mYfpdDro0lKUCe986gF2Nvf4zd96juu3dtjrj0knfZ5520UeOr/E2lyAKzLWVhvce98JlAApBNJWJNMBQnrUm/NURgIe2lgqU2KNxloQFhwXwDCdTLD6sBRYaU1Z5JRFgef6GCDLUoRUWAHaFNhqhmNjlE4YDXZRjs9433Dn9hZhY4Xlx3/mze7D3/uTYdg4+P2IjyMS+DZHOhye3L/+7C8Pt69e/K2tiu244r2nPAaXPknoGizg1docOGv8xuWAr72mmCUBQavGd5wZ8f7zGYGeYLIEpRRIyJIxxmiCekhVFmSx4Ua+wJeH81xLIiqrWGlHOI5lcanOxtaIz3xxiys3R9z74MPMzc8xmUwRUiKUojIGygJblPhRHaQiCH10kVJMBniOw/WNA77y8h2++uIVtjf2eN97HufarW2+8PwV7m5usbgwR6/b5Tc/9VVeuXSLY8fmeOqJ8zzz1AM4VnLlyk3mF+ZxJJw53uWD732Yi6e63H/PKsdWO7TadVzPsrDUwfUk2lQIqymzGbM0pdVdQuNhkCAcyjLDmoqytLheRFkdWoA5jkOaVkymMUWaooSgqAxCSqRyqMqKSmuUUugqR1czhEnwyJgO99GFJclc1m/tYTQcf/rHZqtPft9/2Z4/99zvV4wckcC3OX72Rz/wlw9uXP7+F/spn7zb5wcf6eDd/gTF8Bb1dhPhhXjdRZ7bk/z2HY/BzKfdlXzH2SEfOb/F6UZMMjhAGUOlNVJabFXguz6mtMTjitfTNX5x9xSfSc7wWtLl1n7GqYZgIdK4YkqnHTKeJowncOPmNkmaEHgOVBlhEJDMSmZJTLMVUVHgRzWEgVtX3uTUcpdjnYjQMbS7TYqiZDpNWV7oMTfX5I3Lt9jcm/Dqm9eJJ1NWjq/x7PM3ee3169y9vYW2hpdfvc3HP3mVqOHygx98mkDNqDslZ0+uEfgeFotQhqiuCAMHbIUjwZQFeZZT6/TACTFGYBGURYExBQaBkAFWHo4DC6GwVhFFLYQAdI4rHYx1kK6H1hVFWaCkwlQFukwQNsGxKUUyYTqdYI3D7bsjhpOEk49/0B5/8kf/297pd/zj388YOSKBb2OM7tw5s3fr1V/Ymk2b//LOlA9cbHNx+izb155jbXUO6wU4UQOrQm7vJKxPUlYaM777xIA/cuw29zZT0vGQfJIc2l35DlJJpFVkacl4qpn4q/zq/jm+" +
                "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" +
                "R1ElY6a7u/iuwg8UQoLRGaawDPa2cQ7/I+SzjN3BiIODFOFGRHWP0w98rz751A//1bWHv+evCSnzP+jYOSKBb5/rQHd2+bf/b3uvfeY/z4YvCiLJdObw+S2fg+Q4DzRHdGsp3bqH62ocEVBqjYxc8lxxJWvzUnmSm0mdUnm09sbYcMKxZUU7cAh9l1rLww1CRsN9fOWQWId4WpHnUI98pMxptRqURYZwFNM0Jyn6h9mFOayvC+lhhIcuNWHDpd50ODhIKbIaYXSoTZRFhdGSKKxRJWOG++uEjgQcigpCx8UREt5qw3U9HwkUWU6ezwgj79DLTxuwFikkVVWiqwJPKapiRjIdo1wH6dSw2qJlxaFhd0VVxsySGV4Q4Qc+UkmQ8rA9WCmKOKa/foco8AhqNYRSaF1hi4zhYEBZ5DhSMUtydvcnHPRjlGNp9FY58+iHBucf/6E/373vO/7h4fDR790q/IgEjvD/I4DZ4Hj/5d/4u+Nrn/9gNrxBfbnO7m6XT1yr8+tbIatRyfuXFXNqj1YzoCqmWKFw61229lMuxTVezU9z6W7EaKBpnKtjopJGO2JuIafb9PG9iDg1FJUmjifoCtKZZDKtuPf+VawuaIY+0pc4Tg0tfJIsoea5bG/t0pyvU2s5WByk3wB8sOC4llbTJSkFRR5jq4xZmuAql9lgG11lCAmFOUy1sQ5GBWgr0bYiCH2EgKpMSeKYMApQSmCqEmEPrwFZdtjk67iSMosZ9LdwhcDzmgg0xggkFdiSLBtT5jN8v45yA4R0QTgYczjsVMzG7N+6SuhBWK+D61BahS4Lxgf7lEUOwmUQpxwMRkySCul5zK9d4NyTP3T57Nu+//8Qrt33qX8jg7N/0PFzRALf2l//MNu9/NPDK5//c8NLnz47GV1m/sRJpsk+z+8qfuPOPFux5Sce0Zzo9ukSkBU5ldEEc4vsp5KN1ONNfZKr1y3lboqHhUnBYr3k8fNNVnsljnAYjQu8qMHB3h5JkjIYlOjK49hai+XFOpsbWyzMd8Gv6DVrvPbyiNJ6CJsznWrKzCVLU/yaj1QglUeRpQjHJctStPEpKwHSJXAkjjKUWU5UDxDSQVcaXeY40pCnM7TnEdXrbzn2VhR5SqMeoKTE6hJsBdIeWnSVFs93McWEMu5DMsVttMFKpCkRFOgsZzYeYh1D1GyhvDpGelhCHFysFJSzIft3b6EcTdhuI5QDFqosZbB3QJ7nKNdlOsnY7w/Iygrhtjh+7nHOPfFHPnn2nT/xp0QYXv9mi6MjEvgWxW68u3Rw4+W/rfcv/1B8+0tiMrnDyslTJGbIpb7gYxuL7GQFP/aw4ntP7eCOp4wnMU4I9bkuU1lnONOYqMPWpMd+OsUTGgLJalTxnqUxjx6T+KU+NAuRLko5jAdTJkOJLhRzXcWFiyv0D6bMtUMcqan32jiuz9Vrtzh97gzJbIByQmZxQbmTsnp2GassTuCiTYrF4HgOuhAIIfHDAM9xmMRTwlqIcg93HghlidwaAgsVBIGPACpdks5SpLJYW1Hmh8M8ypGYSlMUFgdBmYwokn0cM0OUM2YTi1uUVJ4DVBRlilKKqN5GutFhD4B0sMKihYZ0xuDuHVxpqXeaSOUhhEOe5hzs71IVJVJ5DAZTdvsDKi3oLJzlxEPfPTn20Pv+2vG3ffB/FELE34yxdEQC34JI090zk4P+35D54AeS3Sukkx3ai11Kx7K3O+SNfovNHD78iM8feyRH3XmT9c0+i4ttWp2IwguYJA71qIuTzyjaEnnPCdzdmLUo5h0Ld/nQPSUeGZWusMpD+nWKyiK0wVOSsOFx/ESbIDSUxZSF1R7S1dR7CwwPJhgjaXe7XHlzh/lei2QSI5KU5VNLKD/ErTeRWjAbFyBKsId9+UoIBsM+bhDhuD6VMVhr8FwXazWVNvhhDYtFlyVFkaMcdbjMsyoQgERiqgpdaXylKLMJ+XQPZVJcF1ptn2mSU8xyqkLRarXwvDoiCBEqwgof+5bphxKWajZhsHEbVwhq7S7CDZHKpawsw8GAqixAOOwNJuwPE6TyWbv4dk6/7cNfOfvYd/030cr5z30zx9MRCXxrpf/i4ODGo6P97b+uxnvvzTZfoRjdJay3cEKX7cEdJlMos5TvOxPyfWdyyhtf49rNbVbW1mj1vMMSmArQsoZPwaoT88T0Fiu9LvOtlJPOJk+tzlgQBWl8OC6bUWOUewSeZX65RbedEQQRjXqD0hb0FiL80CNqR8jaHGqcsrjgoDxLGLn4jQajUR9lp8SDhM5qEyeqUcU5rfkuG9cvozOFFzTY3Nik1mzg+j72sNEfCZTVoTefF/hIIdBVSZYejv+6jsRYjcCiBIcEYA2OFJRxnzwd4rkaW1q0kTh+QNv3qQwoxwcZYPGxMgLhH/oCIBBSUsYJBxt38VyIem1kWEOpgCROGB4MqXRFWlhGkzFpZojaS6ze+57swhPf9w9OPvmDPyeEOPhmj6sjEvgWQjJY/y6TzH5BJQf3l3dfJNm9hJIejldnNLrLaFqRlZK3LUkW5zKGN15g5+Ydzp8/wVyvTpIOmO91GBaKqfQRTkKz7vJ+YobpAM9JWKolLDUUeVKRWZe7Y8NL2xmJE7DaNLzrxDLz7SGOdKA67C702zWEAhHWkLUOnreBEAbH9Vla7VFKh3E/R5Uz+nf6tFeWsC64QQDacOriWW6+tMmdm3fwGg3csIG18lDdrzQVFUJKfP+wCoA25GmG4yiU4xxO+qHBGorSAKAkFNMBZTpACY0tDUJYNAZdWjw/wPE80lzgeTWUU8MoFykVh30FgmQ4ZLKziet51DotlH/YLJTEQ/p7A8pcMatyRuMY4dRYO/cwyw8+s3Hy/vf/N93zT/4zsN8ScXVEAt8qGsDu7lKZxh8UVrjVaMeWs9tCG0WeumDXGeoh/TRgvlVnrVty5+ol7tza5OKFk5w4vcydW9dYXG3jhD5UHqk0ZFLRcxS9MKOpcjAxdVlhcsNEBbwxbPCJ/TZX5SJW1Jnb3CEIcj542iUUCWjBZBJjjMVvNgl6i5RGHnbjoXCCOk4RofOSJBc4mWTjzg7H778AocJxPEyVk2cJuwcHWFGj3WqjcBEmBHLyKsZxBJ7rII3FGH3o0ut5oASVqRC2OnzBqwKQOFKQj/fR+RjXtSglKHJ72CYsLUJ5FEZSlRLh1bAywAgHxGEDrbCW0d4u0/4u9XpArd1EeB5aWNLRkNFBn2RWMiwctDb49XmW73kvxx/+zl9cuvfdf7XRW37jWym2jkjgmxzj8UYPzVOFLk8Ix9TdZGdF53eEzlOKzAc3Zjq9i3Yd5uqKpaZmY3OHN3dLlk+f4/TpiP31W4SeIAwOvfOkmNG2GumH9JTAFRnT2T5CVbhOiN/s8ObQ5bemp3hDnGWUCBrtiNHiAi+MLvMMOT1PkyQJXqBIJzMWOh1Kq1CVxnUEXiABS71RQ1R7IELSYsb2+ojBdh9RszTqLq7VFOmUdJbRqi0gNAhtUQ4UWuN4Hq6ySGOpdEGWZbiBB/KwBwBTYsy/7vM3SFGSjgeIaorngdUWg0C5AiEFUgVUuBjho7wIqdy3uoAECovQJcO9beLpmDCK8Gp1hFOjLCvi8Zhhf8JBf0JlHdxuSM3tsPb4D2YnHvve/8vahaf+thCi+laLsSMS+ObWAOR0ejDvOGqsnCLP1te/Qw1ebMz6rzGdeNRrDXYOXsO6Kd32CkLnbG5v8/qBQ7R2P+dWYvLpVYp0TG9xjqoosNZQo+SYC+k0JXJzJv0DfCUPuwo7XYzX5oWpx019nv1LBjXN2K9NEE8vkAdNHGdCZSXxeILnuni+ROuC6SChOd9EokFLpsMBx042yUcFtXqD8WSEVIobb27ghxWrJxYQ5YiFXodjx+aY7leYvCSVfTQ5nhdghYstc9I8odI5fhAipcboEozFWE2lNZ4QmDJjFh/gkKMcMAawEmEs0nWw0iHXDsqtoVSEIxyMPZymF1pTphMGBztYLK12" +
                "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" +
                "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" +
                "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" +
                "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" +
                "PaBZI4OIvBIUjeTweAUCpAe+gnbbURQFi6WltAGtwW2Wm4wkciRpCE4iPMGmFqxma6SDsmhw2pJtlixziWs8dF2xXm6Q2pL222xmU1ydoauSJIzJ1+vLG4aoT1MaVNhmemaxrqA7THHC49m4YFNtk5ldut0t0laHzbomXxloFElrSeCtfCnDC6HCtwIh1r6R9h9FAuXi7KYpNr7nC8LARwkLtgRTfZdz7h8l9KlaV5HFIaRAWIcntaBavf4hCXyIf5wmgMm7n/tDk/c//2fyJ1/tV9kJVVEznwb0+gf0r1xjJT2WQrDJJPe8XR5OuvCkotf4RMaj6zSv9GpG8YZss2QxrwgSn639Kzw5nmCiNplTSGt5Maj5A+qcP+i9ze8N3+e3iRM+s2O53s6pVmuMVqyWmqqRzCcz8qrEWEE38UiVpCwcy2VNkGzTGEukGtJEkLZC8CTGOJy1CM8ymeUo38fpmjD0cHicHxviqAViQ1UuCXwJRmN1Q10XqNCwtZVQrDb0trZJegme9JEqolxltNpt4t4e1oZMmxSz9T0Y2oy2ehQ2oNYJzkV49hQv+2Igi6cve0HnG85PvmpF87HN5Ogzzrn/nshdZtlr1WqBEIK6Kqk3S1yzBNG8sbh48tI//NllShdFgDM4q2nqAmdyHPUb7zgXfEgCH+J/FM45Nfnm3/j3lm/97f+0ePzOoCagaDzGC4Pf6hP1EgppKfHQVpFbwZHqks0cQWMoQsHuCwmfPljwQzccKpuzXDSsVxu2DxKOTyvO5yUiCVnljrnzkF7NnXjF96WGV2LD9rbglec9ms2EOnNs1iWzec1iUaKAVuwhrCWJBXWp0ZVGeB4qHrLarGhHgqQlidKQRS7Ac1y71qIoK8bTnDiJEEZjdc1gFFDXBWW5ptf3wTbUpaHKa6SwoDwqXRGEguV0xs7VmzQiwBjojHpMjo9RStEevkBv+yWc8glG16m9W3Q61/HTIUaOyOqQ2tRIe4zavBOa5dPvQqXPjB+87ZCd2Wy29w88B68pszdclSGsJVY+JltRb8YEYtONqvx3/8N13FI6Z1pYg6k1TdFgdAWYlw+WF1c/JIEP8T9GAP7srb/xf1jc+8J/WEzuK89ryFbPmM5PKJsplkNkoCnqEuf7VEtLqDqUTsFBm+rFmOFHPD71wow/8HLJVTlndb4iX2sWqwbP7/HWW6e02kOa5tLB58LGnHstFkGPc99HtA0fvR3QbWasz5c02uPivGR6rnn6aEWtFaEv6bVCjLGEocLzBFZ4DPf2WczHJAm0koAwUpRFyf5+zM7ONkdHFb7vgfRwTUVTO5brmu4gumwRrEBgUEFMvqoQrmG0u4W1jvH5hDpb4wUdstyRN5rADyizNb5f0e8H1BY86+EZcN03MOJl+u3bGDukqFMa46OFRsXnRPbZJ8X88R/wTPAkG135hcFgMIH/vyni4fjo/ZeX8wukkDRNjWg0olyjsxOEnv/hYnH8W//eJ+Cck8+ci8vTZ99T5eue0RbXONAWKSzC1ltRnb/wG/G9/XBO4J8cAcjF+7/wHxRn3/gZVR0jw5rF7IRaFxAIkl5EECnqpoZAMduUNFqROsvH7CnJoMDrOK5FM37iJcutNOP84Rm6bDg9q1nmimhl8AOBJzTl6oLUl4yLDqXfIyFnt1Pw6q4gLg9ZThbkhSEIBdNJweRiQV06/MDisKQJSKmQgcd8UlGpiDhp4colvX6CNYJQRYTejIP9Dnk258pBSjsyqCCgKUqEgLrxWGaWg+sD6sYi65p2r0N1ZMA4VCBpt3yOjhaEvRzPD+gOBgjlcLUPIqEpJngqIfQ9mtqwOHlA9+odosEbxDqlXNQ4u8BUGlNv8EyFst9C6tmntV39+VZ58EfF3ot/5e9/HrOH733H+NG7102xIen1iCOfYrUiO3xCNx3hyWSLjfsLxdlbvySt/6w6er+zrbx2Uc1/aHn2xBcIMJZyPcWaDVFqfCfWP+Gc+5wQoviQBD7EPyABCOYffPHfrZ689e/W47dZTi9YZ1OEMnipT5RECBybvKZWDUHUYboJCb0Wqcj4vlbBR0yFF5bcue6xl1Yc3j1kPd0QJop7DwvidsDZ2Yq80GyWG+JMMhx2KctTPC/k6tDnejtDrM95enyOqCXF2qJjwcnpglprhLP0Eui0JZHSeAh8X3HtakzmbWMN6HLB7pUBzx6taBrF1iAhCUA6j6qsqbKMay+n6KaBRrM1bPPoyZL+rkev36KUPkkcEoYeTVUinCNQEERQZXOCSBG0+lycPWPY6+C8kLJY0dsKWC1r+nGHvCywZQ67LyzCeKBayXlLrx9SlYqoXNE0C1QaUMzeRpmjg6j7yT9XnL6dRrsf+fMAzer800++/LP/54t3v6x2eym9NKYqcuiEzM7OWPM1rr4uCaJyR9nk92AN5EucleTjDdVygu8ClOdTbdYUs1PCZAvViX9/fVrf1MvHP1t2bvzllhBn/5DDQEwmk5bW2u7t7WUfksBvEsw++PxPNY+/9L/fHL4ps3KGF/l4ooNIQqJEovM5y9kCp1p4HUWla3K3Re13yJSPp9dcH2hGWxDbjLP7E84OL81AVhuPdVFzsdD4gaTUNTdvp2zWFTudFR/ZMiRBSYShmi45eTpjclqy1QuocsnJ6YQq1whrUdLhKYgjj24i6LYiPKlQcYja/ShOODxZoPwRYdrBOE2359HUJab2WaxKbt/oIJSH0RrbOPAKrux2OX06YzC8SRgmnJ1PaKcewhToyiKQBGFAXlUYYzGyxaN7E9ofH6G1IVvO2N4xJC2J8h3tuIVr1jR14eLhwTtp0HqhONOD+jSlzmcE2RjVuY7zI9azkrD8oEVl/m95Uf3WYnnC5uk7P7x+9Iu9126nmDpi1O/RarVYrBcEAlRVUZw8wmQLwlYEaGxTY1zI4mhBuVlDkmJkSJUVmPmM6IrG2VlULp/+4OE3Vj/Yufax76xXx3+qyUwtqG46p7ui0VvNsy+/3lP2Oeu19Gb84AuV7P9nw+Hw3Q9J4DdW2S/g6wo+roUQbnr3879XH371T4rl24EMK/wk4tEa3ik6tJqM172SYjzD8zy8KEDrCiEsSlQUBmbCcHXLsdUVmHzGfF3y4O6MVHmsyg2zTU1lHKu8JtQSpTRVXuLmmnW4IuxrqhIWy4bToxmHH6x57nqHYlUzXzQs1gWRH5AEkASKVmJxxrFYaOIgJI4a5rOG3VsjsuU5w36ALnO6nQStNbP5gmE3YLHYMOhFpHGEkAl1fo4XBBS5pte1CBkwO58zHDrCuEV+qvE8n/XmAukrcIJAWUzT0B3t0IoEOIeXdtC5QVZz2p0tqryh247Iy4bN7KhPnByk3cEDU199bnOxPdDFKf56jetPEPErlGGLsqrojI/i1Ex/z+rh2wSbc+48v424M0IvN7z5xbfwVUKjLWWZ4QWgPjgiarUY7Y8YbY+AgPZon7Ojc5zwKcqK+TIj8hPmJydEvYckYQsVh5jynPrsW7/Teusf9qidp2xb0YAtgBzqOSRDsL1PCHXwI+Xk8N+PRlf/qw9J4DdM5S8c0ACc3/3CT7jzt/9ckD+Jcy2Y1wVvLj1+brbN3KX86NYh2ficxVnNlRs7bJqMxjN0aLHtzzHhin6q6SnB9GRGgOP9r68QjY8WGy4mNcQJ+B5J22G0ptf1qbI1XqDYzHJEaTGZ5vQwY7UosEWDtpbppMDomqAVXV7HlSWB0sSBoN2W2MZjsSwYbW8hk5Co3WZzdhdnFEEqCFLBxaxmvrAMO5ZWSzHoRTghCMKEbF4iPej2eywWC7b2tphOFlT1hq3dHZ48dtQVbFYbQlNhjSFtBQjbkHZ73Lx1QJJuk2zfxJbv0WRnjLYOqE0bIwSt0CGW59QnHPj7t0KVDpcqvT5osveJbEk+fUrn+k3MTp+LDyq+8cW/zqt3Oly59jxysI10a0xec3Z0Atrx6OiQZWnZFA4pJZ5zKHFGK3lGmkZAyWB3h6IyvPridTZZ" +
                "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" +
                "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" +
                "dBIKJQkUOGeQwtFYjS8jsqqhZTXYAj9K8RqfWmv2h4IrWzGPzitcAS9YyWqdUxea3a0Wr7wg+PxXjzg+llzb7TEc9JlMlmSrFQsdUEaCSAWkwmHrjK1+j8HuNs5c5i+WxqBdyqBbcTIpmReGJI4QtaWpLFpYpvMltbWkSYsw9imdZns0ZHf/Co2RrNYZeZkT+B5+EFIVGt8XmFDjCx/l+cSthNliQRhGVFWDlR7j+YKiLFFKkLZaVLVlOl1RVSW9bp9emiJNQ7GeYssSiaQpa4qiZKFnoDxy09Bud/GL6aienPzEhyTwazslaJxz/44QQv99NwXbkw+++Cfyx7/8u83xF6F8QL44Z1M2yLiH8Vs0TYNUGic8rBZoP2Thgycz0qjmSqKI/ctorMW0IvBarDcNddUw6Et2t1OqKqdsGtI0xIQJ8d51aleim4I48akLwTo3+H5IVa7ZrApaqxUvtD2WxZxhZAhKyCaG2SmX1uFSUBQVqyW8+soNwnYfUy2QZkKSBqAsWQXjckWr2+XMDfhytsWZuMn5kSbsBdQ7+xwFFR+sL7i1PaBanhIJn7gVoesKYzRh7COEwSGRQcBmuqTaGJbLiu6ooClzolaM2fgU6xyTF7x+y+P+saTbCrGl4Xyas7OdsFoVfOpj2yiv5lfenvDe/TmezDi42WJrb4dmbBEoylIjhUddNnR6HqWRrJdLvKyinfo4IQkDyTIvuJiV+EGDNXN0XTPsDfECn4vZEj1eksQ+SsHJ0YRer4eQHkEUkqYp2jpOx1N8T7C/t0NdaTyhSfotyqbC8xzKV/hxRBCEXPEVrVZKFMUYDHHss70zYDaZsVyMGfXbCNlia2uHfJVR5AXGOapas9pkJGmEW68ZX5xzNW6zXsx/2Dn3J4QQ+Yck8GtHBP8dARTj+99/+s2/9n+cP/zqZ5rpVzDFMbPlmLKxyPYI0gHCejTzGcrXuKZEElJKg5AV+13JKJDYTU6aDijGF5SbhqAjKMqafLNh/2pK5RpKFVKHfQ5LGK/heifkatfHt4rQV7Q6inW+ptVOaI4Ey3WDPZkzHIQEeY21PmPdYEqfi/GGm7euc3KYsd7U3Lo+Iop8nErJT08IlUKqgKxuWGYVIvWR7RZvHkY8czdY3StR5xtE17HIQrZf7jPNzrCej3GK1bphsNPDGcd0vmT7qseVvS2sLYnTFGPOyTY5OEm2nCOqgqTTpnaGOnfcfVCxv+Xz9bsLrGqzKDRHhzX9nS4Pno3Zub3N9u4Wybcatm8JVpnlrbcm5E7S6nbZGe2QZ9ll9aEkWV4QBCG1lUSez7PTGYenFpxmOOpRVQ0Xixzlh/hAxzp63Q6ogKrShJHCuZqirCjGE3R9+Qp43uXvtCoqpvM568YinCMKY25611AejEY7+KGPapVI4TEcCpS6nAFYrjKclMRxRLvd4smjJ5yenPDindtcvbLFYGvA4dNDqrqh1BovCPFViNWai/MzfM9n57nhy8vl6UvA1z8kgV9DHDuXRE/f/vend7/205tHn2uZ1QO0PWVa5BT0mUif5VpwkCaELsdUGaaBtN2QsgBTc6Ub0qmXLI6ndAcHuMrDZhm+D2VTMztdc/VgiN/xyQq40ClvXvi8l0f4UYvHjyu+96bPy60tqnpOmoYMR5pqcilKmVyzKhsCA1XlGMZdjo9PaHKHKSFNWjx4/wlR6DHabjNbLLga91nkD6i1z8nTghqLGsDtq1sczjUfLFKmeQzHS9q1xFQ5chgiRYx1AUKBVBHzeUlny8MYixCCsioxWNI4xAsDwjDB2jWeVOTrNS2nCeKEo8UaoRV5pXArwdWrEZ99c8LusIOqBbVRzDNQ0vCpz3TZVDV/7a8/Jgg0t18c8itvnXLxNGO5zhl12yShwXOG5XyKNRZfeQjhMBaCIEVKqGrYGvZglbPYVCRRgsThdMPOaMB4usRTEqM1cTdmucwxVrBcrTC6xuBoypplaZg/OyMvS6qy4sbZBaN+l72dIWHg8dxzNxj0+zR1TVVVbLINUnjgBE3ZEAUhw+GI9XLJ8dExTZWzu9UlbcVsNiuaRhOEIWEU0zQldV1z7/5dtm+81NHrxW/9kAR+jeEfv/9H84v7P7N6/Dl09QG5mDJdF9xftXhv7XNeSLY6bdq5Y9fXlFmBDCVh0RC5hoNhm818xtPjczwZ8Orrz7F++iYYwToXTBZLPvVb9ul0JGttOKs6/M2LPt/wrpPt7DIatSguPuDK4pQXb/XI13PiSNHtpSw2kqqWFCXE0jA+2fDyG2/QrAqqecMqb4hjwcXJMUlc8fytPuvVkqIOuB2GaLvkYrxhvIKkrxgOEqwXcjJtWKs2eaNRdQmEOM8j6bbomSWDoEZ6Bqk8ZBCzmGWEsqHVSjEanh0u2Bq2MaYhL2qECMkzje9LBDUy9Oh1B3z9zSOu7nd4fLzm9o1tPvd2yXtPM650fOpSoo1AOkuR5dx+Iea7vvc6P//ZRxy9f8i1G9d49/4xqyzDOYskJfYVSEVZ1yRxlzS89EHIa03V1HTaI3zn6MUhy+WGuiop84CZNXjCI4kSLiZTPAxB16fTSpjWG9bZGqWg0x2heh30ZM48r7CeIulFZNZSTRdY6WPqknWWc+vqHr7vEUYxdV1T1w1+4F/aqilFt5PS67SYXUx4+vgZnt2l2+9R1RJEQF4UrDYZcaioK83ZeMzF2VOi0bXP/L2t1g9J4J/+pGC4fPb2H9Vn934mv/d3oXqIFTlny5pfHm/xZrbDuWyzdXVEVB8jvTHohrqo8YzPYrxkuD2kWaxYnsyIVYfbL3+EyJWsyjnHk4IMePG1A2Sk0YGHMCM+d+HxFfMKZyeXZXkz2MNu+RxmGZXvcCrA82OgIYoadKYotGawHRClCTevPsdXP/eLOMDzNP1+ijGGTifA9xUXR+f0b7xC3VQcPXnKOtMoz0cEELZazKoWtSnoSUHY9rHDDtVa4/ZTdnZDdutz9hLwnKJ0lnavw2K8oJ9UBIEmDBRCRCznFVs3FE5KVquG1bJhsNWiaUqKrCJOoDfo8PDZgoMrHaZ5xc4w4ugigybk+CKjMQ7HZXDJ/v7zvJ/mfPdveZ6v/coxDx4ds73dZ7OsqGvDcp3j0hDpO4zw0M6yzkqquqGdtnBrixSSura0khZXRorJdM5iXdARivOzGX4YM5svCMKQqqkZDFJ2dwYMBx2C0CMKFNY4sqrGSkVZVQS+Qkgf5Qccn01wDi7GM85Pjun3UnrdPlvb2zhnqeuawPfZrNcYB1VZscxyGgMXkyV+FLG1PQAhKU5znLU0dY3WDWm7zeHhI2R79/Wrr3z3FeD4QxL4p4jVarW1uv/VP50dvfO754++hi+P8Dtw/9DjC5N9Pr+5xaPjEq/dRe0O2QtntOMQlgacpViW2Kxm0OmyXq0Q2hK1O1y9tsPk/hc5fLCk7kTs3+xT6RXxYIekN+TNb5W8K19mcRISvj/BjTxWs4zWdwzRYRvhX/bTpbFUJaRJzPbIxxSGQFlu3T4Ap1FcthrKSq5c6fHB+2v2DxLWixXtOKR/ZR/blJR5Tpj6SA1xO4AoZmEiBoHlpWzOs3SbyXdeo64d3VbDLY54zq0YtgKEq6l0Q78XMT4syXWO36mwNme03cLoOc4Z0k7MbHVCWXo4z1CuZ7T2bnN6MufW83t89e0cP5Z0u5rAs8wyg24yTi5yqkrjhKTJMnQ+5vt/4FX+0n/xq9y83aVRNQ+eLJAqwFpHIaDdTsirClfVNHVF01hA0OuVVFVJhcGXPlFYApLaWBbFmk1jiIKAOMywTjBd5jS6JK8rDva22R0OSUIPP/Soq4ZKw+T+E/Z2RpeejquC6WyJM44iL0kCSeR3kLKmzMdI6bG9s0VRldR1xXKxvBQc44TJYkkkFfPZhjAMuHG7RbebMB5LTANhoCiqGt9TTE8P6QwOryzOH3ziQxL4p4hyNX4xP3n/PzLjuz/iFg/obddUWB6db/jmosub5nkOn5ZEM4+1bcjW" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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" +
                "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"
        private val GOLD_LIGHT = Color.rgb(240, 200, 90)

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
            !connected -> "غير متصل"
            running -> "بينفّذ…"
            busy -> "يفكر…"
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
                severity == "error" -> "❌ حصلت مشكلة في مهمة"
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
                "error", "failed" -> "❌ فيه مشكلة"
                else -> "❔ الحالة غير معروفة"
            }

        fun taskStatusAr(status: String): String =
            when (status.trim().lowercase()) {
                "active" -> "نشطة"
                "running" -> "شغالة دلوقتي"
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
        fun sanitizeUiText(raw: String): String {
            var t = raw
            // A small model sometimes leaks its own control tokens into the
            // answer (<|channel>thought<channel|>...). That is not an answer,
            // and it used to reach the screen as a wall of noise.
            if (t.contains("<|channel") || t.contains("<channel|")) {
                return "الرد اتقطع من الموديل. ابعت الطلب تاني."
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
                t = t.replace(word, "Peacock")
            }
            t = t.replace("على اللاب", "").replace("اللاب", "Peacock")
            // Standalone لاب only, never inside another Arabic word.
            t = t.replace(
                Regex("(?<![\\u0600-\\u06FF])لاب(?![\\u0600-\\u06FF])"),
                "Peacock")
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
