package com.openminis.app.laptop

/**
 * The one rule that decides whether the laptop may ever see a token.
 *
 * The laptop must answer `GET /hello?nonce=N` with HMAC-SHA256 of a token we
 * hold, over N. A fake endpoint can copy /health and /discover but cannot
 * produce that, so a wrong or missing proof must refuse.
 *
 * Pure Kotlin on purpose: the decision is unit-testable on the JVM, with no
 * Android, no network and no emulator.
 */
object LaptopProof {

    /** Lowercase hex HMAC-SHA256 of [nonce] under [key]. */
    fun hmacHex(key: String, nonce: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(
            key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(nonce.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * True only when [proof] is the HMAC of [nonce] under one of [keys].
     *
     * A blank proof never matches, an empty key list never matches, and the
     * comparison is case-insensitive because hex casing carries no meaning.
     */
    fun matches(proof: String, nonce: String, keys: List<String>): Boolean {
        val shown = proof.trim()
        if (shown.isEmpty()) return false
        for (key in keys) {
            if (key.isEmpty()) continue
            if (hmacHex(key, nonce).equals(shown, ignoreCase = true)) return true
        }
        return false
    }
}
