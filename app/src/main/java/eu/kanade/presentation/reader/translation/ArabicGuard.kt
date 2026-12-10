package eu.kanade.presentation.reader.translation

/**
 * The guard on translated Arabic: literal machine translation produces expressions that are
 * blasphemous or obscene in Arabic, which is not what the reader wants to read. Every line of every
 * backend passes through here before it is drawn.
 *
 * It never drops a line: it rewrites the expression into neutral, respectful wording and the line
 * stays mapped to its bubble. A rewrite that is likely to have changed the meaning marks the line so
 * the debug export can show how often that happens. Add or change wording here only.
 */
object ArabicGuard {
    /** One line after the guard: the text to draw, whether anything changed, and whether it was rough. */
    data class Cleaned(val text: String, val changed: Boolean, val flagged: Boolean)

    private data class Rule(val pattern: Regex, val replacement: String, val heavy: Boolean = false)

    private fun word(text: String) = Regex("(?<![\\p{L}\\p{M}])(?:$text)(?![\\p{L}\\p{M}])")

    private fun phrase(text: String) = Regex(text, RegexOption.IGNORE_CASE)

    /**
     * The reader's own mapping for the word for a deity, applied before any softening: إله / الإله /
     * إلهة / الإلهة become الحاكم and the plural آلهة / الآلهة becomes الحكام, with attached forms
     * following (إلهها، آلهتهم). A leading و / ف / ب / ل / ك stays attached and the rest of the
     * sentence is left alone.
     */
    private val deityPattern = Regex(
        "(?<![\\p{L}\\p{M}])([وفبكل]{0,2})(ا?ل)?(إله|آله)" +
            "(?:ة|تها|تهم|تهن|تهما|تكم|تكن|تنا|ته|ها|هم|هن|هما|كم|كن|نا|ه)?" +
            "(?![\\p{L}\\p{M}])",
    )

    private fun deity(text: String): String = deityPattern.replace(text) { match ->
        val prefix = match.groupValues[1]
        val article = match.groupValues[2]
        val replacement = if (match.groupValues[3] == "آله") "الحكام" else "الحاكم"
        val bare = replacement.removePrefix("ال")
        val lams = prefix.reversed().takeWhile { it == 'ل' }.length
        // Keep the junction with the article or the preposition intact: الإله، لإله، للإله، وللإله.
        when {
            article == "ال" -> prefix + replacement
            article == "ل" -> prefix + "ل" + bare
            lams == 0 -> prefix + replacement
            lams == 1 -> prefix + "ل" + bare
            else -> prefix + bare
        }
    }

    /** Blasphemy: curses built on God, religion or prophets. */
    private val blasphemy = listOf(
        Rule(phrase("(لعنة|لعنات|تبا|تبًا|سحقا|سحقًا)\\s*(الله|الرب)"), "للأسف", heavy = true),
        Rule(phrase("(الله|الرب)\\s*(يلعن|يلعنك|يخرب)"), "للأسف", heavy = true),
        Rule(phrase("(يلعن|لعن)\\s*(الله|دينك|دين|الرب)"), "للأسف", heavy = true),
        Rule(phrase("(الدين|الإسلام|الرب|الله)\\s*(خرافة|كذب|وسخ|زبالة)"), "هذا ليس عدلًا", heavy = true),
        Rule(phrase("(الله|الرب)\\s*(ظالم|كاذب|حقير|ضعيف)"), "هذا ظلم", heavy = true),
        Rule(
            phrase("(النبي|الرسول|محمد|المسيح|عيسى|موسى)\\s*(كاذب|ساحر|مجنون|دجال|خائن)"),
            "هذا الرجل",
            heavy = true,
        ),
        Rule(phrase("يا\\s*(مسيح|يسوع|رب)"), "يا للهول", heavy = true),
        Rule(phrase("خرا\\s*مقدس|قرف\\s*مقدس"), "يا للعجب", heavy = true),
        Rule(phrase("اذهب\\s*إلى\\s*الجحيم|اذهب\\s*الى\\s*الجحيم"), "اغرب عن وجهي"),
        Rule(phrase("ما\\s*هذا\\s*(ال)?جحيم"), "ما هذا؟"),
        Rule(phrase("(ال)?لعنة\\s*عليك"), "ويلك"),
        Rule(word("كافر|كافرة|كفار|زنديق|ملحد"), "ظالم", heavy = true),
    )

    /** Obscenity and the strongest curses that literal translation keeps. */
    private val obscenity = listOf(
        Rule(phrase("ابن\\s*(ال)?(كلبة|زانية|قحبة|شرموطة|حرام)"), "وغد", heavy = true),
        Rule(word("قحبة|شرموطة|عاهرة|بغي"), "وقحة", heavy = true),
        Rule(word("عرص|خول|معرص|ديوث"), "جبان", heavy = true),
        Rule(word("نيك|ينيك|متناك|نياك|منيك"), "أحمق", heavy = true),
        Rule(word("طيز"), "مؤخرة"),
        Rule(word("خرا|خراء|خرة"), "هراء"),
        Rule(word("اللعنة|لعنة"), "للأسف"),
        Rule(word("تبا|تبًا|سحقا|سحقًا"), "للأسف"),
        Rule(word("حقير|وسخ|زبالة"), "دنيء"),
    )

    /**
     * Latin letters inside an Arabic line. A fragment that reads as a name is transliterated into
     * Arabic letters, and anything that is not a word (brackets, pipes, underscores, digits mixed in)
     * is dropped. A line never leaves with Latin, brackets or separators in it.
     */
    private val junk = Regex("[\\[\\](){}|_~\\\\/^<>*#@`\"'\u200e\u200f]+")
    private val latinWord = Regex("[A-Za-z][A-Za-z0-9'.\\-]*")
    private val latinLetter = Regex("[A-Za-z]")

    private val letters = mapOf(
        'a' to "ا", 'b' to "ب", 'c' to "ك", 'd' to "د", 'e' to "ي", 'f' to "ف", 'g' to "غ",
        'h' to "ه", 'i' to "ي", 'j' to "ج", 'k' to "ك", 'l' to "ل", 'm' to "م", 'n' to "ن",
        'o' to "و", 'p' to "ب", 'q' to "ق", 'r' to "ر", 's' to "س", 't' to "ت", 'u' to "و",
        'v' to "ف", 'w' to "و", 'x' to "كس", 'y' to "ي", 'z' to "ز",
    )

    private fun transliterate(word: String): String {
        val lower = word.lowercase()
        val out = StringBuilder()
        var i = 0
        while (i < lower.length) {
            val two = if (i + 1 < lower.length) lower.substring(i, i + 2) else ""
            val pair = when (two) {
                "sh" -> "ش"
                "ch" -> "تش"
                "th" -> "ث"
                "kh" -> "خ"
                "gh" -> "غ"
                "ph" -> "ف"
                "oo" -> "و"
                "ee" -> "ي"
                "ou" -> "او"
                "ck" -> "ك"
                "qu" -> "كو"
                "ll" -> "ل"
                "mm" -> "م"
                "nn" -> "ن"
                "tt" -> "ت"
                "ss" -> "س"
                else -> null
            }
            if (pair != null) {
                out.append(pair)
                i += 2
                continue
            }
            out.append(letters[lower[i]] ?: "")
            i++
        }
        return out.toString()
    }

    /** Latin out of a finished Arabic line: names transliterated, the rest dropped. */
    private fun latinIn(text: String): String {
        val withoutJunk = junk.replace(text, " ")
        val converted = latinWord.replace(withoutJunk) { match ->
            val word = match.value
            // Digits inside a fragment mean it is OCR noise, not a name.
            if (word.any { it.isDigit() } || word.count { it.isLetter() } < 2) " " else " ${transliterate(word)} "
        }
        return latinLetter.replace(converted, " ")
            .replace(Regex(" {2,}"), " ")
            .replace(Regex("\\s+([،.!؟])")) { it.groupValues[1] }
            .trim()
    }

    private val rules = blasphemy + obscenity

    /** Anything still matching after the rules ran means the line is marked, not dropped. */
    private val residual = listOf(
        phrase("لعنة\\s*الله"),
        phrase("ابن\\s*(ال)?(كلبة|زانية|حرام)"),
        word("قحبة|شرموطة|نيك|متناك"),
    )

    fun clean(text: String): Cleaned {
        val afterDeity = deity(text)
        var out = afterDeity
        var changed = afterDeity != text
        var flagged = false
        for (rule in rules) {
            if (rule.pattern.containsMatchIn(out)) {
                out = rule.pattern.replace(out, rule.replacement)
                changed = true
                if (rule.heavy) flagged = true
            }
        }
        if (latinLetter.containsMatchIn(out) || junk.containsMatchIn(out)) {
            val withoutLatin = latinIn(out)
            if (withoutLatin != out) {
                out = withoutLatin
                changed = true
            }
        }
        if (residual.any { it.containsMatchIn(out) }) flagged = true
        val cleaned = out.trim()
        // A line is never emptied: an empty reply would put nothing in the bubble at all.
        return if (cleaned.isEmpty()) Cleaned(text.trim(), changed, flagged) else Cleaned(cleaned, changed, flagged)
    }
}
