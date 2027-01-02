package com.openminis.app

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.navigation.compose.rememberNavController
import com.openminis.app.deeplink.DeepLinkAction
import com.openminis.app.deeplink.DeepLinkHandler
import com.openminis.app.ui.NewerDatabaseGuidanceScreen
import com.openminis.app.ui.navigation.AppNavigation
import com.openminis.app.ui.settings.KEY_FONT_APP_BASE
import com.openminis.app.ui.settings.KEY_THEME_MODE
import com.openminis.app.ui.settings.fontScaleForLevel
import com.openminis.app.ui.settings.getAppearancePrefs
import com.openminis.app.ui.theme.MinisTheme
// Peacock Mythos: protect both layouts before composing account or chat content.
import io.github.peacockmythos.ui.guard.secureSetContent as setContent
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import javax.crypto.KeyGenerator

/**
 * Peacock Mythos 4.5 entry point: the nanoMuse/OpenMinis Compose
 * interface (GPL-3.0-or-later, see NOTICE/attribution), restored at the
 * owner's direction on 2026-12-29 after the hand-drawn frontend had
 * replaced it. The model/agent backend stays on the laptop bridge: the
 * default provider below is seeded at the one fixed address with the pairing the
 * previous build already saved, so chat runs against the real backend
 * with no typing and no pasting.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as? MinisApp

        if (app != null &&
            app.dbVersionDecision ==
            com.openminis.app.data.db.DatabaseVersionGuard.Decision.SHOW_NEWER_DB_GUIDANCE
        ) {
            setContent { NewerDatabaseGuidanceScreen(onExit = { finishAndRemoveTask() }) }
            return
        }
        if (app == null || !app.subsystemsInitialized) {
            setContent {
                MinisTheme {
                    NewerDatabaseGuidanceScreen(onExit = { finishAndRemoveTask() })
                }
            }
            return
        }

        // A laptop pairing link (peacock-mythos://laptop?...) still lands
        // in the same store the chat runtime reads.
        handlePairingIntent(intent)
        // Peacock Mythos: seeding touches ProviderRepository (which loads
        // its config synchronously on the caller's thread), the Android
        // Keystore and EncryptedSharedPreferences. On the main thread
        // that blocked cold start for seconds before the first frame;
        // it runs on a background thread now, before setContent so the
        // provider still appears without user action.
        Thread { seedPeacockProvider(app) }.apply { isDaemon = true }.start()
        checkAutoUpdate()

        val launchDeepLink = DeepLinkHandler.parse(intent?.data)
            .takeUnless { it is DeepLinkAction.Unknown }

        setContent {
            val prefs = remember { getAppearancePrefs(this) }
            var themeMode by remember { mutableIntStateOf(prefs.getInt(KEY_THEME_MODE, 0)) }
            var appBaseLevel by remember {
                mutableIntStateOf(prefs.getInt(KEY_FONT_APP_BASE, 0))
            }
            DisposableEffect(prefs) {
                val listener =
                    SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                        when (key) {
                            KEY_THEME_MODE -> themeMode = sp.getInt(KEY_THEME_MODE, 0)
                            KEY_FONT_APP_BASE ->
                                appBaseLevel = sp.getInt(KEY_FONT_APP_BASE, 0)
                        }
                    }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            val darkTheme = when (themeMode) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            SideEffect {
                val barStyle = if (darkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }
            MinisTheme(
                darkTheme = darkTheme,
                fontScale = fontScaleForLevel(appBaseLevel),
            ) {
                val navController = rememberNavController()
                AppNavigation(
                    chatRepository = app.chatRepository,
                    providerRepository = app.providerRepository,
                    envVarRepository = app.envVarRepository,
                    skillRepository = app.skillRepository,
                    mcpRepository = app.mcpRepository,
                    memoryRepository = app.memoryRepository,
                    navController = navController,
                    initialDeepLink = launchDeepLink,
                )
                com.openminis.app.ui.settings.ConfigConfirmDialogHost()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairingIntent(intent)
        // Peacock Mythos: warm quick actions (voice/camera/new chat) were
        // silently dropped while the app was already running: only the
        // cold-start path in AppNavigation read them. Seed the pending
        // action and open a fresh draft through the home bus, mirroring
        // the cold-start behaviour.
        when (DeepLinkHandler.parse(intent.data)) {
            is DeepLinkAction.NewVoiceChat -> {
                com.openminis.app.deeplink.DeepLinkCoordinator.setPendingChatAction(
                    com.openminis.app.deeplink.DeepLinkCoordinator.ChatAction.START_VOICE,
                )
                io.github.peacockmythos.ui.home.HomeBus.showSession(
                    "__new__${java.util.UUID.randomUUID()}",
                )
            }
            is DeepLinkAction.NewCameraChat -> {
                com.openminis.app.deeplink.DeepLinkCoordinator.setPendingChatAction(
                    com.openminis.app.deeplink.DeepLinkCoordinator.ChatAction.OPEN_CAMERA,
                )
                io.github.peacockmythos.ui.home.HomeBus.showSession(
                    "__new__${java.util.UUID.randomUUID()}",
                )
            }
            is DeepLinkAction.NewChat -> {
                io.github.peacockmythos.ui.home.HomeBus.showSession(
                    "__new__${java.util.UUID.randomUUID()}",
                )
            }
            else -> {}
        }
    }

    private fun handlePairingIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        // Peacock Mythos: Google/Facebook sign-in returns here with a
        // one-time code; exchange it for this install's user token.
        // Facebook is identity only: it also returns a session for
        // «كمبيوتري», never access to anyone's computer by itself.
        if (uri.host == "google-login" || uri.host == "facebook-login") {
            val provider = if (uri.host == "facebook-login") "facebook" else "google"
            val code = uri.getQueryParameter("code").orEmpty()
            val app = application as? MinisApp
            if (code.isNotBlank() && app != null) {
                Thread {
                    try {
                        val prefs = getSharedPreferences(
                            "peacock-frontend", MODE_PRIVATE)
                        val base = com.openminis.app.laptop.LaptopAddress.FIXED
                        purgeRetiredAddresses(prefs)
                        if (base.isBlank()) return@Thread
                        // Peacock Mythos: Google and Facebook sign in
                        // to ONE Peacock account. Sending the current
                        // session lets a link-purpose code attach the
                        // second identity to that same account.
                        val currentSession = prefs.getString(
                            "peacock_session", "").orEmpty()
                            .ifBlank {
                                prefs.getString("facebook_session", "")
                                    .orEmpty()
                            }
                        val (status, body) = httpJson(
                            "$base/auth/$provider/exchange",
                            JSONObject().put("code", code), null,
                            currentSession.ifBlank { null })
                        if (body != null &&
                            body.optString("linked").isNotBlank()
                        ) {
                            // Identity linked to the existing account:
                            // keep device + session, just note it.
                            prefs.edit()
                                .putString(
                                    "peacock_auth_message",
                                    body.optString("detail_ar"),
                                )
                                .putString(
                                    provider + "_name",
                                    body.optJSONObject(provider)
                                        ?.optString("name").orEmpty(),
                                )
                                .apply()
                            return@Thread
                        }
                        if (status !in 200..299 && body != null) {
                            prefs.edit().putString(
                                "peacock_auth_message",
                                body.optString("detail_ar"),
                            ).apply()
                        }
                        if (status in 200..299 && body != null) {
                            val token = body.optString("device_token")
                                .ifBlank { body.optString("token") }
                            val id = body.optString("device_id")
                                .ifBlank { body.optString("id") }
                            if (token.isNotBlank() && id.isNotBlank()) {
                                val entry = JSONObject().put("id", id)
                                    .put("name", "موبايلي")
                                    .put("address", base)
                                prefs.edit()
                                    .putString("saved_devices",
                                        JSONArray().put(entry).toString())
                                    .putString("active_device", id)
                                    .putString("tunnel_addr", base)
                                    .putString("device_token_$id",
                                        encryptToken(token))
                                    .apply()
                                app.providerRepository
                                    .saveApiKey(PEACOCK_PROVIDER_ID, token)
                                saveLaptopPairing(base, token)
                                // Peacock Mythos: account session for
                                // «كمبيوتري», whichever identity signed
                                // in (identity only, same account).
                                val session = body.optString("session_token")
                                if (session.isNotBlank()) {
                                    prefs.edit()
                                        .putString("peacock_session", session)
                                        .putString("facebook_session", session)
                                        .putString(
                                            provider + "_name",
                                            body.optJSONObject(provider)
                                                ?.optString("name").orEmpty(),
                                        )
                                        .putString(
                                            "peacock_account_name",
                                            body.optJSONObject("user")
                                                ?.optString("name").orEmpty(),
                                        )
                                        .putString("peacock_auth_message", "")
                                        .apply()
                                }
                            }
                        }
                    } catch (_: Exception) { }
                }.apply { isDaemon = true }.start()
            }
            return
        }
        runCatching {
            com.openminis.app.laptop.LaptopPairing.parse(uri)?.let { pairing ->
                com.openminis.app.laptop.LaptopBridgeStore(this).save(pairing)
            }
        }
    }

    /**
     * Peacock Mythos: default provider is the fixed address only. Every
     * retired address saved by an older build is overwritten here on launch,
     * while device ids and tokens are preserved.
     */
    private fun purgeRetiredAddresses(prefs: SharedPreferences) {
        val fixed = com.openminis.app.laptop.LaptopAddress.FIXED
        val devices = runCatching {
            JSONArray(prefs.getString("saved_devices", "[]"))
        }.getOrDefault(JSONArray())
        for (i in 0 until devices.length()) {
            devices.optJSONObject(i)?.put("address", fixed)
        }
        prefs.edit()
            .putString("tunnel_addr", fixed)
            .putString("server", fixed)
            .putString("saved_devices", devices.toString())
            .apply()
    }

    private fun seedPeacockProvider(app: MinisApp) {
        runCatching {
            val prefs = getSharedPreferences("peacock-frontend", MODE_PRIVATE)
            purgeRetiredAddresses(prefs)
            val server = com.openminis.app.laptop.LaptopAddress.FIXED
            val devices = runCatching {
                JSONArray(prefs.getString("saved_devices", "[]"))
            }.getOrDefault(JSONArray())
            val activeId = prefs.getString("active_device", "").orEmpty()
            var deviceId = ""
            for (i in 0 until devices.length()) {
                val d = devices.optJSONObject(i) ?: continue
                if (deviceId.isBlank() || d.optString("id") == activeId) {
                    deviceId = d.optString("id")
                }
                if (d.optString("id") == activeId) break
            }
            val token = deviceId.takeIf { it.isNotBlank() }
                ?.let { prefs.getString("device_token_$it", null) }
                ?.let { runCatching { decryptToken(it) }.getOrNull() }

            val repo = app.providerRepository
            // Peacock Mythos: load before reading. instance() alone can
            // see the empty startup placeholder and seed a duplicate.
            repo.ensureConfigLoaded()
            val existing = repo.instance(PEACOCK_PROVIDER_ID)
            val instance = com.openminis.app.data.model.ProviderInstance(
                id = PEACOCK_PROVIDER_ID,
                label = "Peacock Mythos 4.5",
                providerType = com.openminis.app.data.model.ProviderType.openAI,
                credentialType = com.openminis.app.data.model.ProviderCredential.apiKey,
                customBaseURL = server,
                appendV1Suffix = true,
            )
            if (existing == null) repo.addInstance(instance)
            else repo.updateInstance(instance)
            repo.replaceEntries(
                PEACOCK_PROVIDER_ID,
                listOf(
                    com.openminis.app.data.model.LLMModel(
                        id = io.github.peacockmythos.PeacockConnectivity.MODEL_ID,
                        displayName = "Peacock Mythos 4.5",
                        provider = "peacock-mythos",
                        contextWindow = io.github.peacockmythos.PeacockConnectivity.CONTEXT_WINDOW,
                        maxOutputTokens = io.github.peacockmythos.PeacockConnectivity.MAX_OUTPUT_TOKENS,
                        supportsReasoning = true,
                    ),
                ),
            )
            repo.entriesFor(PEACOCK_PROVIDER_ID).firstOrNull()?.let {
                if (repo.lastUsedEntryId == null) repo.lastUsedEntryId = it.id
            }
            if (!token.isNullOrBlank()) repo.saveApiKey(PEACOCK_PROVIDER_ID, token)
            ensureValidPairing(app, server, prefs)
        }
    }


    /** Validate the saved device token against the bridge; if it is
     *  missing or rejected, request pairing and poll for the owner's
     *  local approval, then save the new token and provider key. */
    private fun ensureValidPairing(app: MinisApp, server: String, prefs: SharedPreferences) {
        Thread {
            try {
                // Peacock Mythos: fixed address only, whatever an older
                // build saved in prefs or the provider database.
                val base = com.openminis.app.laptop.LaptopAddress.FIXED
                purgeRetiredAddresses(prefs)
                app.providerRepository.instance(PEACOCK_PROVIDER_ID)?.let { existing ->
                    if (existing.customBaseURL != base) {
                        app.providerRepository.updateInstance(
                            existing.copy(customBaseURL = base),
                        )
                    }
                }
                val candidates = mutableListOf<String>()
                val devices = runCatching {
                    JSONArray(prefs.getString("saved_devices", "[]"))
                }.getOrDefault(JSONArray())
                for (i in 0 until devices.length()) {
                    val id = devices.optJSONObject(i)?.optString("id").orEmpty()
                    if (id.isBlank()) continue
                    prefs.getString("device_token_$id", null)
                        ?.let { runCatching { decryptToken(it) }.getOrNull() }
                        ?.takeIf { it.isNotBlank() }
                        ?.let { candidates.add(it) }
                }
                for (candidate in candidates.distinct()) {
                    if (httpStatus("$base/v1/models", candidate) == 200) {
                        app.providerRepository.saveApiKey(PEACOCK_PROVIDER_ID, candidate)
                        saveLaptopPairing(base, candidate)
                        return@Thread
                    }
                }
                var secret = prefs.getString("pair_claim_secret", null).orEmpty()
                if (secret.isBlank()) {
                    val bytes = ByteArray(32)
                    SecureRandom().nextBytes(bytes)
                    secret = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    prefs.edit().putString("pair_claim_secret", secret).apply()
                }
                val hash = MessageDigest.getInstance("SHA-256")
                    .digest(secret.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                httpJson(
                    "$base/pair/request",
                    JSONObject().put("device_name", "مستخدم بيكوك").put("claim_hash", hash),
                    null,
                )
                repeat(300) { attempt ->
                    // Peacock Mythos: re-send the request periodically so a
                    // lost first request or an expired one self-heals.
                    if (attempt % 6 == 5) {
                        httpJson(
                            "$base/pair/request",
                            JSONObject().put("device_name", "مستخدم بيكوك")
                                .put("claim_hash", hash),
                            null,
                        )
                    }
                    val (code, body) = httpJson(
                        "$base/pair/claim",
                        JSONObject().put("claim_secret", secret),
                        null,
                    )
                    if (code in 200..299 && body != null) {
                        val newToken = body.optString("device_token")
                            .ifBlank { body.optString("token") }
                        val newId = body.optString("device_id")
                            .ifBlank { body.optString("id") }
                        if (newToken.isNotBlank() && newId.isNotBlank()) {
                            val entry = JSONObject()
                                .put("id", newId).put("name", "موبايلي")
                                .put("address", base)
                            val updated = JSONArray().put(entry)
                            for (i in 0 until devices.length()) {
                                devices.optJSONObject(i)?.let {
                                    it.put("address", base)
                                    updated.put(it)
                                }
                            }
                            prefs.edit()
                                .putString("saved_devices", updated.toString())
                                .putString("active_device", newId)
                                .putString("device_token_$newId", encryptToken(newToken))
                                .remove("pair_claim_secret")
                                .apply()
                            app.providerRepository.saveApiKey(PEACOCK_PROVIDER_ID, newToken)
                            saveLaptopPairing(base, newToken)
                            return@Thread
                        }
                    }
                    Thread.sleep(1_500)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
    }

    /** Peacock Mythos: the accounts/Google screen reads this store;
     *  without it a fresh install said "not connected" there even
     *  while chat worked. */
    private fun saveLaptopPairing(base: String, token: String) {
        runCatching {
            val uri = java.net.URI(base)
            val port = if (uri.port > 0) uri.port
                else if (uri.scheme == "https") 443 else 80
            com.openminis.app.laptop.LaptopBridgeStore(this).save(
                com.openminis.app.laptop.LaptopPairing(
                    host = uri.host ?: return,
                    port = port,
                    token = token,
                    name = "Peacock Mythos 4.5",
                ),
            )
        }
    }

    /** Peacock Mythos: self-update through the one update channel
     *  ([com.openminis.app.data.UpdateChecker]): check the fixed
     *  address's metadata, download, verify SHA-256/package/signature,
     *  then open the system installer. Android still requires the
     *  user's one tap on Install; no app outside the Play Store can
     *  skip that. The same version is offered at most once a day. */
    private fun checkAutoUpdate() {
        Thread {
            try {
                val prefs = getSharedPreferences("peacock-frontend", MODE_PRIVATE)
                purgeRetiredAddresses(prefs)
                val result = kotlinx.coroutines.runBlocking {
                    com.openminis.app.data.UpdateChecker.check()
                }
                val update = result as?
                    com.openminis.app.data.UpdateChecker.CheckResult.UpdateAvailable
                    ?: return@Thread
                val lastPrompt = prefs.getInt("update_prompted_code", 0)
                val lastAt = prefs.getLong("update_prompted_at", 0L)
                if (lastPrompt == update.versionCode &&
                    System.currentTimeMillis() - lastAt < 24 * 3600_000L) return@Thread
                val downloaded = kotlinx.coroutines.runBlocking {
                    com.openminis.app.data.UpdateChecker.download(
                        context = this@MainActivity,
                        url = update.apkUrl,
                        versionName = update.versionName,
                        expectedSha256 = update.sha256,
                        expectedSizeBytes = update.apkSizeBytes,
                        expectedVersionCode = update.versionCode,
                    )
                }
                val apk = (downloaded as?
                    com.openminis.app.data.UpdateChecker.DownloadResult.Success)?.file
                    ?: return@Thread
                prefs.edit().putInt("update_prompted_code", update.versionCode)
                    .putLong("update_prompted_at", System.currentTimeMillis()).apply()
                runOnUiThread {
                    com.openminis.app.data.UpdateChecker.installApk(this, apk)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
    }

    private fun httpStatus(url: String, token: String?, session: String? = null): Int = try {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            if (!token.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $token")
            // Peacock Mythos: linking a second identity proves the
            // already signed-in Peacock account with its session.
            if (!session.isNullOrBlank()) setRequestProperty("X-Peacock-Session", session)
        }
        val code = c.responseCode
        c.disconnect()
        code
    } catch (_: Exception) {
        -1
    }

    private fun httpJson(
        url: String,
        payload: JSONObject,
        token: String?,
        session: String? = null, // Peacock Mythos: account session header
    ): Pair<Int, JSONObject?> = try {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 8_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (!token.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $token")
            if (!session.isNullOrBlank()) setRequestProperty("X-Peacock-Session", session)
        }
        c.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        c.disconnect()
        code to runCatching { JSONObject(text) }.getOrNull()
    } catch (_: Exception) {
        -1 to null
    }

    private fun encryptToken(token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey(create = true))
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    /** Device token, decrypted with the same AndroidKeystore key the
     *  previous build stored it under. Null when unpaired. */
    private fun decryptToken(stored: String): String? = try {
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, keystoreKey(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
            )
            String(
                cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)),
                Charsets.UTF_8,
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun keystoreKey(create: Boolean = false): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("peacock_device_token", null)
            as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        if (!create) throw IllegalStateException("no device token key")
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                "peacock_device_token",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PEACOCK_PROVIDER_ID = "peacock-laptop-model"
    }
}
