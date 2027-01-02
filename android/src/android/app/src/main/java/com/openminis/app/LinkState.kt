package com.openminis.app

/** Pure logic of the connection card, free of Android classes so it can be unit tested. */
object LinkState {
    /** 10s while connected; 2, 4, 8, 16 then 30s while retrying. */
    fun nextDelayMs(failures: Int): Long =
        if (failures <= 0) 10_000L else minOf(30_000L, 2_000L shl minOf(failures - 1, 4))

    fun title(owner: Boolean?, failures: Int): String = when {
        owner == true -> "متصل · وضع المالك شغال"
        owner == false -> "متصل · الموافقات مطلوبة"
        failures == 0 -> "بنتأكد من الاتصال…"
        else -> "مش متصل · بنحاول تاني"
    }

    fun ownerError(raw: String): String = when {
        "wrong PIN" in raw -> "رمز المالك غلط"
        "too many" in raw -> "محاولات غلط كتير، استنى ربع ساعة"
        "stale" in raw -> "الطلب قِدم، جرّب تاني"
        "no owner PIN" in raw -> "لسه مفيش رمز مالك متظبط"
        "paired phone" in raw -> "التفعيل من الموبايل المقترن بس"
        else -> "مانفعش، راجع الاتصال وجرّب تاني"
    }
}
