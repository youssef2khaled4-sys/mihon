package eu.kanade.presentation.reader.translation

import android.content.Context
import java.io.File

/** How far the background pass over one chapter has got. Never blocks the reader. */
data class ChapterPassState(
    val chapterUrl: String,
    val title: String,
    val total: Int,
    val done: Int,
    val failed: Int,
    val running: Boolean,
    val note: String? = null,
)

/**
 * The translated pages of a chapter, on disk, so a chapter is never paid for twice and a chapter he
 * has already read opens with its Arabic already in place. The key carries every setting that
 * changes the drawing, so changing the lettering redraws instead of showing the old look.
 */
object TranslationStore {
    private const val VERSION = 1

    fun settingsKey(look: TranslationLook, engine: TranslationEngine): String =
        "$VERSION-${look.font.name}-${look.colour.name}-${look.sizePercent}-${look.letterCase.name}-" +
            "${look.quality}-${look.fill.name}-${engine.name}"

    private fun dir(context: Context): File = File(context.cacheDir, "translated").apply { mkdirs() }

    private fun fileFor(context: Context, chapterUrl: String, index: Int, key: String): File =
        File(dir(context), "${chapterUrl.hashCode()}-$index-${key.hashCode()}.png")

    fun load(context: Context, chapterUrl: String, index: Int, key: String): ByteArray? =
        runCatching { fileFor(context, chapterUrl, index, key).takeIf { it.exists() }?.readBytes() }.getOrNull()

    fun save(context: Context, chapterUrl: String, index: Int, key: String, bytes: ByteArray) {
        runCatching { fileFor(context, chapterUrl, index, key).writeBytes(bytes) }
    }

    fun clear(context: Context) {
        runCatching { dir(context).deleteRecursively() }
    }

    /** Whether a provider message is the provider asking us to slow down rather than a real failure. */
    fun isRateLimited(error: String): Boolean {
        val lower = error.lowercase()
        return "429" in lower || "quota" in lower || "resource_exhausted" in lower ||
            "rate" in lower || "too many" in lower
    }
}
