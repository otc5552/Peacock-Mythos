package com.openminis.app.laptop

import com.openminis.app.BuildConfig

/**
 * The laptop's address, which is never written into this repository.
 *
 * It arrives one of two ways: given to the build (CI writes it from the
 * `PEACOCK_LAPTOP_ADDR` secret into the gitignored properties file that fills
 * [BuildConfig.PEACOCK_LAPTOP_ADDR]), or learned by the app when it pairs with the laptop,
 * is handed a tunnel address, or has one saved in settings.
 *
 * A plain checkout is told nothing, so it points at [LOOPBACK] and no build of this app
 * carries anyone's machine.
 */
object LaptopAddress {

    /** A base URL that is always safe: the machine the app is running on. */
    const val LOOPBACK = "http://127.0.0.1:8080"

    /** What the build was given. Empty in a build that was given nothing. */
    private val injected: String =
        BuildConfig.PEACOCK_LAPTOP_ADDR.trim().trimEnd('/')

    /** The address the app learned at runtime, if it has one. */
    @Volatile
    private var learned: String = ""

    /** Remember the laptop's real address, once the app knows it. */
    fun learn(address: String?) {
        val clean = (address ?: "").trim().trimEnd('/')
        if (clean.isNotBlank()) learned = clean
    }

    /** The best base URL to try: what was learned, else what the build was given, else loopback. */
    fun current(): String =
        learned.ifBlank { injected.ifBlank { LOOPBACK } }

    /** [current] without its scheme, for the settings field that asks for host and port. */
    fun host(): String =
        current()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
            .substringBefore('/')

    /** The pairing token this device was given, so a laptop call can authenticate to the bridge. */
    @Volatile
    private var pairedToken: String = ""

    fun learnToken(token: String?) {
        val clean = (token ?: "").trim()
        if (clean.isNotEmpty()) pairedToken = clean
    }

    fun pairingToken(): String = pairedToken

    /** True when [url] points at the laptop rather than at a public API. */
    fun isLaptop(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.trim().lowercase().trimEnd('/')
        if (u.contains(":8080")) return true
        if (u.contains(".trycloudflare.com")) return true
        if (u.contains(".ts.net")) return true  // the fixed tailnet name
        if (u.contains("peacock-bridge")) return true
        val known = current().lowercase()
        return known.isNotBlank() && u.startsWith(known)
    }
}

/**
 * A laptop address as the laptop publishes it, or null when the line is not one.
 *
 * The topic is a plain log of whatever the laptop wrote: a Cloudflare quick
 * tunnel used to be the only thing it ever published, and it now also writes
 * the fixed tailnet name (https://<machine>.<tailnet>.ts.net). So the test is
 * "an http(s) URL with a host", not one domain, and a line that is prose,
 * empty or malformed is skipped rather than treated as an address.
 */
fun publishedAddress(line: String): String? {
    val text = line.trim()
    if (!text.startsWith("http://") && !text.startsWith("https://")) return null
    val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return null
    if (uri.host.isNullOrBlank()) return null
    return text.trimEnd('/')
}
