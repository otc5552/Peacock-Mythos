package com.openminis.app.laptop

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.openminis.app.util.EncryptedPrefsFactory
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The laptop the phone is paired with: what the desktop app's bridge printed
 * as a QR code, stored in the same encrypted preferences the app already uses
 * for secrets.
 *
 * The pairing URI is `peacock-mythos://laptop?host=…&port=…&token=…&name=…`,
 * which is what `pairingUri()` in harness/desktop/src/bridge-server.ts builds.
 */
data class LaptopPairing(
    val host: String,
    val port: Int,
    val token: String,
    val name: String,
) {
    // Peacock Mythos: pairing records from older builds may carry a dead
    // quick-tunnel or LAN host. The host/port are migration data only; every
    // call goes to the one fixed address.
    val directUrl: String get() = LaptopAddress.FIXED
    val baseUrl: String get() = LaptopAddress.FIXED
    val lanUrl: String get() = LaptopAddress.FIXED
    val displayName: String get() = name.ifBlank { "Peacock Mythos 4.5" }

    fun normalized(): LaptopPairing = copy(host = LaptopAddress.FIXED_HOST, port = 443)

    fun toJson(): JSONObject = JSONObject().apply {
        put("host", host)
        put("port", port)
        put("token", token)
        put("name", name)
    }

    companion object {
        fun fromJson(json: JSONObject): LaptopPairing = LaptopPairing(
            host = LaptopAddress.FIXED_HOST,
            port = 443,
            token = json.optString("token"),
            name = json.optString("name"),
        )

        /** Null when the URI is not a laptop pairing, or is missing a field. */
        fun parse(uri: Uri): LaptopPairing? {
            if (uri.scheme != "peacock-mythos" && uri.scheme != "minis") return null
            if (uri.host != "laptop") return null
            // Peacock Mythos: an old pairing link may name a retired host.
            // Accept its token, discard its address, and pair to fixed only.
            val token = uri.getQueryParameter("token")?.takeIf { it.length >= 16 } ?: return null
            val name = uri.getQueryParameter("name").orEmpty()
            return LaptopPairing(LaptopAddress.FIXED_HOST, 443, token, name)
        }

        /** For the "paste the link" fallback when the camera app will not open the app. */
        fun parse(text: String): LaptopPairing? =
            runCatching { parse(Uri.parse(URLDecoder.decode(text.trim(), "UTF-8"))) }.getOrNull()
    }
}

/** Where the paired laptop lives between launches. */
class LaptopBridgeStore(context: Context) {
    private val prefs: SharedPreferences by lazy {
        EncryptedPrefsFactory.safeCreate(context, PREFS_NAME)
    }

    fun current(): LaptopPairing? {
        val raw = prefs.getString(KEY_PAIRING, null) ?: return null
        val pairing = runCatching { LaptopPairing.fromJson(JSONObject(raw)) }.getOrNull()
            ?.takeIf { it.token.isNotBlank() } ?: return null
        // Rewrite an upgraded install's stored host immediately; no old
        // address remains in the pairing store after first launch.
        if (!raw.contains(LaptopAddress.FIXED_HOST)) save(pairing)
        return pairing
    }

    fun save(pairing: LaptopPairing) {
        prefs.edit().putString(KEY_PAIRING, pairing.normalized().toJson().toString()).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_PAIRING).apply()
    }

    fun isPaired(): Boolean = current() != null

    private companion object {
        const val PREFS_NAME = "laptop_bridge"
        const val KEY_PAIRING = "pairing"
    }
}

/** What a bridge call came back with: the JSON body, or why there is none. */
sealed interface LaptopResult {
    data class Ok(val body: JSONObject) : LaptopResult
    /** [message] is written for the user, in Arabic, and is safe to show as-is. */
    data class Failed(val message: String, val code: Int? = null) : LaptopResult
}

/**
 * Talks to the laptop bridge.
 *
 * Every failure carries the Arabic sentence the user should see, because the
 * point of this whole piece is that he never has to guess why something did
 * not work: the laptop being asleep, off the Wi-Fi, or paired with a token
 * that no longer matches are three different problems with three different
 * fixes, and they must not all arrive as "connection error".
 */
class LaptopClient(private val pairing: LaptopPairing) {

    // Peacock Mythos: the connection probe. It must be a route the bridge
    // actually serves and that requires the pairing token, so "متصل"
    // means reachable AND paired. GET /info never existed on the bridge:
    // every probe came back 404 and the app showed "غير متصل" while chat
    // worked. /v1/models is served, token-gated, and open to both the
    // owner and public user roles.
    suspend fun info(): LaptopResult = call("GET", "/v1/models", readTimeoutMs = 20_000)

    suspend fun shell(command: String, cwd: String?, timeoutMs: Int): LaptopResult =
        call(
            "POST",
            "/shell",
            JSONObject().apply {
                put("command", command)
                if (!cwd.isNullOrBlank()) put("cwd", cwd)
                put("timeout_ms", timeoutMs)
            },
            readTimeoutMs = (timeoutMs + 15_000).toLong(),
        )

    suspend fun list(path: String): LaptopResult =
        call("GET", "/fs/list?path=${java.net.URLEncoder.encode(path, "UTF-8")}")

    suspend fun read(path: String, maxBytes: Int = 256 * 1024): LaptopResult =
        call("POST", "/fs/read", JSONObject().apply { put("path", path); put("max_bytes", maxBytes) })

    // The user's own accounts. The secret is posted once and never comes back: the answer is
    // presence, a masked label and whether a real read worked.
    suspend fun accounts(): LaptopResult = call("GET", "/accounts", readTimeoutMs = 30_000)

    suspend fun saveAccount(name: String, values: Map<String, String>): LaptopResult =
        call(
            "POST",
            "/accounts/$name/secrets",
            JSONObject().apply { values.forEach { (k, v) -> put(k, v) } },
            readTimeoutMs = 30_000,
        )

    suspend fun testAccount(name: String): LaptopResult =
        call("POST", "/accounts/$name/test", JSONObject(), readTimeoutMs = 60_000)

    // Google sign-in: the bridge starts its official OAuth flow and returns the
    // Google page to open; the approval lands back on the laptop, never in the app.
    suspend fun googleSignInStart(): LaptopResult =
        call("GET", "/auth/google/start", readTimeoutMs = 30_000) // Peacock Mythos: public Google sign-in

    // One tap: GitHub's device flow. The code comes back to be shown, the token never does.
    suspend fun githubDeviceStart(): LaptopResult =
        call("POST", "/accounts/github/device", JSONObject(), readTimeoutMs = 30_000)

    suspend fun githubDevicePoll(deviceCode: String): LaptopResult =
        call(
            "POST",
            "/accounts/github/device/poll",
            JSONObject().apply { put("device_code", deviceCode) },
            readTimeoutMs = 30_000,
        )

    suspend fun saveGithubClientId(clientId: String): LaptopResult =
        call(
            "POST",
            "/accounts/github/client-id",
            JSONObject().apply { put("client_id", clientId) },
            readTimeoutMs = 20_000,
        )

    suspend fun forgetAccount(name: String): LaptopResult =
        call("DELETE", "/accounts/$name", readTimeoutMs = 30_000)

    // The phone's chat, answered by the laptop's runtime: the turn runs where the tools are.
    // `POST /chat` starts or continues a thread; `GET /chat/{id}/events` reads its timeline.
    suspend fun chat(text: String, threadId: String?): LaptopResult =
        call(
            "POST",
            "/chat",
            JSONObject().apply {
                put("text", text)
                if (!threadId.isNullOrBlank()) put("thread_id", threadId)
            },
            readTimeoutMs = 120_000,
        )

    suspend fun chatEvents(threadId: String): LaptopResult =
        call(
            "GET",
            "/chat/${java.net.URLEncoder.encode(threadId, "UTF-8")}/events",
            readTimeoutMs = 60_000,
        )

    suspend fun navigate(url: String): LaptopResult =
        call("POST", "/browser/navigate", JSONObject().apply { put("url", url) }, readTimeoutMs = 60_000)

    suspend fun pageText(): LaptopResult = call("GET", "/browser/text", readTimeoutMs = 60_000)

    suspend fun click(selector: String): LaptopResult =
        call("POST", "/browser/click", JSONObject().apply { put("selector", selector) }, readTimeoutMs = 60_000)

    suspend fun type(selector: String, text: String, submit: Boolean): LaptopResult =
        call(
            "POST",
            "/browser/type",
            JSONObject().apply { put("selector", selector); put("text", text); put("submit", submit) },
            readTimeoutMs = 60_000,
        )

    suspend fun screenshot(): LaptopResult = call("GET", "/browser/screenshot", readTimeoutMs = 90_000)

    /** Put the page in front of him for a login or a code; false hides it again. */
    suspend fun handOver(visible: Boolean, note: String?): LaptopResult =
        call("POST", "/browser/show", JSONObject().apply { put("visible", visible); if (note != null) put("note", note) })

    suspend fun write(path: String, text: String? = null, base64: String? = null): LaptopResult =
        call(
            "POST",
            "/fs/write",
            JSONObject().apply {
                put("path", path)
                if (text != null) put("text", text)
                if (base64 != null) put("base64", base64)
            },
        )

    /** Peacock Mythos: one call, to the fixed address only. */
    private suspend fun call(
        method: String,
        route: String,
        body: JSONObject? = null,
        readTimeoutMs: Long = 120_000,
    ): LaptopResult = attempt(method, route, body, readTimeoutMs, LaptopAddress.FIXED)

    private suspend fun attempt(
        method: String,
        route: String,
        body: JSONObject? = null,
        readTimeoutMs: Long = 120_000,
        base: String = LaptopAddress.FIXED,
    ): LaptopResult = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(base + route).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 5_000
                readTimeout = readTimeoutMs.toInt()
                setRequestProperty("Authorization", "Bearer ${pairing.token}")
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val bytes = body.toString().toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            when {
                code in 200..299 -> LaptopResult.Ok(
                    if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }
                        .getOrElse { JSONObject().put("raw", text) },
                )
                // Peacock Mythos: rejected pairing (401) and forbidden
                // (403) are different problems with different fixes.
                code == 401 -> LaptopResult.Failed(
                    io.github.peacockmythos.PeacockConnectivity.arabicMessage(
                        io.github.peacockmythos.PeacockConnectivity.Failure.AuthRejected,
                    ),
                    code,
                )
                code == 403 -> LaptopResult.Failed(
                    io.github.peacockmythos.PeacockConnectivity.arabicMessage(
                        io.github.peacockmythos.PeacockConnectivity.Failure.Forbidden,
                    ),
                    code,
                )
                code == 404 -> LaptopResult.Failed(
                    "جاري التفكير لإظهار إجابة أفضل", // Peacock Mythos: a missing route is our bug, never a user-facing "update the app" line
                    code,
                )
                else -> LaptopResult.Failed(
                    "حصل خطأ $code" + (text.takeIf { it.isNotBlank() }?.let { ": ${it.take(300)}" } ?: ""),
                    code,
                )
            }
        } catch (timeout: java.net.SocketTimeoutException) {
            LaptopResult.Failed(
                "الرد اتأخر. جرّب تاني بعد لحظات.",
            )
        } catch (connect: java.net.ConnectException) {
            LaptopResult.Failed(
                "مش قادر أوصل دلوقتي. اتأكد من الإنترنت وجرّب تاني.",
            )
        } catch (unknown: java.net.UnknownHostException) {
            LaptopResult.Failed(
                "مش قادر أوصل دلوقتي. اتأكد من الإنترنت وجرّب تاني.",
            )
        } catch (error: Exception) {
            // Peacock Mythos: no machine wording in UI
            LaptopResult.Failed("مش قادر أوصل دلوقتي، جرّب تاني.")
        } finally {
            connection?.disconnect()
        }
    }
}

/** Small helper so call sites do not repeat the "not paired" sentence. */
object LaptopEngine {
    const val NOT_PAIRED =
        "لسه الربط بيخلص، استنى ثواني وجرّب تاني."

    fun client(context: Context): LaptopClient? =
        LaptopBridgeStore(context).current()?.let { LaptopClient(it) }

    fun name(context: Context): String? = LaptopBridgeStore(context).current()?.displayName

    /**
     * Run the command through the fixed Peacock address.
     */
    suspend fun tailscaleShell(command: String, timeoutMs: Int): LaptopResult =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(LaptopAddress.current() + "/agent/command").openConnection()
                    as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5_000
                    readTimeout = timeoutMs + 15_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val bytes = JSONObject().put("command", command).toString()
                        .toByteArray(Charsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
                if (code in 200..299) {
                    val body = runCatching { JSONObject(text) }.getOrElse { JSONObject().put("stdout", text) }
                    if (!body.has("exit_code")) body.put("exit_code", body.optInt("returncode", 0))
                    LaptopResult.Ok(body)
                } else {
                    LaptopResult.Failed("حصل خطأ $code: ${text.take(300)}")
                }
            } catch (error: Exception) {
                LaptopResult.Failed(
                    "مش قادر أوصل دلوقتي. اتأكد من الإنترنت وجرّب تاني.",
                )
            } finally {
                connection?.disconnect()
            }
        }
}
