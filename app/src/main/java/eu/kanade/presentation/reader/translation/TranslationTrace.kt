package eu.kanade.presentation.reader.translation

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the reader thinks is true about translation, newest first: every page change, why a page was
 * skipped, what the auto pass did, and whether the page turn was armed. The panel behind a long
 * press on the translate button reads it, so "it does nothing" can be answered with facts.
 */
object TranslationTrace {
    private const val MAX_LINES = 120

    private val lines = ArrayDeque<String>()

    @Volatile
    var pageChanges: Int = 0
        private set

    @Volatile
    var lastAutoOutcome: String = "لسه مفيش"
        private set

    fun pageChange() {
        pageChanges++
    }

    fun auto(message: String) {
        lastAutoOutcome = message
        add("تلقائي: $message")
    }

    fun add(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(lines) {
            lines.addFirst("$stamp  $message")
            while (lines.size > MAX_LINES) lines.removeLast()
        }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun reset() {
        synchronized(lines) { lines.clear() }
        pageChanges = 0
        lastAutoOutcome = "لسه مفيش"
    }
}
