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
    fun `the reader's own deity mapping replaces the word and keeps the grammar`() {
        assertEquals("الحاكم", ArabicGuard.clean("إله").text)
        assertEquals("الحاكم", ArabicGuard.clean("الإله").text)
        assertEquals("الحاكم", ArabicGuard.clean("إلهة").text)
        assertEquals("الحاكم", ArabicGuard.clean("الإلهة").text)
        assertEquals("الحاكم", ArabicGuard.clean("إلهها").text)
        assertEquals("الحكام", ArabicGuard.clean("آلهة").text)
        assertEquals("الحكام", ArabicGuard.clean("الآلهة").text)
        assertEquals("الحكام", ArabicGuard.clean("آلهتهم").text)
        assertEquals("والحاكم قال ذلك", ArabicGuard.clean("وإله قال ذلك").text)
        assertEquals("بالحكام", ArabicGuard.clean("بآلهة").text)
        assertEquals("سجد للحاكم", ArabicGuard.clean("سجد للإله").text)
        assertEquals("للحاكم", ArabicGuard.clean("للإله").text)
        assertEquals("وللحاكم", ArabicGuard.clean("وللإله").text)
        assertEquals("والحاكم قال", ArabicGuard.clean("والإله قال").text)
        // The adjective (divine) and the exclamation (my God) are a different word and stay.
        assertEquals("قرار إلهي", ArabicGuard.clean("قرار إلهي").text)
        assertEquals("يا إلهي!", ArabicGuard.clean("يا إلهي!").text)
    }

    @Test
    fun `latin fragments inside an Arabic line are transliterated and the junk is dropped`() {
        val line = "هؤلاء الرجال هم TWINW MOON] DEACON أعلى مرتبة من يان من قبل!"
        val cleaned = ArabicGuard.clean(line)
        assertTrue(cleaned.changed)
        assertFalse(cleaned.text.contains("["))
        assertFalse(cleaned.text.contains("]"))
        assertFalse(Regex("[A-Za-z]").containsMatchIn(cleaned.text))
        assertTrue(cleaned.text.contains("مون"))
        assertTrue(cleaned.text.contains("دياكون"))
        assertTrue(cleaned.text.contains("هؤلاء الرجال هم"))
    }

    @Test
    fun `a fragment with digits or separators is dropped, not transliterated`() {
        val cleaned = ArabicGuard.clean("هذا الرجل من [S-RANK] | X_9")
        assertFalse(Regex("[A-Za-z]").containsMatchIn(cleaned.text))
        assertFalse(cleaned.text.contains("|"))
        assertTrue(cleaned.text.startsWith("هذا الرجل من"))
        assertTrue(cleaned.text.contains("رانك"))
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
