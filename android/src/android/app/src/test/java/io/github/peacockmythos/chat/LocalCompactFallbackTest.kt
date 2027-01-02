package io.github.peacockmythos.chat

import com.openminis.app.data.model.LLMMessage
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCompactFallbackTest {
    @Test
    fun keepsRequestsDecisionsIdentifiersAndPreviousSummary() {
        val messages = listOf(
            LLMMessage(LLMMessage.Role.USER, "ابنِ تطبيق حصة https://example.com/x"),
            LLMMessage(LLMMessage.Role.ASSISTANT, "تمام، قررنا استخدام Paymob"),
            LLMMessage(LLMMessage.Role.USER, "لازم الدفع يبقى تلقائي v1.0.460"),
        )
        val summary = LocalCompactFallback.summarize(messages, "ملخص سابق مهم", "المهمة الحالية")
        assertTrue(summary.contains("ملخص سابق مهم"))
        assertTrue(summary.contains("https://example.com/x"))
        assertTrue(summary.contains("Paymob"))
        assertTrue(summary.contains("v1.0.460"))
        assertTrue(summary.length <= LocalCompactFallback.MAX_CHARS)
    }

    @Test
    fun decisionAtEndOfLongMessageAndNewestIdentifierSurvive() {
        val filler = "كلام طويل ".repeat(120)
        val messages = (1..60).map {
            LLMMessage(LLMMessage.Role.USER, "ملف file$it.kt")
        } + LLMMessage(
            LLMMessage.Role.ASSISTANT,
            filler + "قررنا نهائيًا: ممنوع الحذف دون موافقة",
        ) + LLMMessage(LLMMessage.Role.USER, "آخر طلب: كمّل من هنا")
        val summary = LocalCompactFallback.summarize(messages, null, null)
        assertTrue(summary, summary.contains("ممنوع الحذف دون موافقة"))
        // Newest identifiers win the cap, oldest fall off.
        assertTrue(summary, summary.contains("file60.kt"))
        assertTrue(summary, summary.contains("آخر طلب"))
        assertTrue(summary.length <= LocalCompactFallback.MAX_CHARS)
    }

    @Test
    fun boundedOnHugeHistory() {
        val messages = (1..500).map {
            LLMMessage(LLMMessage.Role.USER, "طلب رقم $it " + "كلام ".repeat(200))
        }
        val summary = LocalCompactFallback.summarize(messages, null, null)
        assertTrue(summary.isNotEmpty())
        assertTrue(summary.length <= LocalCompactFallback.MAX_CHARS)
    }
}
