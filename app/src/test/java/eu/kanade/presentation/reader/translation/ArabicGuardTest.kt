package eu.kanade.presentation.reader.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArabicGuardTest {
    @Test
    fun `curses built on God are rewritten`() {
        val cleaned = ArabicGuard.clean("لعنة الله عليك")
        assertTrue(cleaned.changed)
        assertFalse(cleaned.text.contains("لعنة الله"))
        assertTrue(cleaned.text.isNotBlank())
    }

    @Test
    fun `religious insult that cannot be kept is rewritten and flagged`() {
        val cleaned = ArabicGuard.clean("الله ظالم")
        assertTrue(cleaned.changed)
        assertTrue(cleaned.flagged)
        assertEquals("هذا ظلم", cleaned.text)
    }

    @Test
    fun `sexual and family obscenity is replaced`() {
        assertEquals("وغد", ArabicGuard.clean("ابن الكلبة").text)
        assertTrue(ArabicGuard.clean("يا قحبة").text.contains("وقحة"))
    }

    @Test
    fun `a line is never emptied`() {
        val cleaned = ArabicGuard.clean("اللعنة")
        assertTrue(cleaned.text.isNotBlank())
        assertTrue(cleaned.changed)
    }

    @Test
    fun `ordinary dialogue is left alone`() {
        val line = "هذا الرجل في الرداء الأسود. إنه مع جماعة القمر الأحمر!"
        val cleaned = ArabicGuard.clean(line)
        assertFalse(cleaned.changed)
        assertEquals(line, cleaned.text)
    }

    @Test
    fun `names that contain a blocked fragment are not touched`() {
        val line = "نيكولاس وصل الآن"
        val cleaned = ArabicGuard.clean(line)
        assertFalse(cleaned.changed)
        assertEquals(line, cleaned.text)
    }

    @Test
    fun `insults that keep the meaning are not flagged`() {
        val cleaned = ArabicGuard.clean("يا وقح")
        assertFalse(cleaned.changed)
    }
}
