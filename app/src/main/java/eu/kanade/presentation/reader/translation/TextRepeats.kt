package eu.kanade.presentation.reader.translation

/**
 * A line said twice is a bug, not emphasis.
 *
 * The recogniser often reads one balloon twice, from two overlapping tiles or with a slightly
 * different reading the second time, and the two readings end up joined into one unit. The engine
 * can also hand a clause back twice in one reply. Both read as a stutter on the page, so a repeat is
 * collapsed here: only verbatim repeats of three words or more, compared without diacritics,
 * punctuation or case, so a line that merely echoes a word is left alone.
 */
object TextRepeats {
    /** The comparison form: no diacritics, no punctuation, no case, single spaces. */
    fun normalise(text: String): String {
        // A conjunction glued to the front is not part of the word for comparison: "وهذا" and
        // "هذا" are the same word said twice when a balloon is read twice.

        val builder = StringBuilder(text.length)
        for (c in text) {
            when {
                c in '\u064B'..'\u065F' || c == '\u0670' || c == '\u0640' -> Unit
                c.isLetterOrDigit() -> builder.append(c.lowercaseChar())
                else -> builder.append(' ')
            }
        }
        val words = builder.toString().trim().replace(Regex(" {2,}"), " ").split(' ')
        return words.joinToString(" ") { word ->
            val bare = if (word.length > 3 && (word[0] == 'و' || word[0] == 'ف')) word.substring(1) else word
            bare
        }
    }

    /**
     * Whether [candidate] is another reading of [host]: its whole text sits inside the host's, or
     * most of its words are the host's words in the same order. A short block with its own words —
     * a one-word balloon — is never a duplicate.
     */
    fun isDuplicate(host: String, candidate: String): Boolean {
        val a = normalise(host)
        val b = normalise(candidate)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b || a.contains(b)) return true
        val hostWords = a.split(' ')
        val words = b.split(' ')
        if (words.size < 3) return false
        var at = 0
        var hits = 0
        for (word in words) {
            var found = -1
            for (index in at until hostWords.size) {
                if (hostWords[index] == word) {
                    found = index
                    break
                }
            }
            if (found >= 0) {
                hits++
                at = found + 1
            }
        }
        return hits >= 0.85f * words.size
    }

    /**
     * The text with any verbatim repeat removed: a sentence said twice, or a run of three or more
     * words that appears immediately after itself. Runs are tried longest first, so a repeated
     * clause goes whole rather than word by word.
     */
    fun collapse(text: String): String {
        if (text.isBlank()) return text
        var words = text.trim().split(Regex("\\s+")).toMutableList()
        var keys = words.map { normalise(it) }.toMutableList()
        var changed = true
        var guard = 0
        while (changed && guard++ < 24) {
            changed = false
            val longest = minOf(12, words.size / 2)
            for (length in longest downTo 2) {
                val start = firstRepeat(keys, length)
                if (start >= 0) {
                    words = (words.subList(0, start + length) + words.subList(start + 2 * length, words.size))
                        .toMutableList()
                    keys = words.map { normalise(it) }.toMutableList()
                    changed = true
                    break
                }
            }
        }
        return words.joinToString(" ")
    }

    /** The start of the first run of [length] words that repeats immediately after itself. */
    private fun firstRepeat(keys: List<String>, length: Int): Int {
        if (keys.size < 2 * length) return -1
        for (start in 0..keys.size - 2 * length) {
            var same = true
            for (offset in 0 until length) {
                val left = keys[start + offset]
                // Two words repeated back to back is only a stutter when they are real words: "لا لا"
                // and "ما ما" are how people shout, not a duplicate. A longer run may contain short
                // words, since a whole sentence carries them.
                val tooShort = length == 2 && left.length < 3
                if (left.isEmpty() || tooShort || left != keys[start + length + offset]) {
                    same = false
                    break
                }
            }
            if (same) return start
        }
        return -1
    }
}
