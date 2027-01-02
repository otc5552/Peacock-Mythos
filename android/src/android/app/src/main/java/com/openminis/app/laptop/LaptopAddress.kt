package com.openminis.app.laptop

/**
 * Peacock Mythos: one fixed public address only.
 *
 * Older builds learned changing quick-tunnel addresses and kept returning to
 * dead ones after an upgrade. That whole path is gone: saved, published,
 * paired, imported, or deep-linked old addresses are recognised only so they
 * can be replaced with [FIXED], never so they can be called.
 */
object LaptopAddress {

    const val FIXED = "https://desktop-o73us63.tail49a8a8.ts.net"
    const val FIXED_HOST = "desktop-o73us63.tail49a8a8.ts.net"

    /** Kept for source compatibility; it is no longer a callable fallback. */
    const val LOOPBACK = FIXED

    /** Any address offered by old state is discarded. */
    fun learn(address: String?) = Unit

    /** The only address the app may call for Peacock Mythos. */
    fun current(): String = FIXED

    fun host(): String = FIXED_HOST

    fun isFixed(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.trim().lowercase().trimEnd('/')
        return u == FIXED || u.startsWith("$FIXED/")
    }

    /**
     * True for the fixed address and for every retired Peacock address shape
     * that must be migrated away from: quick tunnels, other tailnet names,
     * the old bridge hostname, and the old LAN port form.
     */
    fun isLaptop(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.trim().lowercase().trimEnd('/')
        return isFixed(u) ||
            u.contains(".trycloudflare.com") ||
            u.contains(".ts.net") ||
            u.contains("peacock-bridge") ||
            u.contains(":8080")
    }

    /** Replace a retired Peacock address with [FIXED], preserving only its path. */
    fun sanitize(url: String?): String? {
        if (url.isNullOrBlank()) return url
        if (!isLaptop(url)) return url
        val afterScheme = url.trim().substringAfter("://", "")
        val pathStart = afterScheme.indexOf('/')
        val path = if (pathStart >= 0) afterScheme.substring(pathStart) else ""
        return FIXED + path
    }
}
