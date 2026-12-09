package eu.kanade.presentation.reader.translation

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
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
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
 * Arabic. No provider key, no server. The Arabic model downloads once, the first time it is used.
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

    /** What one page produced: the Arabic blocks, and the reason when there are none. */
    data class PageTranslationResult(
        val blocks: List<TranslatedBlock>,
        val error: String? = null,
        val retryable: Boolean = false,
    )

    /**
     * Recognises the page with every script at once and keeps whichever found the most text, so an
     * unlabelled manhwa page is read correctly with one tap: Korean, Japanese, Chinese or Latin.
     */
    suspend fun translate(bitmap: Bitmap, onStatus: (String) -> Unit = {}): PageTranslationResult {
        val width = bitmap.width.coerceAtLeast(1).toFloat()
        val height = bitmap.height.coerceAtLeast(1).toFloat()
        val image = InputImage.fromBitmap(bitmap, 0)
        val runs = coroutineScope {
            recognizers
                .map { r ->
                    async<Pair<Triple<String, Text, Int>?, String?>> {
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
        val best = runs.mapNotNull { it.first }.maxByOrNull { it.third }
        if (best == null) {
            return PageTranslationResult(
                blocks = emptyList(),
                error = "التعرّف على النص فشل: " + recognizerErrors.joinToString(" | "),
            )
        }
        if (best.third < MIN_TEXT) return PageTranslationResult(emptyList())

        try {
            ensureModel(best.first, onStatus)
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

        val translator = try {
            translatorFor(best.first)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return PageTranslationResult(
                blocks = emptyList(),
                error = "محرّك الترجمة لم يبدأ: ${e.javaClass.simpleName}: ${e.message}",
                retryable = true,
            )
        }

        val out = ArrayList<TranslatedBlock>()
        val translateErrors = ArrayList<String>()
        var paragraphs = 0
        for (block in best.second.textBlocks) {
            val box = block.boundingBox ?: continue
            val raw = block.lines.joinToString(" ") { it.text }.trim()
            if (raw.isEmpty()) continue
            paragraphs++
            try {
                val arabic = translator.translate(raw).awaitResult()
                if (arabic.isBlank()) {
                    translateErrors += "نتيجة فاضية"
                    continue
                }
                out += TranslatedBlock(
                    text = arabic,
                    left = box.left / width,
                    top = box.top / height,
                    right = box.right / width,
                    bottom = box.bottom / height,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                translateErrors += "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        val error = if (out.isEmpty() && paragraphs > 0) {
            "الترجمة فشلت لكل الفقرات: " + translateErrors.distinct().take(3).joinToString(" | ")
        } else {
            null
        }
        return PageTranslationResult(out, error, retryable = error != null)
    }
}

/** Draws the Arabic text over the page, in the same place as the original bubbles. */
@Composable
fun TranslationOverlay(blocks: List<TranslatedBlock>, modifier: Modifier = Modifier) {
    if (blocks.isEmpty()) return
    BoxWithConstraints(modifier.fillMaxSize()) {
        val pageWidth = maxWidth
        val pageHeight = maxHeight
        for (b in blocks) {
            Box(
                Modifier
                    .offset(x = pageWidth * b.left, y = pageHeight * b.top)
                    .width(pageWidth * (b.right - b.left))
                    .background(Color.White.copy(alpha = 0.9f))
                    .padding(2.dp),
            ) {
                Text(
                    text = b.text,
                    color = Color.Black,
                    fontSize = 12.sp,
                    style = TextStyle(textDirection = TextDirection.Rtl),
                )
            }
        }
    }
}

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { cont.resume(it) }
    addOnFailureListener { cont.resumeWithException(it) }
    addOnCanceledListener { cont.cancel() }
}

/** The Arabic text of the page, in reading order, with the download progress and the failure reason. */
@Composable
fun PageTranslationDialog(
    blocks: List<TranslatedBlock>,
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
                when {
                    blocks.isNotEmpty() -> {
                        for (b in blocks) {
                            Text(
                                text = b.text,
                                modifier = Modifier.padding(vertical = 4.dp),
                                style = TextStyle(textDirection = TextDirection.Rtl),
                            )
                        }
                    }
                    status != null -> Text(status)
                    error != null -> Text(error)
                    else -> Text("مفيش كلام في الصفحة دي")
                }
                if (onRetry != null) {
                    TextButton(onClick = onRetry) { Text("حاول تاني") }
                }
            }
        },
    )
}
