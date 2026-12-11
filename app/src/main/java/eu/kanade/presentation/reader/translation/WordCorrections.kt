package eu.kanade.presentation.reader.translation

import android.content.Context

/**
 * His own corrections, applied to every translated page after it is translated.
 *
 * The reader taps a word inside a translated balloon and types what it should say; that pair is
 * remembered here and applied to every page after it. It is a reader gesture, not a settings screen:
 * the only way in is the tap, and the only thing stored is a pair of words.
 *
 * The store is the app's own preferences, so it survives updates with the rest of his data. It is
 * applied after [ArabicGuard] and before anything is drawn or cached, so a corrected word is what he
 * sees and what the chapter cache keeps.
 */
object WordCorrections {
    private const val PREFS = "translation_corrections"
    private const val PREF_PAIRS = "pairs"

    /** What a pair is stored as: the word as it came out, then what it should say. */
    private const val SEPARATOR = "\u0000"

    @Volatile
    private var cached: List<Pair<String, String>>? = null

    fun init(context: Context) {
        if (cached == null) load(context)
    }

    fun pairs(context: Context): List<Pair<String, String>> = load(context)

    /** Remembers one correction. A second correction for the same word replaces the first. */
    fun remember(context: Context, wrong: String, right: String) {
        val from = wrong.trim()
        val to = right.trim()
        if (from.isEmpty() || to.isEmpty() || from == to) return
        val kept = load(context).filterNot { it.first == from } + (from to to)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(PREF_PAIRS, kept.map { it.first + SEPARATOR + it.second }.toSet())
            .apply()
        cached = kept
    }

    fun forget(context: Context, wrong: String) {
        val kept = load(context).filterNot { it.first == wrong.trim() }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(PREF_PAIRS, kept.map { it.first + SEPARATOR + it.second }.toSet())
            .apply()
        cached = kept
    }

    private fun load(context: Context): List<Pair<String, String>> {
        cached?.let { return it }
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(PREF_PAIRS, emptySet())
            .orEmpty()
        val pairs = stored.mapNotNull { entry ->
            val at = entry.indexOf(SEPARATOR)
            if (at <= 0) null else entry.substring(0, at) to entry.substring(at + 1)
        }.sortedByDescending { it.first.length }
        cached = pairs
        return pairs
    }

    /**
     * His corrections applied to a finished Arabic line. Whole words only, so a correction for one
     * word never reaches inside another, and longer phrases are tried before shorter ones.
     */
    fun apply(text: String): String {
        val pairs = cached ?: return text
        if (pairs.isEmpty() || text.isEmpty()) return text
        var out = text
        for ((wrong, right) in pairs) {
            if (!out.contains(wrong)) continue
            out = out.replace(Regex("(?<![\\p{L}\\p{M}])${Regex.escape(wrong)}(?![\\p{L}\\p{M}])"), right)
        }
        return out
    }
}
