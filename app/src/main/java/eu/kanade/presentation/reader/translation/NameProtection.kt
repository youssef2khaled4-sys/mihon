package eu.kanade.presentation.reader.translation

/**
 * Proper nouns, kept out of the translator's way.
 *
 * The free online engine takes no instructions, so a name like "Shamas" is read as an ordinary word
 * and comes back as "الشماسة". Nothing can tell it otherwise, so the name is hidden before the text
 * leaves the device and put back afterwards, exactly as it was written in the source.
 *
 * The signal is repetition: a capitalised word that appears more than once on the page, with at
 * least one of those appearances in the middle of a sentence, is a name. A page with no repeated
 * capital leaves the text untouched, so nothing changes on pages that have no names to protect.
 *
 * The placeholder is Arabic-Indic digits: Google passes them through, and so does [ArabicGuard],
 * which leaves a line with no Latin letters in it alone. The Latin name is therefore put back after
 * the guard runs, which is what keeps it Latin.
 */
object NameProtection {
    /** A word that could be a name: a capital and at least two letters after it. */
    private val candidate = Regex("\\b[A-Z][a-z]{2,}\\b")

    /**
     * Words that start a sentence or a line of dialogue far more often than they name anyone. Kept
     * short on purpose: everything here is a word that would otherwise be protected on a page that
     * happens to repeat it.
     */
    private val common = setOf(
        "The", "And", "But", "For", "Nor", "Yet", "You", "Your", "Yours", "What", "When", "Where",
        "Which", "While", "Who", "Whom", "Why", "How", "This", "That", "These", "Those", "There",
        "Then", "Than", "They", "Them", "Their", "Theirs", "She", "His", "Her", "Hers", "Him",
        "Not", "Now", "Yes", "Oh", "Ah", "Hey", "Huh", "Hmm", "Wait", "Well", "Just", "Even",
        "Only", "Still", "From", "With", "Into", "Onto", "Over", "Under", "After", "Before",
        "Because", "Since", "Would", "Could", "Should", "Will", "Shall", "Have", "Has", "Had",
        "Was", "Were", "Are", "Been", "Being", "Does", "Did", "Done", "Also", "Very", "Too",
        "All", "Any", "Some", "One", "Two", "Three", "First", "Last", "Next", "Every", "Each",
        "Both", "More", "Most", "Much", "Many", "Such", "Same", "Other", "Another", "However",
        "Though", "Although", "Anyway", "Really", "Maybe", "Perhaps", "Okay", "Alright", "Please",
        "Thanks", "Thank", "Sorry", "God", "Lord", "King", "Queen", "Prince", "Princess", "Sir",
        "Madam", "Master", "Mister", "Missus", "Miss", "Moon", "Sun", "Star", "Stars", "Blood",
        "Sword", "Magic", "Heaven", "Hell", "Death", "Life", "Time", "Night", "Day", "World",
    )

    /** The names this page hides, in the order they were found, with their placeholders. */
    class Page internal constructor(private val hidden: List<Pair<String, String>>) {
        val names: List<String> get() = hidden.map { it.first }

        fun hide(text: String): String {
            var out = text
            for ((name, placeholder) in hidden) {
                out = out.replace(Regex("\\b${Regex.escape(name)}\\b"), placeholder)
            }
            return out
        }

        /**
         * Puts the names back. A name whose Arabic form is already known comes back in Arabic; one
         * still unknown stays as the source wrote it until the names request answers, so a page is
         * never held up waiting for it.
         */
        fun show(text: String): String {
            var out = text
            for ((name, placeholder) in hidden) {
                out = out.replace(placeholder, NameTransliteration.arabic(name) ?: name)
            }
            return out
        }
    }

    private val nothing = Page(emptyList())

    /** The names on this page, decided from the whole page at once, not from one bubble. */
    fun of(lines: List<String>): Page {
        val counts = HashMap<String, Int>()
        val midSentence = HashSet<String>()
        for (line in lines) {
            for (match in candidate.findAll(line)) {
                val name = match.value
                counts[name] = (counts[name] ?: 0) + 1
                if (!startsSentence(line, match.range.first)) midSentence += name
            }
        }
        val picked = counts.entries
            .filter { it.value >= 2 && it.key !in common && it.key in midSentence }
            .map { it.key }
            .sortedByDescending { it.length }
            .take(20)
        if (picked.isEmpty()) return nothing
        return Page(picked.mapIndexed { index, name -> name to placeholder(index) })
    }

    /** True when nothing before [at] on this line ends a sentence, so the word is mid-sentence. */
    private fun startsSentence(line: String, at: Int): Boolean {
        var index = at - 1
        while (index >= 0) {
            val c = line[index]
            if (c.isWhitespace()) {
                index--
                continue
            }
            return c in ".!?…:;\"'”’)]-—"
        }
        return true
    }

    /** ٠١٠, ٠٢٠ … — digits Google leaves alone and the guard does not touch. */
    private fun placeholder(index: Int): String {
        val digits = (index + 1).toString().map { '٠' + (it - '0') }.joinToString("")
        return "٠" + digits + "٠"
    }
}
