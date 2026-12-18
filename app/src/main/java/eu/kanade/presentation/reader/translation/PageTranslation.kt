package eu.kanade.presentation.reader.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.google.mlkit.vision.text.Text as MlKitText

/** One translated bubble: Arabic text plus its box, as fractions of the page (0..1). */
data class TranslatedBlock(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** What the recogniser read for this bubble, before translation: shown in the correction sheet. */
    val source: String = "",
)

/**
 * On-device translation of a reader page: ML Kit text recognition, then ML Kit translation to
 * Arabic, then the Arabic drawn back over the page in the place of the original text. No provider
 * key, no server. Each translation model downloads once, the first time it is used.
 */
object PageTranslator {

    /** One recogniser per script, each tagged with the ML Kit translation source language it implies. */
    private class Recognizer(val language: String, val client: TextRecognizer)

    private val recognizers: List<Recognizer> by lazy {
        listOf(
            Recognizer(TranslateLanguage.ENGLISH, TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)),
            Recognizer(
                TranslateLanguage.JAPANESE,
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()),
            ),
            Recognizer(
                TranslateLanguage.CHINESE,
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()),
            ),
            Recognizer(
                TranslateLanguage.KOREAN,
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()),
            ),
        )
    }

    private val translators = HashMap<String, com.google.mlkit.nl.translate.Translator>()

    private fun translatorFor(language: String): com.google.mlkit.nl.translate.Translator = translators.getOrPut(
        language,
    ) {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(language)
                .setTargetLanguage(TranslateLanguage.ARABIC)
                .build(),
        )
    }

    /** Below this many recognised characters the page is treated as having no text. */
    private const val MIN_TEXT = 8

    /**
     * How much text counts as "this page has text". A Chinese, Japanese or Korean glyph carries a
     * whole syllable or word, so three of them is already a line; asking for eight left a page of
     * short CJK balloons looking empty and the page came back untranslated.
     */
    private fun minText(language: String): Int = when (language) {
        TranslateLanguage.CHINESE, TranslateLanguage.JAPANESE, TranslateLanguage.KOREAN -> 3
        else -> MIN_TEXT
    }

    /** One OCR input. A whole 800x10000 webtoon strip is downscaled to mush by the recogniser. */
    private const val TILE_HEIGHT = 1200

    /** Tiles overlap so a line cut by a boundary is still read whole in one of them. */
    private const val TILE_OVERLAP = 160

    /** How many bubbles of one page may be asked for on their own after a whole-page reply. */
    private const val MAX_PAGE_REASKS = 6

    /** Languages whose model is already downloaded in this process. */
    private val modelsReady = HashSet<String>()

    /**
     * Downloads the translation model for [language] the first time it is needed, reporting progress
     * so the reader can show what is happening. A failed download is cleaned up: the client is
     * closed and the half-written model is deleted, so the next attempt starts clean instead of
     * reusing a model ML Kit will refuse for the rest of the process.
     */
    private suspend fun ensureModel(language: String, onStatus: (String) -> Unit) {
        if (modelsReady.contains(language)) return
        onStatus("بنزّل موديل الترجمة العربي...")
        val translator = translatorFor(language)
        try {
            translator.downloadModelIfNeeded().awaitResult()
            modelsReady += language
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { translator.close() }
            translators.remove(language)
            runCatching { deleteDownloadedModel(language) }
            throw e
        }
    }

    private suspend fun deleteDownloadedModel(language: String) {
        val model = TranslateRemoteModel.Builder(language).build()
        RemoteModelManager.getInstance().deleteDownloadedModel(model).awaitResult()
    }

    /**
     * What one page produced: the Arabic blocks, the reason when there are none, and a note naming
     * whatever could not be translated and why.
     */
    data class PageTranslationResult(
        val blocks: List<TranslatedBlock>,
        val error: String? = null,
        val retryable: Boolean = false,
        val note: String? = null,
        /** Whether this page may be stored, or is a stand-in while his key is refusing. */
        val cache: Boolean = true,
        /** The names this page protected: their Arabic forms are fetched after the page is drawn. */
        val names: List<String> = emptyList(),
    )

    /** A piece of recognised text with the language of the recogniser that found it. */
    private class RawBlock(
        val language: String,
        var text: String,
        var box: Rect,
        val members: MutableList<Int> = ArrayList(),
    )

    /** One recogniser's read of one tile, kept so a debug export can show its raw geometry. */
    private class TileRun(
        val top: Int,
        val height: Int,
        val text: MlKitText?,
        val error: String?,
    )

    /** One recogniser's tiles, kept whole so a debug export can show its raw geometry. */
    private class RecognizerRun(
        val language: String,
        val score: Int,
        val tiles: List<TileRun>,
    )

    /** What one page produced: the result, plus everything needed to explain it. */
    private class Run(
        val result: PageTranslationResult,
        val pageWidth: Int,
        val pageHeight: Int,
        val runs: List<RecognizerRun> = emptyList(),
        val raw: List<RawBlock> = emptyList(),
        val units: List<RawBlock> = emptyList(),
        val engine: String = "mlkit",
        val guardChanged: Int = 0,
        val guardFlagged: List<Int> = emptyList(),
        val retried: List<Int> = emptyList(),
    )

    /** One block as it was finally painted, for a debug export. */
    data class PaintedBlock(
        val text: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val fontSize: Float,
        val lines: Int,
        val fits: Boolean,
        val words: List<WordBox> = emptyList(),
        val source: String = "",
    )

    /**
     * One word as it ended up on the page, after wrapping, shrinking and growing. The reader turns a
     * tap into one of these, so a tap on a word opens that word and not its neighbour.
     */
    data class WordBox(
        val text: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    )

    /**
     * Recognises the page with every script at once, translates what it found, and keeps each piece
     * with the box it came from. The script that found the most text supplies most blocks; the
     * others still contribute where they found text of their own, so a Korean sound effect on an
     * English page is translated too.
     */
    suspend fun translate(
        bitmap: Bitmap,
        onStatus: (String) -> Unit = {},
        apiKey: String? = null,
        engine: TranslationEngine = TranslationEngine.ONLINE,
        look: TranslationLook = TranslationLook(),
        batch: Boolean = false,
        freeFallback: Boolean = false,
        freeEngine: FreeEngine = FreeEngine.MICROSOFT,
    ): PageTranslationResult =
        runPage(bitmap, onStatus, apiKey, engine, look, batch, freeFallback, freeEngine).result

    /**
     * The page as JSON: the page size, every recogniser's raw block, line and word rects with their
     * text, which raw blocks the merge grouped together, and the rect each painted block got.
     */
    suspend fun dumpJson(
        bitmap: Bitmap,
        onStatus: (String) -> Unit = {},
        apiKey: String? = null,
        engine: TranslationEngine = TranslationEngine.ONLINE,
    ): String {
        val run = runPage(bitmap, onStatus, apiKey, engine)
        val painted = ArrayList<PaintedBlock>()
        runCatching { renderOverlay(bitmap, run.result.blocks, painted) }
        return buildJson(run, painted)
    }

    /** One horizontal slice of the page, in page coordinates. */
    private class Tile(val top: Int, val height: Int)

    private fun tilesOf(height: Int): List<Tile> {
        if (height <= TILE_HEIGHT) return listOf(Tile(0, height))
        val step = (TILE_HEIGHT - TILE_OVERLAP).coerceAtLeast(TILE_HEIGHT / 2)
        val out = ArrayList<Tile>()
        var top = 0
        while (top < height) {
            val h = min(TILE_HEIGHT, height - top)
            // A slice with no rows cannot hold text; it only produced "بلوك 1200-0: نص قليل" lines.
            if (h > 0) out += Tile(top, h)
            if (top + h >= height) break
            top += step
        }
        return out
    }

    /** Reads one tile with one recogniser, at full page resolution. */
    // How much of a tile is drawn on: the tile with the most ink is the one most likely to hold text.
    private fun inkOf(bitmap: Bitmap, tile: Tile): Float {
        val stepX = (bitmap.width / 24).coerceAtLeast(1)
        val stepY = (tile.height / 24).coerceAtLeast(1)
        var dark = 0
        var total = 0
        var y = tile.top
        val bottom = (tile.top + tile.height).coerceAtMost(bitmap.height)
        while (y < bottom) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val lum = 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)
                if (lum < 140) dark++
                total++
                x += stepX
            }
            y += stepY
        }
        return if (total == 0) 0f else dark.toFloat() / total
    }

    private suspend fun readTile(
        bitmap: Bitmap,
        tile: Tile,
        recognizer: Recognizer,
        invert: Boolean = false,
        scale: Float = 1f,
    ): Pair<MlKitText?, String?> {
        val slice = try {
            Bitmap.createBitmap(bitmap, 0, tile.top, bitmap.width, tile.height)
        } catch (e: Exception) {
            return null to "قص الشريحة فشل: ${e.javaClass.simpleName}: ${e.message}"
        }
        var prepared: Bitmap? = null
        val input = try {
            var ready = slice
            if (invert) {
                val flipped = Bitmap.createBitmap(slice.width, slice.height, Bitmap.Config.ARGB_8888)
                val matrix = ColorMatrix(
                    floatArrayOf(
                        -1f, 0f, 0f, 0f, 255f,
                        0f, -1f, 0f, 0f, 255f,
                        0f, 0f, -1f, 0f, 255f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                )
                Canvas(flipped).drawBitmap(
                    slice,
                    0f,
                    0f,
                    Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) },
                )
                prepared = flipped
                ready = flipped
            }
            if (scale != 1f) {
                val bigger = Bitmap.createScaledBitmap(
                    ready,
                    (ready.width * scale).toInt().coerceAtLeast(1),
                    (ready.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
                if (prepared != null) prepared?.recycle()
                prepared = bigger
                ready = bigger
            }
            ready
        } catch (e: Exception) {
            prepared?.recycle()
            slice.recycle()
            return null to "تجهيز الشريحة فشل: ${e.javaClass.simpleName}: ${e.message}"
        }
        return try {
            recognizer.client.process(InputImage.fromBitmap(input, 0)).awaitResult() to null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null to "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            prepared?.recycle()
            if (slice !== bitmap) slice.recycle()
        }
    }

    /**
     * One tile the way a dark, low-contrast page needs it: as it is, then inverted (light text on a
     * dark panel is what the recogniser refuses), then inverted and enlarged. The first read that
     * finds real text wins, and the note says which read it took so the panel can show it.
     */
    private suspend fun readTileBest(
        bitmap: Bitmap,
        tile: Tile,
        recognizer: Recognizer,
    ): Triple<MlKitText?, String?, String> {
        val attempts = listOf(
            Triple(false, 1f, "عادي"),
            Triple(true, 1f, "معكوس"),
            Triple(true, 1.6f, "معكوس ومكبّر"),
        )
        var lastError: String? = null
        var bestText: MlKitText? = null
        var bestScore = -1
        var bestNote = "مفيش نص"
        // Every attempt is tried, not just the first one that comes back with something: a dark page
        // returns a few characters of noise on the plain read, and stopping there threw away the
        // inverted and enlarged reads that exist for exactly that page.
        for ((invert, scale, note) in attempts) {
            val (text, error) = readTile(bitmap, tile, recognizer, invert = invert, scale = scale)
            if (error != null) lastError = error
            if (text == null) continue
            val score = scriptScore(recognizer.language, text)
            if (score > bestScore) {
                bestScore = score
                bestText = text
                bestNote = note
            }
            if (score >= minText(recognizer.language)) return Triple(text, null, note)
        }
        return if (bestText != null) {
            Triple(bestText, lastError, "$bestNote (نص قليل)")
        } else {
            Triple(null, lastError ?: "مفيش نص", "مفيش نص")
        }
    }

    private fun matchesScript(language: String, ch: Char): Boolean = when (language) {
        TranslateLanguage.ENGLISH -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '\u00C0'..'\u00FF'
        TranslateLanguage.KOREAN -> ch in '\uAC00'..'\uD7A3' || ch in '\u1100'..'\u11FF'
        TranslateLanguage.JAPANESE -> ch in '\u3040'..'\u30FF' || ch in '\u4E00'..'\u9FFF'
        TranslateLanguage.CHINESE -> ch in '\u4E00'..'\u9FFF'
        else -> ch.isLetterOrDigit()
    }

    /**
     * How much text a recogniser found in its own script. Counting every character let a Chinese
     * recogniser win an English page by reading the lettering as noise, and its junk then won the
     * whole page.
     */
    private fun scriptScore(language: String, text: MlKitText?): Int {
        if (text == null) return 0
        var score = 0
        for (block in text.textBlocks) {
            for (line in block.lines) {
                for (ch in line.text) if (matchesScript(language, ch)) score++
            }
        }
        return score
    }

    /** Whether a line really is in that script, so a second recogniser's noise never becomes a block. */
    private fun isPlausible(language: String, text: String): Boolean {
        if (text.length < 2) return false
        val hits = text.count { matchesScript(language, it) }
        return hits >= 2 && hits >= 0.6f * text.length
    }

    private fun runsOf(traces: Map<String, List<TileRun>>): List<RecognizerRun> = traces.map { (language, tiles) ->
        RecognizerRun(language, tiles.sumOf { scriptScore(language, it.text) }, tiles)
    }

    /**
     * Whether a translated line is the reader's own instruction come back as an answer. Letters and
     * punctuation are dropped first, so a model that reflowed it or added a comma is still caught.
     */
    private fun isInstructionEcho(text: String, instruction: String): Boolean {
        val wanted = instructionLetters(instruction)
        if (wanted.length < 12) return false
        val got = instructionLetters(text)
        if (got.length < 12) return false
        if (got.contains(wanted) || wanted.contains(got)) return true
        // The model repeated only its opening: a long shared start is the same sentence.
        val probe = minOf(wanted.length, 24)
        return got.length >= probe && wanted.startsWith(got.take(probe))
    }

    private fun instructionLetters(text: String): String =
        text.filter { it.isLetterOrDigit() }.lowercase()

    private suspend fun runPage(
        bitmap: Bitmap,
        onStatus: (String) -> Unit = {},
        apiKey: String? = null,
        engineChoice: TranslationEngine = TranslationEngine.ONLINE,
        look: TranslationLook = TranslationLook(),
        batch: Boolean = false,
        freeFallback: Boolean = false,
        freeEngine: FreeEngine = FreeEngine.MICROSOFT,
    ): Run {
        val width = bitmap.width.coerceAtLeast(1)
        val height = bitmap.height.coerceAtLeast(1)
        val tiles = tilesOf(height)
        val traces = LinkedHashMap<String, MutableList<TileRun>>()
        fun trace(language: String, tile: Tile, text: MlKitText?, error: String?) {
            traces.getOrPut(language) { ArrayList() } += TileRun(tile.top, tile.height, text, error)
        }

        // One tile with every recogniser decides the scripts; the whole page is never read four times.
        // A page can be all artwork in the middle and carry its only bubble near the top or the
        // bottom, so the tile is chosen by how much ink it holds, and up to three tiles are tried
        // before the page is called unreadable.
        val probes = tiles
            .map { it to inkOf(bitmap, it) }
            .sortedByDescending { it.second }
            .map { it.first }
            .take(3)
        var probeTile: Tile? = null
        var primaryRun: Triple<Recognizer, MlKitText?, Int>? = null
        var probeScores: List<Triple<Recognizer, MlKitText?, Int>> = emptyList()
        var weakRun: Triple<Recognizer, MlKitText?, Int>? = null
        var weakTile: Tile? = null
        var weakScores: List<Triple<Recognizer, MlKitText?, Int>> = emptyList()
        for (candidate in probes) {
            val scored = ArrayList<Triple<Recognizer, MlKitText?, Int>>()
            for (recognizer in recognizers) {
                val (text, error, note) = readTileBest(bitmap, candidate, recognizer)
                trace(recognizer.language, candidate, text, error)
                TranslationTrace.add(
                    "بلوك ${candidate.top}-${candidate.top + candidate.height}: " +
                        "$note · حبر=${"%.2f".format(inkOf(bitmap, candidate))}",
                )
                scored += Triple(recognizer, text, scriptScore(recognizer.language, text))
            }
            TranslationTrace.add(
                "سكربت ${candidate.top}-${candidate.top + candidate.height}: " +
                    scored.joinToString(" ") { "${it.first.language}=${it.third}" },
            )
            val best = scored.filter { it.second != null }.maxByOrNull { it.third }
            if (best != null && best.third >= minText(best.first.language)) {
                probeTile = candidate
                primaryRun = best
                probeScores = scored
                break
            }
            // Not enough to call the page readable, but if anything at all was recognised keep it:
            // the blocks decide for themselves below, and a page whose balloons are small should not
            // come back empty because the page total fell short.
            if (best != null && best.third > 0 && (weakRun == null || best.third > weakRun!!.third)) {
                weakRun = best
                weakTile = candidate
                weakScores = scored
            }
        }
        if (probeTile == null && weakRun != null) {
            probeTile = weakTile
            primaryRun = weakRun
            probeScores = weakScores
        }
        // Last resort before calling the page unreadable: the whole page in one read, the way a
        // full-page panel of small text needs it.
        if (probeTile == null) {
            val whole = Tile(0, height)
            val scored = ArrayList<Triple<Recognizer, MlKitText?, Int>>()
            for (recognizer in recognizers) {
                val (text, error, note) = readTileBest(bitmap, whole, recognizer)
                trace(recognizer.language, whole, text, error)
                TranslationTrace.add("الصفحة كلها: $note")
                scored += Triple(recognizer, text, scriptScore(recognizer.language, text))
            }
            val best = scored.filter { it.second != null }.maxByOrNull { it.third }
            if (best != null && best.third >= minText(best.first.language)) {
                probeTile = whole
                primaryRun = best
                probeScores = scored
            } else if (best != null && best.third > 0 && (weakRun == null || best.third > weakRun!!.third)) {
                weakRun = best
                weakTile = whole
                weakScores = scored
            }
        }
        if (probeTile == null && weakRun != null) {
            probeTile = weakTile
            primaryRun = weakRun
            probeScores = weakScores
        }
        val probe = probeTile
        val primary = primaryRun
        if (probe == null || primary == null) {
            return Run(
                result = PageTranslationResult(
                    blocks = emptyList(),
                    error = "التعرّف على النص فشل: " + traces.values.flatten().mapNotNull { it.error }
                        .distinct().take(3).joinToString(" | "),
                    retryable = true,
                ),
                pageWidth = width,
                pageHeight = height,
                runs = runsOf(traces),
            )
        }
        // The best other script is read too, so Chinese credits on an English page still translate.
        val secondary = probeScores
            .filter { it.first.language != primary.first.language && it.third >= minText(it.first.language) }
            .maxByOrNull { it.third }
            ?.first

        val raw = ArrayList<RawBlock>()
        val unplaceable = ArrayList<String>()
        // Every strip is read by the script it is actually written in, not by the page's script: a
        // Chinese balloon on an English page, or the other way round, is read by the recogniser that
        // can read it. The extra passes only run on a strip whose own read came back nearly empty
        // while the strip has ink, so an all-Latin or all-CJK page costs what it always did.
        for ((index, tile) in tiles.withIndex()) {
            onStatus("بقرا الصفحة... ${index + 1}/${tiles.size}")
            val read = if (tile === probe) {
                primary.second!!
            } else {
                val (text, error) = readTile(bitmap, tile, primary.first)
                trace(primary.first.language, tile, text, error)
                text
            }
            if (read != null) collect(primary.first.language, read, raw, unplaceable, tile.top)
            val scored = if (read == null) 0 else scriptScore(primary.first.language, read)
            if (scored >= minText(primary.first.language)) continue
            if (inkOf(bitmap, tile) < 0.02f) continue
            for (other in recognizers) {
                if (other.language == primary.first.language) continue
                val (text, error) = readTile(bitmap, tile, other)
                trace(other.language, tile, text, error)
                if (text == null) continue
                if (scriptScore(other.language, text) < minText(other.language)) continue
                collect(other.language, text, raw, unplaceable, tile.top, requireScript = true)
            }
        }
        if (secondary != null) {
            for (tile in tiles) {
                val (text, error) = readTile(bitmap, tile, secondary)
                trace(secondary.language, tile, text, error)
                if (text != null) {
                    collect(secondary.language, text, raw, unplaceable, tile.top, requireScript = true)
                }
            }
        }
        val traced = runsOf(traces)

        if (raw.isEmpty()) {
            return Run(PageTranslationResult(emptyList()), width, height, traced, raw)
        }
        raw.forEachIndexed { index, block -> block.members += index }

        val units = mergeBubbles(raw)
        // One balloon read twice, or a clause the recogniser repeated, is one line on the page.
        for (unit in units) unit.text = TextRepeats.collapse(unit.text)
        // Proper nouns are hidden before the text leaves the device: the free engine reads a name as
        // an ordinary word and garbles it. The placeholders come back untouched and the names are
        // put back below, after the guard has run, so they stay exactly as the source wrote them.
        val names = NameProtection.of(units.map { it.text })
        for (unit in units) unit.text = names.hide(unit.text)
        val out = ArrayList<TranslatedBlock>()
        val failures = ArrayList<String>()
        // The generative backend first when the user has entered a key of his own. Anything it
        // refuses, and every page when there is no key, goes through the on-device translator
        // exactly as before, so a bad reply or a dead network never costs the page.
        var engine = "device"
        var translated: Map<Int, String>? = null
        val numbered = units.mapIndexed { index, unit -> index to unit.text }
        // With a key of his own the page stays on his key: a key that fails does not hand the page
        // to the free endpoint he did not pick, and it does not stop the page on a quota message
        // either. It goes to the on-device translator, which sends nothing anywhere.
        var keyFailed = false
        if (engineChoice == TranslationEngine.AI_KEY && !apiKey.isNullOrBlank()) {
            // His own instruction travels with every request on his key. The free endpoint has no
            // prompt to carry it, so it is only ever sent to a model.
            GeminiTranslator.instructions = look.instructions
            onStatus("بترجم بمفتاحك...")
            // One request carries the whole page unless the careful dial is on. A request per
            // balloon is what a per-minute limit on his own key refuses on the first page he
            // reads, and the page is the same page either way.
            val each = translateBubbles(
                numbered,
                "gemini",
                apiKey,
                look.careful,
                onStatus,
                failures,
                batch = batch || !look.careful,
            )
            // A page that came back mostly empty is not a translation: a reply that covers fewer
            // than half the balloons is treated as the key failing, not as a page with gaps.
            if (each.size * 2 >= numbered.size && each.isNotEmpty()) {
                translated = each
                engine = "gemini"
            } else {
                val quota = failures.any { TranslationStore.isRateLimited(it) }
                if (quota && batch && !freeFallback) {
                    // The background pass waits a limit out and comes back to this page. Caching an
                    // on-device page in the meantime would keep the weaker text for good.
                    return Run(
                        result = PageTranslationResult(
                            blocks = emptyList(),
                            error = "حد الطلبات: المفتاح بيرفض دلوقتي",
                            retryable = true,
                        ),
                        pageWidth = width,
                        pageHeight = height,
                        runs = traced,
                        raw = raw,
                        units = units,
                    )
                }
                keyFailed = true
                failures.lastOrNull()?.let { TranslationTrace.add("المفتاح مردش: $it") }
                onStatus(
                    if (freeFallback) {
                        "المفتاح مردش، بكمّل بالمترجم المجاني"
                    } else {
                        "المفتاح مردش، بترجم على الجهاز لحد ما يرجع"
                    },
                )
            }
        }
        if (translated == null && engineChoice != TranslationEngine.DEVICE && (!keyFailed || freeFallback)) {
            // The page his key could not do goes to the free translator he picked in the sheet:
            // Microsoft by default, Google if he chose it. A page he asked to translate online
            // himself stays on Google, the engine that choice names.
            val free = if (keyFailed && freeFallback && freeEngine == FreeEngine.MICROSOFT) {
                "microsoft"
            } else {
                "online"
            }
            onStatus(if (free == "microsoft") "بترجم بمايكروسوفت المجاني..." else "بترجم أونلاين...")
            var got = translateBubbles(numbered, free, null, look.careful, onStatus, failures, batch)
            // Microsoft's free door can be shut without notice. Google is the one that stays open,
            // so a page Microsoft refuses is still translated instead of dropping to the device.
            if (got.isEmpty() && free != "online") {
                onStatus("مايكروسوفت مردش، بجرّب جوجل...")
                got = translateBubbles(numbered, "online", null, look.careful, onStatus, failures, batch)
                if (got.isNotEmpty()) {
                    translated = got
                    engine = "online"
                }
            } else if (got.isNotEmpty()) {
                translated = got
                engine = free
            }
        }
        if (translated == null) {
            for (language in units.map { it.language }.distinct()) {
                try {
                    ensureModel(language, onStatus)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return Run(
                        result = PageTranslationResult(
                            blocks = emptyList(),
                            error = "موديل الترجمة مش متحمّل: ${e.javaClass.simpleName}: ${e.message}",
                            retryable = true,
                        ),
                        pageWidth = width,
                        pageHeight = height,
                        runs = traced,
                        raw = raw,
                        units = units,
                    )
                }
            }
            onStatus("بترجم على الجهاز...")
            translated = translateScene(units, failures)
            engine = "device"
        }
        val finished = HashMap(translated ?: emptyMap())
        // A line the chosen engine skipped, or handed back in Latin letters, is tried again on its
        // own, and then on the device. A bubble left in English is worse than a slow page.
        val retried = ArrayList<Int>()
        for ((index, unit) in units.withIndex()) {
            val current = finished[index]
            if (!current.isNullOrBlank() && current.any { it in '\u0600'..'\u06FF' }) continue
            // The provider has refused: one line asked again is one more refusal, so stop asking.
            if (failures.any { TranslationStore.isRateLimited(it) }) continue
            retried += index
            // A line with nothing to draw is asked again as the whole balloon it sits in: a shouted
            // name split off on its own line came back empty and left the English showing under the
            // Arabic.
            val again = retryLine(unit, balloonText(units, index), engine, apiKey, engineChoice, failures)
            if (!again.isNullOrBlank()) finished[index] = again
        }
        var guardChanged = 0
        val guardFlagged = ArrayList<Int>()
        for ((index, unit) in units.withIndex()) {
            val arabic = finished[index]
            // A model that answers with the reader's own instruction instead of the line would have
            // it drawn inside a balloon as if it were dialogue. It is never page content.
            if (arabic.isNullOrBlank() || isInstructionEcho(arabic, look.instructions)) {
                if (!arabic.isNullOrBlank()) TranslationTrace.add("شلت سطر كان بيردد تعليماتك")
                failures += "«${names.show(unit.text).take(28)}»"
                continue
            }
            // Every backend's output passes the guard: it rewrites, it never drops a line.
            val guarded = ArabicGuard.clean(arabic)
            if (guarded.changed) guardChanged++
            if (guarded.flagged) guardFlagged += index
            out += TranslatedBlock(
                text = WordCorrections.apply(TextRepeats.collapse(names.show(guarded.text))),
                left = unit.box.left / width.toFloat(),
                top = unit.box.top / height.toFloat(),
                right = unit.box.right / width.toFloat(),
                bottom = unit.box.bottom / height.toFloat(),
                source = names.show(unit.text),
            )
        }
        val error = if (out.isEmpty()) {
            "الترجمة فشلت لكل الفقرات: " + failures.distinct().take(3).joinToString(" | ")
        } else {
            null
        }
        return Run(
            result = PageTranslationResult(
                blocks = out,
                error = error,
                retryable = out.isEmpty(),
                note = if (out.isEmpty()) null else skippedNote(unplaceable, failures),
                names = names.names,
                // A page the key refused and the device translated is shown now and not stored:
                // the weaker text must not outlive the minute the key was limited.
                cache = !keyFailed,
            ),
            pageWidth = width,
            pageHeight = height,
            runs = traced,
            raw = raw,
            units = units,
            engine = engine,
            guardChanged = guardChanged,
            guardFlagged = guardFlagged,
            retried = retried,
        )
    }

    /** Collects one recogniser's blocks, with the box of each block or of the lines inside it. */
    private fun collect(
        language: String,
        text: MlKitText,
        into: MutableList<RawBlock>,
        unplaceable: MutableList<String>,
        offsetY: Int = 0,
        requireScript: Boolean = false,
    ) {
        for (block in text.textBlocks) {
            val line = blockLines(block)
            val box = boxOf(block)?.also { it.offset(0, offsetY) }
            if (box == null) {
                if (line.isNotEmpty()) unplaceable += line
                continue
            }
            if (line.isEmpty()) continue
            // A block has to carry at least two characters of the script that read it. Without this
            // a page of artwork can produce a stray mark, and a stray mark becomes invented Arabic
            // on a balloon that has no text at all.
            if (line.count { matchesScript(language, it) } < 2) continue
            // Tiles overlap and a second recogniser adds what the first missed: never paint twice.
            // Only a read that is almost the same block, with the same words, is a duplicate. A
            // short block that merely sits on top of a neighbour (a lone "8", a one-word balloon)
            // is its own text and is kept, because dropping it leaves English on the page.
            if (into.any { covered(it.box, box) && TextRepeats.isDuplicate(it.text, line) }) continue
            if (requireScript && !isPlausible(language, line)) continue
            if (requireScript) {
                TranslationTrace.add("فقرة $language: ${line.length} حرف · ${line.take(24)}")
            }
            into += RawBlock(language, line, box)
        }
    }

    /**
     * A block's words, one line of text: ML Kit sometimes hands the full stop back as a line of its
     * own, and joining it with a space turns "…in rank." into "…in rank ." — a sentence that looks
     * cut off. Bare punctuation is appended with no space; everything else gets one.
     */
    private fun blockLines(block: MlKitText.TextBlock): String = buildString {
        for (line in block.lines) {
            val piece = line.text.trim()
            if (piece.isEmpty()) continue
            val punctuationOnly = piece.none { it.isLetterOrDigit() }
            if (isEmpty() || punctuationOnly) append(piece) else append(' ').append(piece)
        }
    }.trim()

    /**
     * True when [inner] sits almost entirely inside [outer]: the same block read twice by two
     * passes over overlapping tiles, not a neighbour that happens to touch it.
     */
    private fun covered(outer: Rect, inner: Rect): Boolean {
        val left = max(outer.left, inner.left)
        val top = max(outer.top, inner.top)
        val right = min(outer.right, inner.right)
        val bottom = min(outer.bottom, inner.bottom)
        if (right <= left || bottom <= top) return false
        val inside = (right - left).toDouble() * (bottom - top)
        val own = inner.width().toDouble() * inner.height()
        return own <= 0.0 || inside >= 0.8 * own
    }

    /**
     * The box to paint: the block's own box, or the union of its lines' boxes when ML Kit gives the
     * block none, or of its words' boxes when the lines have none either. Painting only part of a
     * bubble leaves the original text showing around the Arabic, so this never returns a line box
     * for a block that spans several lines.
     */
    private fun boxOf(block: MlKitText.TextBlock): Rect? {
        // Union of everything ML Kit gives us: a block box that only covers one line of a three-line
        // bubble would paint a strip and leave the rest in English.
        val rects = ArrayList<Rect>()
        block.boundingBox?.let { rects += Rect(it) }
        block.lines.forEach { line -> line.boundingBox?.let { rects += Rect(it) } }
        block.lines.forEach { line -> line.elements.forEach { word -> word.boundingBox?.let { rects += Rect(it) } } }
        return if (rects.isEmpty()) null else union(rects)
    }

    private fun union(rects: List<Rect>): Rect {
        val out = Rect(rects.first())
        for (rect in rects.drop(1)) out.union(rect)
        return out
    }

    /**
     * Joins blocks that are really one bubble. ML Kit often returns a block per line, and painting
     * each of those on its own leaves the rest of the bubble in English, so blocks that line up
     * horizontally and sit close together vertically become one unit with one box and one
     * translation.
     */
    private fun mergeBubbles(blocks: List<RawBlock>): List<RawBlock> {
        val out = ArrayList<RawBlock>()
        for (block in blocks.sortedWith(compareBy({ it.box.top }, { it.box.left }))) {
            val host = out.lastOrNull {
                it.language == block.language && sameBubble(it.box, block.box) && compact(it.box, block.box)
            }
            if (host == null) {
                out += RawBlock(block.language, block.text, Rect(block.box), ArrayList(block.members))
            } else {
                host.text = host.text + " " + block.text
                host.box.union(block.box)
                host.members += block.members
            }
        }
        return out
    }

    /**
     * Two pieces of one bubble stay one shape. A union much bigger than the pieces themselves is
     * two balloons that happen to sit close: merging those painted one box across both, which is
     * why the fill could stick out past the outline and over the art.
     */
    private fun compact(a: Rect, b: Rect): Boolean {
        val union = Rect(a)
        union.union(b)
        val pieces = a.width().toDouble() * a.height() + b.width().toDouble() * b.height()
        val whole = union.width().toDouble() * union.height()
        return pieces <= 0.0 || whole <= pieces * 1.15
    }

    private fun sameBubble(a: Rect, b: Rect): Boolean {
        val shorter = min(a.height(), b.height()).coerceAtLeast(1)
        val narrower = min(a.width(), b.width()).coerceAtLeast(1)
        val verticalOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        val horizontalOverlap = min(a.right, b.right) - max(a.left, b.left)
        // Two pieces on the same line, like two words of one sentence.
        if (verticalOverlap >= 0.5f * shorter) {
            val horizontalGap = if (horizontalOverlap >= 0) 0f else -horizontalOverlap.toFloat()
            return horizontalGap <= 0.8f * shorter
        }
        // Lines of one bubble: they share a column and sit a line or two apart. Generous on purpose,
        // so a skewed or italicised bubble still comes out as one unit instead of one strip per line.
        val verticalGap = if (verticalOverlap >= 0) 0f else -verticalOverlap.toFloat()
        return horizontalOverlap >= 0.15f * narrower && verticalGap <= 2.5f * shorter
    }

    /**
     * Translates the page as one scene: every line of a language goes to the model in a single
     * request, in reading order, so a line is translated with the lines around it instead of on its
     * own. The reply is split back per line and the count is checked; when the model does not give
     * back exactly one line per input line, that language falls back to one line at a time, so a
     * missing or extra line can never shift a translation onto the wrong bubble.
     */
    // The whole balloon one line belongs to: every unit that shares its column and sits within a
    // couple of line heights of it, in reading order. Handing the model the balloon instead of the
    // fragment is what keeps a name from being translated on its own.
    private fun balloonText(units: List<RawBlock>, index: Int): String {
        val host = units[index]
        val box = host.box
        val height = box.height().coerceAtLeast(1)
        val width = box.width().coerceAtLeast(1)
        val parts = ArrayList<RawBlock>()
        for ((i, other) in units.withIndex()) {
            if (other.language != host.language) continue
            if (i == index) {
                parts += other
                continue
            }
            val gap = when {
                other.box.bottom < box.top -> box.top - other.box.bottom
                other.box.top > box.bottom -> other.box.top - box.bottom
                else -> 0
            }
            val overlap = min(other.box.right, box.right) - max(other.box.left, box.left)
            val share = overlap.toFloat() / min(other.box.width(), width).coerceAtLeast(1)
            if (gap <= 2 * height && share >= 0.15f) parts += other
        }
        return parts.sortedBy { it.box.top }.take(6).joinToString(" ") { it.text }
    }

    // One line again, on the engine that was used and then on the device, for a line left in Latin.
    private suspend fun retryLine(
        unit: RawBlock,
        text: String,
        engine: String,
        apiKey: String?,
        engineChoice: TranslationEngine,
        failures: MutableList<String>,
    ): String? {
        if (engine == "gemini" && !apiKey.isNullOrBlank()) {
            val again = GeminiTranslator.translate(apiKey, listOf(0 to text), DIALECT)
            again.lines?.get(0)?.takeIf { it.isNotBlank() }?.let { return it }
            again.error?.let { failures += "Gemini سطر: $it" }
        }
        if (engineChoice != TranslationEngine.DEVICE) {
            val again = OnlineTranslator.translate(listOf(0 to text))
            again.lines?.get(0)?.takeIf { it.isNotBlank() }?.let { return it }
            again.error?.let { failures += "أونلاين سطر: $it" }
        }
        return try {
            ensureModel(unit.language) {}
            translateBlock(unit.language, text, failures)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "جهاز سطر: ${e.javaClass.simpleName}: ${e.message}"
            null
        }
    }

    /** A run of Latin letters: the shape that should never reach the page inside Arabic. */
    private val latinRun = Regex("[A-Za-z]{2,}")

    private val SPELL_IT_OUT =
        "(اكتب الرد كله بحروف عربية. أي كلمة أو اسم أجنبي اكتبه بحروف عربية زي ما بيتنطق، " +
            "من غير أي حرف إنجليزي خالص)"

    /**
     * Bubble by bubble, each one carrying the bubbles next to it as context: a line read alone is
     * what reads word for word. With [careful] the key engine gets a second pass over each bubble
     * with its first Arabic as the reference, at roughly double the cost.
     */
    // The whole page in one request: every bubble with its id, and the bubbles around it as the
    // context the model reads. This is the shape the background pass over a chapter uses, because a
    // chapter is twenty pages of bubbles and one request per bubble does not finish. A bubble the
    // single reply drops, or hands back in Latin, is asked for on its own afterwards.
    // The free backend for this pass: Microsoft when the fallback picked it, Google otherwise.
    private suspend fun freeTranslate(
        engine: String,
        lines: List<Pair<Int, String>>,
    ): OnlineTranslator.Outcome =
        if (engine == "microsoft") MicrosoftTranslator.translate(lines) else OnlineTranslator.translate(lines)

    private suspend fun translateBubblesAtOnce(
        numbered: List<Pair<Int, String>>,
        engine: String,
        apiKey: String?,
        onStatus: (String) -> Unit,
        failures: MutableList<String>,
    ): Map<Int, String> {
        val out = HashMap<Int, String>()
        onStatus("بترجم الصفحة كلها...")
        var refused: String? = null
        if (engine == "gemini" && !apiKey.isNullOrBlank()) {
            val reply = GeminiTranslator.translate(apiKey, numbered, DIALECT)
            refused = reply.error
            reply.lines?.forEach { (id, text) -> if (text.isNotBlank()) out[id] = text }
        } else {
            val reply = freeTranslate(engine, numbered)
            refused = reply.error
            reply.lines?.forEach { (id, text) -> if (text.isNotBlank()) out[id] = text }
        }
        if (refused != null) {
            failures += refused
            // The page's one request was refused. Asking again for each of its bubbles is exactly
            // the burst that burns his quota, so the page goes back to the pass, which waits.
            return out
        }
        var asked = 0
        for ((id, text) in numbered) {
            // A cancelled pass asks for nothing more: the page it was working on is dropped, and the
            // request already on the wire is the last one he pays for.
            coroutineContext.ensureActive()
            if (asked >= MAX_PAGE_REASKS) break
            val got = out[id]
            if (!got.isNullOrBlank() && !latinRun.containsMatchIn(got)) continue
            val window = numbered.filter { it.first == id || it.first == id - 1 || it.first == id + 1 }
            val again = if (engine == "gemini" && !apiKey.isNullOrBlank()) {
                GeminiTranslator.translate(
                    apiKey,
                    if (window.isEmpty()) listOf(id to text) else window,
                    DIALECT,
                    focus = id,
                    refine = got,
                ).lines?.get(id)
            } else {
                freeTranslate(engine, listOf(id to text)).lines?.get(id)
            }
            asked++
            if (!again.isNullOrBlank() && again.any { it in '\u0600'..'\u06FF' }) out[id] = again
        }
        return out
    }

    private suspend fun translateBubbles(
        numbered: List<Pair<Int, String>>,
        engine: String,
        apiKey: String?,
        careful: Boolean,
        onStatus: (String) -> Unit,
        failures: MutableList<String>,
        batch: Boolean = false,
    ): Map<Int, String> {
        if (batch) return translateBubblesAtOnce(numbered, engine, apiKey, onStatus, failures)
        val out = HashMap<Int, String>()
        fun windowAt(position: Int): List<Pair<Int, String>> {
            val from = (position - 1).coerceAtLeast(0)
            val to = (position + 1).coerceAtMost(numbered.size - 1)
            return numbered.subList(from, to + 1)
        }
        for ((position, line) in numbered.withIndex()) {
            coroutineContext.ensureActive()
            onStatus("بترجم الفقاعات... ${position + 1}/${numbered.size}")
            val id = line.first
            val window = windowAt(position)
            var got: String? = null
            if (engine == "gemini" && !apiKey.isNullOrBlank()) {
                val reply = GeminiTranslator.translate(apiKey, window, DIALECT, focus = id)
                got = reply.lines?.get(id)
                val why = reply.error
                if (why != null) {
                    failures += "Gemini: $why"
                    if (TranslationStore.isRateLimited(why)) return out
                }
            } else {
                val reply = freeTranslate(engine, window)
                got = reply.lines?.get(id)
                val why = reply.error
                if (why != null) {
                    failures += "أونلاين: $why"
                    if (TranslationStore.isRateLimited(why)) return out
                }
                if (got.isNullOrBlank()) {
                    // The window reply lost this id: ask for the line alone before giving up on it.
                    val single = OnlineTranslator.translate(listOf(line))
                    got = single.lines?.get(id)
                    single.error?.let { failures += "أونلاين: $it" }
                }
            }
            if (!got.isNullOrBlank()) {
                // A bubble that comes back with Latin letters inside it is asked once more on its
                // own, with the words spelled out; whatever is still Latin after that is
                // transliterated by the guard before it is drawn.
                var text = got
                if (latinRun.containsMatchIn(text)) {
                    onStatus("بصلّح كلمة إنجليزية...")
                    TranslationTrace.add("فقاعة فيها إنجليزي، بطلبها تاني")
                    val ask = text + "\n" + SPELL_IT_OUT
                    val again = if (engine == "gemini" && !apiKey.isNullOrBlank()) {
                        GeminiTranslator.translate(apiKey, window, DIALECT, focus = id, refine = ask)
                            .lines?.get(id)
                    } else {
                        OnlineTranslator.translate(listOf(id to ask)).lines?.get(id)
                    }
                    if (!again.isNullOrBlank() && again.any { it in '\u0600'..'\u06FF' }) {
                        text = again
                    }
                }
                out[id] = text
            }
        }
        if (careful && engine == "gemini" && !apiKey.isNullOrBlank()) {
            for ((position, line) in numbered.withIndex()) {
                coroutineContext.ensureActive()
                val first = out[line.first] ?: continue
                onStatus("مراجعة تانية... ${position + 1}/${numbered.size}")
                val again = GeminiTranslator.translate(
                    apiKey,
                    windowAt(position),
                    DIALECT,
                    focus = line.first,
                    refine = first,
                )
                again.lines?.get(line.first)?.takeIf { it.isNotBlank() }?.let { out[line.first] = it }
            }
        }
        return out
    }

    private suspend fun translateScene(units: List<RawBlock>, failures: MutableList<String>): Map<Int, String> {
        val result = HashMap<Int, String>()
        val groups = units.withIndex().groupBy { it.value.language }
        for ((language, group) in groups) {
            val items = group.sortedBy { it.index }
            val translator = translatorFor(language)
            val scene = items.joinToString("\n") { it.value.text }
            val lines = try {
                translator.translate(scene).awaitResult().lines().map { it.trim() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "${e.javaClass.simpleName}: ${e.message}"
                null
            }
            if (lines != null && lines.size == items.size && lines.none { it.isEmpty() }) {
                items.forEachIndexed { position, item -> result[item.index] = lines[position] }
                continue
            }
            for (item in items) {
                val arabic = translateBlock(language, item.value.text, failures)
                if (!arabic.isNullOrBlank()) result[item.index] = arabic
            }
        }
        return result
    }

    /** One block, tried twice: a single dropped request should not cost a whole bubble. */
    private suspend fun translateBlock(language: String, text: String, failures: MutableList<String>): String? {
        val translator = translatorFor(language)
        repeat(2) {
            try {
                val arabic = translator.translate(text).awaitResult()
                if (arabic.isNotBlank()) return arabic
                failures += "نتيجة فاضية"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        return null
    }

    /** Names what was left alone, so nothing disappears without a word. */
    private fun skippedNote(unplaceable: List<String>, failures: List<String>): String? {
        val parts = ArrayList<String>()
        if (unplaceable.isNotEmpty()) {
            parts += "${unplaceable.size} فقرة من غير مكان"
        }
        if (failures.isNotEmpty()) {
            parts += "${failures.size} فقرة فشلت ترجمتها: " + failures.take(2).joinToString(" / ")
        }
        return if (parts.isEmpty()) null else "سيبنا " + parts.joinToString("، ")
    }

    /**
     * Draws every Arabic block over the region its original text came from and returns the page as
     * PNG bytes. The bubble keeps its own colour: the fill is sampled from the page just outside the
     * text box, so the result looks the same on a white bubble and on a dark one. The Arabic wraps
     * and shrinks until it fits, and the fill grows with it, so no word is cut and no original text
     * shows through.
     */
    fun renderOverlay(
        page: Bitmap,
        blocks: List<TranslatedBlock>,
        painted: MutableList<PaintedBlock>? = null,
        look: TranslationLook = TranslationLook(),
    ): ByteArray? {
        val out = page.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        val canvas = Canvas(out)
        val width = out.width.toFloat()
        val height = out.height.toFloat()
        for (b in blocks) {
            val rect = RectF(
                (b.left * width).coerceIn(0f, width),
                (b.top * height).coerceIn(0f, height),
                (b.right * width).coerceIn(0f, width),
                (b.bottom * height).coerceIn(0f, height),
            )
            if (rect.width() < 4f || rect.height() < 4f) continue
            val done = drawBlock(canvas, page, rect, b.text, look, b.source)
            if (done != null) painted?.add(done)
        }
        val bytes = ByteArrayOutputStream()
        return if (out.compress(Bitmap.CompressFormat.PNG, 100, bytes)) bytes.toByteArray() else null
    }

    /**
     * Paints one translated block. The Arabic is wrapped to the block's width, shrunk until it fits
     * the block with a small inset, never below a readable size, and the painted area grows into the
     * bubble's own colour rather than onto the artwork. Whatever is left over is clipped, so no text
     * can ever land outside the painted area.
     */
    private fun drawBlock(
        canvas: Canvas,
        page: Bitmap,
        rect: RectF,
        rawText: String,
        look: TranslationLook,
        source: String = "",
    ): PaintedBlock? {
        val text = letterCase(rawText, look.letterCase)
        if (rect.width() < 6f || rect.height() < 6f) return null
        val paper = sampleBackground(page, rect)
        val dark = luminance(paper) < 0.5f
        val inset = (min(rect.width(), rect.height()) * 0.04f).coerceIn(2f, 12f)

        // The slider is an adjustment on a fit, not a font size: 100% is as large as the bubble
        // allows. Above that the painted area is allowed to grow further into the bubble's own
        // colour, so the Arabic can be bigger than the detected text box without being cut.
        val factor = look.sizePercent.coerceIn(60, 130) / 100f
        // The detected block is the floor, not the ceiling: take the bubble's own colour first, but
        // never more than a third of the block's own size in any direction, so a bubble on a white
        // page cannot leak into the margin.
        val limit = maxOf(rect.height() * 0.35f, rect.width() * 0.35f, 8f) * max(1f, factor)
        val box = growWithinPaper(page, RectF(rect), paper, limit)

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when (look.colour) {
                LetteringColour.ORIGINAL -> if (dark) Color.WHITE else Color.BLACK
                LetteringColour.BLACK -> Color.BLACK
                LetteringColour.WHITE -> Color.WHITE
                LetteringColour.YELLOW -> 0xFFFFEB3B.toInt()
            }
            // The layout does the alignment; a centred paint would shift every line again.
            textAlign = Paint.Align.LEFT
            typeface = when (look.font) {
                LetteringFont.DEFAULT_BOLD -> Typeface.DEFAULT_BOLD
                LetteringFont.SANS -> Typeface.SANS_SERIF
                LetteringFont.SERIF -> Typeface.SERIF
                LetteringFont.MONO -> Typeface.MONOSPACE
            }
        }
        val maxWidth = (box.width() - 2 * inset).toInt().coerceAtLeast(12)
        val floorSize = maxOf(6f, page.width * 0.006f)

        // A line wider than the box is a word that would be cut: the layout's own width is the
        // constraint we gave it, so each line is measured instead.
        fun fitsAt(l: StaticLayout): Boolean {
            if (l.height > box.height() - 2 * inset) return false
            for (line in 0 until l.lineCount) {
                if (l.getLineWidth(line) > maxWidth) return false
            }
            return true
        }

        // The bubble decides the size: the largest font whose wrapped Arabic still fits it, found by
        // halving the range a few times. The slider then only scales that result.
        var low = floorSize
        var high = maxOf(floorSize, box.height() - 2 * inset)
        repeat(9) {
            val mid = (low + high) / 2f
            if (fitsAt(layoutOf(text, paint, mid, maxWidth))) low = mid else high = mid
        }
        var size = (low * min(factor, 1f)).coerceAtLeast(floorSize)
        var layout = layoutOf(text, paint, size, maxWidth)

        // Last guard before anything is clipped: a word wider than the box still means too big.
        while (!fitsAt(layout) && size > floorSize) {
            size = maxOf(floorSize, size * 0.92f)
            layout = layoutOf(text, paint, size, maxWidth)
        }
        val fits = fitsAt(layout)
        // A text that still does not fit at the floor size grows the painted area instead of being
        // cut. A line of Arabic silently disappearing is worse than a box that reaches a little
        // further up or down inside the bubble.
        val painted = if (fits) {
            box
        } else {
            val needed = layout.height + 2 * inset
            val centre = box.centerY()
            RectF(box).also {
                it.top = (centre - needed / 2f).coerceAtLeast(0f)
                it.bottom = (centre + needed / 2f).coerceAtMost(page.height.toFloat())
            }
        }

        // Nothing behind the Arabic by default: the artwork stays exactly as it is, because a box in
        // the bubble's own colour still covered the panel and the drawing around the text. The text
        // colour follows the sampled bubble instead, so white on a dark panel. He can put the
        // bubble's colour back from the sheet when a line sits over busy art.
        if (look.fill == LetteringFill.PAPER) {
            val radius = maxOf(4f, inset * 1.4f)
            canvas.drawRoundRect(
                painted,
                radius,
                radius,
                Paint().apply {
                    color = paper
                    isAntiAlias = true
                },
            )
        }
        canvas.save()
        // The painted area holds the whole text, so this clips stray glyph overhang only.
        canvas.clipRect(painted)
        canvas.translate(painted.left + inset, painted.centerY() - layout.height / 2f)
        layout.draw(canvas)
        canvas.restore()
        return PaintedBlock(
            text = text,
            left = painted.left,
            top = painted.top,
            right = painted.right,
            bottom = painted.bottom,
            fontSize = size,
            lines = layout.lineCount,
            fits = fits,
            words = wordBoxes(layout, text, painted, inset),
            source = source,
        )
    }

    /**
     * Every word's rect on the page, measured from the same layout that was drawn, so the tap
     * targets match the fitted, shrunk or grown text exactly.
     */
    private fun wordBoxes(
        layout: StaticLayout,
        text: String,
        painted: RectF,
        inset: Float,
    ): List<WordBox> {
        val originX = painted.left + inset
        val originY = painted.centerY() - layout.height / 2f
        val out = ArrayList<WordBox>()
        for (line in 0 until layout.lineCount) {
            val start = layout.getLineStart(line)
            val end = layout.getLineEnd(line)
            val top = originY + layout.getLineTop(line)
            val bottom = originY + layout.getLineBottom(line)
            var index = start
            while (index < end) {
                while (index < end && !text[index].isLetterOrDigit()) index++
                val wordStart = index
                while (index < end &&
                    (text[index].isLetterOrDigit() || text[index] == '\'' || text[index] == '\u2019')
                ) {
                    index++
                }
                if (index <= wordStart) continue
                val a = layout.getPrimaryHorizontal(wordStart)
                val b = layout.getPrimaryHorizontal(index)
                out += WordBox(
                    text = text.substring(wordStart, index),
                    left = originX + min(a, b),
                    top = top,
                    right = originX + max(a, b),
                    bottom = bottom,
                )
            }
        }
        return out
    }

    /** Whether a colour is close enough to the bubble's own to count as part of it. */
    // Letter case only reaches Latin; Arabic has none, so an Arabic line is left as it is.
    private fun letterCase(text: String, letterCase: LetterCase): String = when (letterCase) {
        LetterCase.ORIGINAL -> text
        LetterCase.UPPER -> text.uppercase()
        LetterCase.LOWER -> text.lowercase()
        LetterCase.TITLE -> text.split(" ").joinToString(" ") { word ->
            if (word.isEmpty()) word else word[0].uppercase() + word.substring(1).lowercase()
        }
    }

    private fun nearPaper(color: Int, paper: Int, tolerance: Int = 26): Boolean {
        return abs(Color.red(color) - Color.red(paper)) <= tolerance &&
            abs(Color.green(color) - Color.green(paper)) <= tolerance &&
            abs(Color.blue(color) - Color.blue(paper)) <= tolerance
    }

    /**
     * Grows a box outwards while the pixels just outside it still look like the bubble, and stops at
     * the bubble's outline. That is how the painted area can take more room without ever covering
     * the artwork around the bubble.
     */
    private fun growWithinPaper(page: Bitmap, start: RectF, paper: Int, limit: Float): RectF {
        val out = RectF(start)
        val step = 2
        fun rowIsPaper(y: Int): Boolean {
            if (y < 0 || y >= page.height) return false
            val left = out.left.toInt().coerceIn(0, page.width - 1)
            val right = out.right.toInt().coerceIn(left + 1, page.width)
            val stride = ((right - left) / 16).coerceAtLeast(1)
            var hits = 0
            var total = 0
            var x = left
            while (x < right) {
                total++
                if (nearPaper(page.getPixel(x, y), paper)) hits++
                x += stride
            }
            return total > 0 && hits >= 0.8f * total
        }
        fun columnIsPaper(x: Int): Boolean {
            if (x < 0 || x >= page.width) return false
            val top = out.top.toInt().coerceIn(0, page.height - 1)
            val bottom = out.bottom.toInt().coerceIn(top + 1, page.height)
            val stride = ((bottom - top) / 16).coerceAtLeast(1)
            var hits = 0
            var total = 0
            var y = top
            while (y < bottom) {
                total++
                if (nearPaper(page.getPixel(x, y), paper)) hits++
                y += stride
            }
            return total > 0 && hits >= 0.8f * total
        }
        var grown = 0
        while (grown < limit && rowIsPaper((out.top - step).toInt())) {
            out.top -= step
            grown += step
        }
        grown = 0
        while (grown < limit && rowIsPaper((out.bottom + step).toInt())) {
            out.bottom += step
            grown += step
        }
        grown = 0
        while (grown < limit && columnIsPaper((out.left - step).toInt())) {
            out.left -= step
            grown += step
        }
        grown = 0
        while (grown < limit && columnIsPaper((out.right + step).toInt())) {
            out.right += step
            grown += step
        }
        return out
    }

    private fun layoutOf(text: String, paint: TextPaint, size: Float, width: Int): StaticLayout {
        paint.textSize = size
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()
    }

    /** The colour of the page just outside the text box, which is the bubble's own background. */
    private fun sampleBackground(page: Bitmap, rect: RectF): Int {
        val inflate = (min(rect.width(), rect.height()) * 0.3f).coerceIn(3f, 24f)
        val left = (rect.left - inflate).toInt().coerceIn(0, page.width - 1)
        val top = (rect.top - inflate).toInt().coerceIn(0, page.height - 1)
        val right = (rect.right + inflate).toInt().coerceIn(left + 1, page.width)
        val bottom = (rect.bottom + inflate).toInt().coerceIn(top + 1, page.height)
        val stepX = ((right - left) / 20).coerceAtLeast(1)
        val stepY = ((bottom - top) / 20).coerceAtLeast(1)
        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0L
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val insideBox = x > rect.left && x < rect.right && y > rect.top && y < rect.bottom
                if (!insideBox) {
                    val color = page.getPixel(x, y)
                    red += Color.red(color)
                    green += Color.green(color)
                    blue += Color.blue(color)
                    count++
                }
                x += stepX
            }
            y += stepY
        }
        if (count == 0L) return Color.WHITE
        return Color.rgb((red / count).toInt(), (green / count).toInt(), (blue / count).toInt())
    }

    private fun luminance(color: Int): Float {
        return (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f
    }

    private fun rectJson(rect: Rect): JSONArray = JSONArray().put(
        rect.left,
    ).put(rect.top).put(rect.right).put(rect.bottom)

    private fun rectJson(rect: RectF): JSONArray =
        JSONArray().put(rect.left.toInt()).put(rect.top.toInt()).put(rect.right.toInt()).put(rect.bottom.toInt())

    private fun buildJson(run: Run, painted: List<PaintedBlock>): String {
        val root = JSONObject()
        root.put("page", JSONObject().put("width", run.pageWidth).put("height", run.pageHeight))
        root.put("engine", run.engine)
        root.put(
            "tiles",
            JSONArray(
                run.runs.map { recognizerRun ->
                    JSONObject()
                        .put("language", recognizerRun.language)
                        .put("score", recognizerRun.score)
                        .put(
                            "read",
                            JSONArray(
                                recognizerRun.tiles.map { tileRun ->
                                    JSONObject()
                                        .put("top", tileRun.top)
                                        .put("height", tileRun.height)
                                        .put("chars", tileRun.text?.text?.length ?: 0)
                                        .put("error", tileRun.error)
                                },
                            ),
                        )
                },
            ),
        )
        root.put("retried", JSONArray(run.retried))
        root.put(
            "guard",
            JSONObject()
                .put("changed", run.guardChanged)
                .put("flagged", JSONArray(run.guardFlagged)),
        )
        root.put(
            "result",
            JSONObject()
                .put("blocks", run.result.blocks.size)
                .put("error", run.result.error ?: JSONObject.NULL)
                .put("note", run.result.note ?: JSONObject.NULL),
        )
        val recognizers = JSONArray()
        for (r in run.runs) {
            for (tileRun in r.tiles) {
                val o = JSONObject().put("language", r.language).put("score", r.score)
                o.put("tileTop", tileRun.top).put("tileHeight", tileRun.height)
                if (tileRun.error != null) o.put("error", tileRun.error)
                val text = tileRun.text
                if (text != null) {
                    o.put("fullText", text.text)
                }
                val blocks = JSONArray()
                text?.textBlocks?.forEach { block ->
                    val bo = JSONObject().put("text", block.text)
                    block.boundingBox?.let { bo.put("rect", rectJson(it)) }
                    val lines = JSONArray()
                    for (line in block.lines) {
                        val lo = JSONObject().put("text", line.text)
                        line.boundingBox?.let { lo.put("rect", rectJson(it)) }
                        val words = JSONArray()
                        for (word in line.elements) {
                            val wo = JSONObject().put("text", word.text)
                            word.boundingBox?.let { wo.put("rect", rectJson(it)) }
                            words.put(wo)
                        }
                        lo.put("words", words)
                        lines.put(lo)
                    }
                    bo.put("lines", lines)
                    blocks.put(bo)
                }
                o.put("blocks", blocks)
                recognizers.put(o)
            }
        }
        root.put("recognizers", recognizers)
        val raw = JSONArray()
        run.raw.forEachIndexed { index, block ->
            raw.put(
                JSONObject()
                    .put("index", index)
                    .put("language", block.language)
                    .put("text", block.text)
                    .put("rect", rectJson(block.box)),
            )
        }
        root.put("raw", raw)
        val units = JSONArray()
        for (unit in run.units) {
            val members = JSONArray()
            unit.members.forEach { members.put(it) }
            units.put(
                JSONObject()
                    .put("language", unit.language)
                    .put("text", unit.text)
                    .put("rect", rectJson(unit.box))
                    .put("members", members),
            )
        }
        root.put("units", units)
        val paintedJson = JSONArray()
        for (b in painted) {
            paintedJson.put(
                JSONObject()
                    .put("text", b.text)
                    .put(
                        "rect",
                        JSONArray().put(b.left.toInt()).put(b.top.toInt()).put(b.right.toInt()).put(b.bottom.toInt()),
                    )
                    .put("fontSize", b.fontSize.toDouble())
                    .put("lines", b.lines)
                    .put("fits", b.fits),
            )
        }
        root.put("painted", paintedJson)
        return root.toString(2)
    }
}

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { cont.resume(it) }
    addOnFailureListener { cont.resumeWithException(it) }
    addOnCanceledListener { cont.cancel() }
}

/**
 * The translation's progress, its failure, or what it left alone. The Arabic itself is drawn on the
 * page, so there is nothing to list here.
 */
@Composable
fun PageTranslationDialog(
    status: String?,
    error: String?,
    onRetry: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        // A tap beside the dialog is a tap meant for the page, not a way to close this: the pass
        // behind it is still running and the dialog says what it is doing.
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("تمام") }
        },
        title = { Text("ترجمة الصفحة") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = error ?: status ?: "مفيش كلام في الصفحة دي",
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                if (onRetry != null) {
                    TextButton(onClick = onRetry) { Text("حاول تاني") }
                }
            }
        },
    )
}
