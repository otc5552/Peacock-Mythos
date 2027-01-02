package com.openminis.app.data.model

import com.openminis.app.laptop.LaptopAddress

/**
 * Peacock Mythos: the fixed address only.
 *
 * There is no published-address lookup and no quick-tunnel fallback. A saved
 * retired address resolves to [LaptopAddress.FIXED] at call time, so an
 * upgrade cannot strand chat on a dead tunnel while the fixed address works.
 */
object LaptopEndpoint {

    fun isLaptop(url: String?): Boolean = LaptopAddress.isLaptop(url)

    /** Nothing to warm up: the address never changes. */
    fun warmUp() = Unit

    /** Kept for existing call sites; always the fixed address. */
    fun refreshBlocking(): String = LaptopAddress.FIXED

    fun resolve(url: String?): String? = LaptopAddress.sanitize(url)
}
