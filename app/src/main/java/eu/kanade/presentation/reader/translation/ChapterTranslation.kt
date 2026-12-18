package eu.kanade.presentation.reader.translation

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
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
 * The translated pages of a chapter, drawn and on disk, so a chapter he has already read opens with
 * its Arabic already in place. This is only the drawing: the key carries every setting that changes
 * the look, so a change of lettering is a redraw. The text itself is in [TranslationTextStore], so
 * that redraw costs nothing.
 */
object TranslationStore {
    // RULE, do not skip it: every build that changes how text is assembled, translated or drawn
    // bumps this version (and TranslationTextStore's, and TranslationSettings.CACHE_VERSION) in the
    // same commit. Anything an older build stored is then treated as absent and the page is
    // translated again by the new pipeline. Without the bump a real fix is invisible on every page
    // the reader has already opened, and it reads as if nothing changed.
    private const val VERSION = 10

    fun imageKey(look: TranslationLook, engine: TranslationEngine): String =
        "$VERSION-${look.font.name}-${look.colour.name}-${look.sizePercent}-${look.letterCase.name}-" +
            "${look.quality}-${look.fill.name}-${engine.name}" + instructionsKey(look)

    private fun dir(context: Context): File = File(context.cacheDir, "translated").apply { mkdirs() }

    private fun fileFor(context: Context, chapterUrl: String, index: Int, key: String): File =
        File(dir(context), "${chapterUrl.hashCode()}-$index-${key.hashCode()}.png")

    fun load(context: Context, chapterUrl: String, index: Int, key: String): ByteArray? =
        runCatching { fileFor(context, chapterUrl, index, key).takeIf { it.exists() }?.readBytes() }.getOrNull()

    fun save(context: Context, chapterUrl: String, index: Int, key: String, bytes: ByteArray) {
        runCatching { fileFor(context, chapterUrl, index, key).writeBytes(bytes) }
    }

    /**
     * Drops the drawn image of one page and keeps its text, so the next draw costs no request. A
     * correction he makes has to reach the page he is looking at, and that page's image is already
     * on disk.
     */
    fun invalidate(context: Context, chapterUrl: String, index: Int) {
        runCatching {
            val prefix = "${chapterUrl.hashCode()}-$index-"
            dir(context).listFiles()?.forEach { file ->
                if (file.name.startsWith(prefix)) file.delete()
            }
        }
    }

    fun clear(context: Context) {
        runCatching { dir(context).deleteRecursively() }
        TranslationTextStore.clear(context)
    }

    /** Whether a provider message is the provider asking us to slow down rather than a real failure. */
    fun isRateLimited(error: String): Boolean {
        val lower = error.lowercase()
        return "429" in lower || "quota" in lower || "resource_exhausted" in lower ||
            "rate" in lower || "too many" in lower || "حد الطلبات" in error
    }
}

/**
 * His own instruction is part of what a page's Arabic is made of, so a change to it must miss the
 * cache instead of showing text that was made under the old instruction. Nothing is added when the
 * field is empty, so a reader who never touches it keeps every page he already has.
 */
fun instructionsKey(look: TranslationLook): String =
    if (look.instructions.isBlank()) "" else "-i${look.instructions.trim().hashCode()}"

/**
 * The recognised and translated text of one page, on disk, keyed only by what changes the text: the
 * engine, the reading dial and the source language. The lettering is deliberately not in this key,
 * so changing the font, the colour, the size, the case or the fill redraws the page from here and
 * costs no request. A page whose drawing cache misses but whose text is here is never paid for
 * twice.
 */
object TranslationTextStore {
    // Same reason as TranslationStore: text stored by an older build must never be drawn again.
    private const val VERSION = 10

    fun textKey(look: TranslationLook, engine: TranslationEngine): String =
        "$VERSION-${engine.name}-${if (look.careful) "careful" else "fast"}-${look.fromLanguage}" +
            instructionsKey(look)

    private fun dir(context: Context): File = File(context.cacheDir, "translated-text").apply { mkdirs() }

    private fun fileFor(context: Context, chapterUrl: String, index: Int, key: String): File =
        File(dir(context), "${chapterUrl.hashCode()}-$index-${key.hashCode()}.json")

    fun load(context: Context, chapterUrl: String, index: Int, key: String): List<TranslatedBlock>? =
        runCatching {
            val file = fileFor(context, chapterUrl, index, key)
            if (!file.exists()) return null
            val array = JSONArray(file.readText())
            val blocks = ArrayList<TranslatedBlock>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val text = item.optString("text")
                if (text.isBlank()) continue
                blocks += TranslatedBlock(
                    text = text,
                    left = item.optDouble("left").toFloat(),
                    top = item.optDouble("top").toFloat(),
                    right = item.optDouble("right").toFloat(),
                    bottom = item.optDouble("bottom").toFloat(),
                )
            }
            blocks.takeIf { it.isNotEmpty() }
        }.getOrNull()

    fun save(context: Context, chapterUrl: String, index: Int, key: String, blocks: List<TranslatedBlock>) {
        runCatching {
            val array = JSONArray()
            for (block in blocks) {
                array.put(
                    JSONObject()
                        .put("text", block.text)
                        .put("left", block.left.toDouble())
                        .put("top", block.top.toDouble())
                        .put("right", block.right.toDouble())
                        .put("bottom", block.bottom.toDouble()),
                )
            }
            fileFor(context, chapterUrl, index, key).writeText(array.toString())
        }
    }

    fun clear(context: Context) {
        runCatching { dir(context).deleteRecursively() }
    }
}
