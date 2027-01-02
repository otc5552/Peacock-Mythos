package com.openminis.app

import android.content.Context
import org.json.JSONObject

/** Remembers the enrolled signing identity and builds the signature headers. */
object SignedDevice {
    private fun prefs(context: Context) = context.getSharedPreferences("peacock_signed", Context.MODE_PRIVATE)

    /** Splits "serverId.code"; null when the text is not a pairing code. */
    fun parsePairing(text: String): Pair<String, String>? {
        val parts = text.trim().split(".")
        return if (parts.size == 2 && parts.all { it.isNotEmpty() }) parts[0] to parts[1] else null
    }

    /** Body and headers for POST /device/key. */
    fun enrollment(serverId: String, code: String): Pair<ByteArray, Map<String, String>> {
        val body = JSONObject().put("code", code).put("public_key", RequestSigner.publicKey())
            .toString().toByteArray()
        return body to RequestSigner.headers(serverId, "", "POST", "/device/key", body)
    }

    fun save(context: Context, serverId: String, device: String) {
        prefs(context).edit().putString("server", serverId).putString("device", device).apply()
    }

    /** Empty until enrolled. [target] is the path and query exactly as sent; [body] the exact bytes. */
    fun headers(context: Context, target: String, body: ByteArray): Map<String, String> {
        val server = prefs(context).getString("server", null) ?: return emptyMap()
        val device = prefs(context).getString("device", null) ?: return emptyMap()
        return RequestSigner.headers(server, device, "POST", target, body)
    }
}
