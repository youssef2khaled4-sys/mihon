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
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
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

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val translator by lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.ARABIC)
                .build(),
        )
    }

    suspend fun translate(bitmap: Bitmap): List<TranslatedBlock> {
        val width = bitmap.width.coerceAtLeast(1).toFloat()
        val height = bitmap.height.coerceAtLeast(1).toFloat()
        val recognized = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitResult()
        val out = ArrayList<TranslatedBlock>()
        for (block in recognized.textBlocks) {
            val box = block.boundingBox ?: continue
            val raw = block.lines.joinToString(" ") { it.text }.trim()
            if (raw.isEmpty()) continue
            val arabic = runCatching { translator.translate(raw).awaitResult() }.getOrNull()
            if (arabic.isNullOrBlank()) continue
            out += TranslatedBlock(
                text = arabic,
                left = box.left / width,
                top = box.top / height,
                right = box.right / width,
                bottom = box.bottom / height,
            )
        }
        return out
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

/** The Arabic text of the page, in reading order. */
@Composable
fun PageTranslationDialog(blocks: List<TranslatedBlock>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("تمام") }
        },
        title = { Text("ترجمة الصفحة") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (blocks.isEmpty()) {
                    Text("مفيش كلام في الصفحة دي")
                } else {
                    for (b in blocks) {
                        Text(
                            text = b.text,
                            modifier = Modifier.padding(vertical = 4.dp),
                            style = TextStyle(textDirection = TextDirection.Rtl),
                        )
                    }
                }
            }
        },
    )
}
