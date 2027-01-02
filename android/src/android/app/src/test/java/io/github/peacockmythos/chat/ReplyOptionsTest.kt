package io.github.peacockmythos.chat

import io.github.peacockmythos.ui.chat.ReplyOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyOptionsTest {

    @Test fun parsesTwoArabicOptions() {
        val content = "أجدول المنشورات؟\n[[options: وافق وجدول | عدّل النصوص الأول]]"
        assertEquals(listOf("وافق وجدول", "عدّل النصوص الأول"), ReplyOptions.parse(content))
    }

    @Test fun stripRemovesMarkerFromRenderedText() {
        val content = "أجدول المنشورات؟\n[[options: وافق | عدّل]]"
        assertEquals("أجدول المنشورات؟", ReplyOptions.strip(content))
    }

    @Test fun singleOptionIsNotAChoice() {
        assertTrue(ReplyOptions.parse("تمام [[options: وافق]]").isEmpty())
    }

    @Test fun noMarkerNoOptions() {
        assertTrue(ReplyOptions.parse("إجابة عادية").isEmpty())
    }

    @Test fun capsAtFourOptions() {
        val content = "[[options: أ | ب | ج | د | هـ]]"
        assertEquals(4, ReplyOptions.parse(content).size)
    }
}
