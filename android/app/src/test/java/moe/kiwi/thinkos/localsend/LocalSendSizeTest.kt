package moe.kiwi.thinkos.localsend

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSendSizeTest {
    @Test fun smallAndRoundSizes() {
        assertEquals("0 B", LocalSendSize.format(0))
        assertEquals("0 B", LocalSendSize.format(-5))
        assertEquals("1 B", LocalSendSize.format(1))
        assertEquals("999 B", LocalSendSize.format(999))
        assertEquals("1 KB", LocalSendSize.format(1000))
        assertEquals("1.2 KB", LocalSendSize.format(1234))
        assertEquals("12.3 KB", LocalSendSize.format(12_345))
        assertEquals("123 KB", LocalSendSize.format(123_456))
        assertEquals("31.5 MB", LocalSendSize.format(31_457_280))
        assertEquals("4.3 GB", LocalSendSize.format(4_294_967_296L))
    }

    @Test fun noDotZeroAndNoThousandOfAUnit() {
        assertEquals("12 MB", LocalSendSize.format(12_000_000))
        assertEquals("10 KB", LocalSendSize.format(10_020))
        // Rounding up must roll over to the next unit instead of printing 1000 KB.
        assertEquals("1 MB", LocalSendSize.format(999_500))
        assertEquals("999 KB", LocalSendSize.format(999_499))
        assertEquals("1 GB", LocalSendSize.format(999_500_000))
        assertEquals("1000 GB", LocalSendSize.format(1_000_000_000_000L))
        assertEquals("9.9 KB", LocalSendSize.format(9_949))
        assertEquals("10 KB", LocalSendSize.format(9_950))
    }

    @Test fun progressWritesTheUnitOnceAndUsesTheUnitOfTheTotal() {
        assertEquals("12.4 / 31.5 MB", LocalSendSize.progress(12_400_000, 31_457_280))
        assertEquals("0 / 1.2 KB", LocalSendSize.progress(0, 1234))
        assertEquals("0.5 / 31.5 MB", LocalSendSize.progress(500_000, 31_457_280))
        assertEquals("31.5 / 31.5 MB", LocalSendSize.progress(31_457_280, 31_457_280))
        // More than the total (a race at the end) is shown as the total, never above it.
        assertEquals("31.5 / 31.5 MB", LocalSendSize.progress(40_000_000, 31_457_280))
    }

    @Test fun theSameTextInEveryLanguage() {
        val saved = Locale.getDefault()
        try {
            for (tag in listOf("zh-CN", "ar", "hi", "bn", "ur", "fr", "ru")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertEquals(tag, "31.5 MB", LocalSendSize.format(31_457_280))
                assertEquals(tag, "12.4 / 31.5 MB", LocalSendSize.progress(12_400_000, 31_457_280))
            }
        } finally { Locale.setDefault(saved) }
        val text = LocalSendSize.format(1234)
        assertTrue(text.all { it.code < 128 })
        assertFalse(text.contains("字节"))
    }
}
