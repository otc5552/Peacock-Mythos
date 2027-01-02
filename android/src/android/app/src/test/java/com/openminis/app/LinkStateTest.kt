package com.openminis.app

import org.junit.Assert.assertEquals
import org.junit.Test

class LinkStateTest {
    @Test fun retryBacksOffAndCaps() {
        assertEquals(
            listOf(10_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
            listOf(0, 1, 2, 3, 4, 5, 500).map { LinkState.nextDelayMs(it) },
        )
    }

    @Test fun titleFollowsState() {
        assertEquals("متصل · وضع المالك شغال", LinkState.title(true, 0))
        assertEquals("متصل · الموافقات مطلوبة", LinkState.title(false, 0))
        assertEquals("مش متصل · بنحاول تاني", LinkState.title(null, 2))
    }

    @Test fun serverErrorsBecomeArabic() {
        assertEquals("رمز المالك غلط", LinkState.ownerError("wrong PIN"))
        assertEquals("لسه مفيش رمز مالك متظبط",
            LinkState.ownerError("no owner PIN: run set_owner_pin.py, then restart the bridge"))
        assertEquals("مانفعش، راجع الاتصال وجرّب تاني", LinkState.ownerError("HTTP 500"))
    }
}
