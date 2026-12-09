package eu.kanade.presentation.reader.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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
    )

    /** A piece of recognised text with the language of the recogniser that found it. */
    private class RawBlock(val language: String, var text: String, var box: Rect)

    /**
     * Recognises the page with every script at once, translates what it found, and keeps each piece
     * with the box it came from. The script that found the most text supplies most blocks; the
     * others still contribute where they found text of their own, so a Korean sound effect on an
     * English page is translated too.
     */
    suspend fun translate(bitmap: Bitmap, onStatus: (String) -> Unit = {}): PageTranslationResult {
        val width = bitmap.width.coerceAtLeast(1).toFloat()
        val height = bitmap.height.coerceAtLeast(1).toFloat()
        val image = InputImage.fromBitmap(bitmap, 0)
        val runs = coroutineScope {
            recognizers
                .map { r ->
                    async<Pair<Triple<String, MlKitText, Int>?, String?>> {
                        try {
                            val text = r.client.process(image).awaitResult()
                            val score = text.textBlocks.sumOf { b -> b.lines.sumOf { it.text.trim().length } }
                            Triple(r.language, text, score) to null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null to "${r.language}: ${e.javaClass.simpleName}: ${e.message}"
                        }
                    }
                }
                .awaitAll()
        }
        val recognizerErrors = runs.mapNotNull { it.second }
        val found = runs.mapNotNull { it.first }.sortedByDescending { it.third }
        val primary = found.firstOrNull()
            ?: return PageTranslationResult(
                blocks = emptyList(),
                error = "التعرّف على النص فشل: " + recognizerErrors.joinToString(" | "),
                retryable = true,
            )
        if (primary.third < MIN_TEXT) return PageTranslationResult(emptyList())

        val raw = ArrayList<RawBlock>()
        val unplaceable = ArrayList<String>()
        collect(primary.first, primary.second, raw, unplaceable)
        // The other scripts only add what the winning one missed, and only when they found enough
        // text of their own that it is unlikely to be noise from the wrong script.
        val secondaryFloor = (primary.third / 3).coerceAtLeast(MIN_TEXT)
        for ((language, text, score) in found.drop(1)) {
            if (score < secondaryFloor) continue
            val extra = ArrayList<RawBlock>()
            collect(language, text, extra, unplaceable)
            for (block in extra) {
                if (raw.any { overlaps(it.box, block.box) }) continue
                raw += block
            }
        }
        if (raw.isEmpty()) return PageTranslationResult(emptyList())

        val units = mergeBubbles(raw)
        val out = ArrayList<TranslatedBlock>()
        val failures = ArrayList<String>()
        for (unit in units) {
            try {
                ensureModel(unit.language, onStatus)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return PageTranslationResult(
                    blocks = emptyList(),
                    error = "موديل الترجمة مش متحمّل: ${e.javaClass.simpleName}: ${e.message}",
                    retryable = true,
                )
            }
            onStatus("بترجم الصفحة...")
            val arabic = translateBlock(unit.language, unit.text, failures)
            if (arabic.isNullOrBlank()) {
                failures += "«${unit.text.take(28)}»"
                continue
            }
            out += TranslatedBlock(
                text = arabic,
                left = unit.box.left / width,
                top = unit.box.top / height,
                right = unit.box.right / width,
                bottom = unit.box.bottom / height,
            )
        }
        val error = if (out.isEmpty()) {
            "الترجمة فشلت لكل الفقرات: " + failures.distinct().take(3).joinToString(" | ")
        } else {
            null
        }
        return PageTranslationResult(
            blocks = out,
            error = error,
            retryable = out.isEmpty(),
            note = if (out.isEmpty()) null else skippedNote(unplaceable, failures),
        )
    }

    /** Collects one recogniser's blocks, with the box of each block or of the lines inside it. */
    private fun collect(
        language: String,
        text: MlKitText,
        into: MutableList<RawBlock>,
        unplaceable: MutableList<String>,
    ) {
        for (block in text.textBlocks) {
            val line = block.lines.joinToString(" ") { it.text }.trim()
            val box = boxOf(block)
            if (box == null) {
                if (line.isNotEmpty()) unplaceable += line
                continue
            }
            if (line.isEmpty()) continue
            into += RawBlock(language, line, box)
        }
    }

    /**
     * The box to paint: the block's own box, or the union of its lines' boxes when ML Kit gives the
     * block none, or of its words' boxes when the lines have none either. Painting only part of a
     * bubble leaves the original text showing around the Arabic, so this never returns a line box
     * for a block that spans several lines.
     */
    private fun boxOf(block: MlKitText.TextBlock): Rect? {
        block.boundingBox?.let { return Rect(it) }
        val lines = block.lines.mapNotNull { it.boundingBox }
        if (lines.isNotEmpty()) return union(lines)
        val words = block.lines.flatMap { it.elements }.mapNotNull { it.boundingBox }
        return if (words.isEmpty()) null else union(words)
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
            val host = out.lastOrNull { it.language == block.language && sameBubble(it.box, block.box) }
            if (host == null) {
                out += RawBlock(block.language, block.text, Rect(block.box))
            } else {
                host.text = host.text + " " + block.text
                host.box.union(block.box)
            }
        }
        return out
    }

    private fun sameBubble(a: Rect, b: Rect): Boolean {
        val overlap = min(a.right, b.right) - max(a.left, b.left)
        val narrower = min(a.width(), b.width()).coerceAtLeast(1)
        if (overlap < 0.5f * narrower) return false
        val gap = b.top - a.bottom
        val shorter = min(a.height(), b.height()).coerceAtLeast(1)
        return gap <= max(6f, 0.6f * shorter)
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

    /** Whether [b] sits mostly on top of [a], in which case the same bubble was read twice. */
    private fun overlaps(a: Rect, b: Rect): Boolean {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0 || h <= 0) return false
        val area = (b.width().coerceAtLeast(1) * b.height().coerceAtLeast(1)).toFloat()
        return (w * h) / area > 0.4f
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
    fun renderOverlay(page: Bitmap, blocks: List<TranslatedBlock>): ByteArray? {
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
            drawBlock(canvas, page, rect, b.text)
        }
        val bytes = ByteArrayOutputStream()
        return if (out.compress(Bitmap.CompressFormat.PNG, 100, bytes)) bytes.toByteArray() else null
    }

    private fun drawBlock(canvas: Canvas, page: Bitmap, rect: RectF, text: String) {
        val background = sampleBackground(page, rect)
        val dark = luminance(background) < 0.5f
        val pad = (min(rect.width(), rect.height()) * 0.10f).coerceAtLeast(3f)
        var box = RectF(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad)

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) Color.WHITE else Color.BLACK
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val availableWidth = (box.width() - 2 * pad).toInt().coerceAtLeast(8)
        var size = min(box.height() * 0.9f, box.width() * 0.5f).coerceAtLeast(9f)
        var layout = layoutOf(text, paint, size, availableWidth)
        while (size > 7f && layout.height > box.height() - 2 * pad) {
            size *= 0.9f
            layout = layoutOf(text, paint, size, availableWidth)
        }
        // A long line in a tight bubble would still be too tall: grow the fill downwards instead of
        // cutting a word, keeping the whole thing on the page.
        if (layout.height > box.height() - 2 * pad) {
            val needed = layout.height + 2 * pad
            val top = box.centerY() - needed / 2f
            val bottom = top + needed
            box = RectF(box.left, top.coerceAtLeast(0f), box.right, bottom.coerceAtMost(page.height.toFloat()))
        }

        val radius = (pad * 1.4f).coerceAtLeast(4f)
        canvas.drawRoundRect(
            box,
            radius,
            radius,
            Paint().apply {
                color = background
                isAntiAlias = true
            },
        )
        canvas.save()
        canvas.translate(box.left + pad, box.centerY() - layout.height / 2f)
        layout.draw(canvas)
        canvas.restore()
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
