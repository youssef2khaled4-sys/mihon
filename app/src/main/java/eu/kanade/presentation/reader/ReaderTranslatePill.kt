package eu.kanade.presentation.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * The reading screen's floating controls in one pill: the auto page turn on one side, the translate
 * control in the middle, the translation settings on the other. One tap on the middle translates the
 * page on screen, the next puts the original back, and a long press opens the diagnostic. The glyphs
 * are drawn here rather than pulled from an icon pack, so the pill carries the app's own styling.
 */
@Composable
fun ReaderTranslatePill(
    translated: Boolean,
    autoTurn: Boolean,
    correcting: Boolean,
    onTranslate: () -> Unit,
    onTranslateLongClick: () -> Unit,
    onAutoTurnToggle: () -> Unit,
    onCorrectToggle: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        contentColor = onSurface,
        tonalElevation = 3.dp,
        shadowElevation = 2.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PlayGlyph(
                filled = autoTurn,
                tint = if (autoTurn) MaterialTheme.colorScheme.primary else quiet,
                description = if (autoTurn) {
                    "تقليب الصفحات تلقائيًا شغال"
                } else {
                    "تقليب الصفحات تلقائيًا مقفول"
                },
                onClick = onAutoTurnToggle,
            )
            if (translated) {
                Text(
                    text = "صحّح",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (correcting) MaterialTheme.colorScheme.primary else quiet,
                    modifier = Modifier
                        .pointerInput(Unit) { detectTapGestures(onTap = { onCorrectToggle() }) }
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                )
            }
            Text(
                text = if (translated) "الأصلي" else "ترجمة",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { onTranslate() }, onLongPress = { onTranslateLongClick() })
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
            SlidersGlyph(
                tint = quiet,
                description = "إعدادات الترجمة",
                onClick = onSettings,
            )
        }
    }
}

@Composable
private fun PlayGlyph(
    filled: Boolean,
    tint: Color,
    description: String,
    onClick: () -> Unit,
) {
    Canvas(
        modifier = Modifier
            .size(44.dp)
            .pointerInput(Unit) { detectTapGestures { onClick() } }
            .semantics { contentDescription = description },
    ) {
        val w = size.width
        val h = size.height
        val triangle = Path().apply {
            moveTo(w * 0.38f, h * 0.30f)
            lineTo(w * 0.38f, h * 0.70f)
            lineTo(w * 0.66f, h * 0.50f)
            close()
        }
        drawPath(
            triangle,
            color = tint,
            style = if (filled) {
                androidx.compose.ui.graphics.drawscope.Fill
            } else {
                androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5f * density)
            },
        )
    }
}

@Composable
private fun SlidersGlyph(
    tint: Color,
    description: String,
    onClick: () -> Unit,
) {
    Canvas(
        modifier = Modifier
            .size(44.dp)
            .pointerInput(Unit) { detectTapGestures { onClick() } }
            .semantics { contentDescription = description },
    ) {
        val w = size.width
        val h = size.height
        val rows = listOf(0.34f to 0.62f, 0.50f to 0.38f, 0.66f to 0.55f)
        for ((y, knob) in rows) {
            drawLine(
                color = tint,
                start = Offset(w * 0.28f, h * y),
                end = Offset(w * 0.72f, h * y),
                strokeWidth = 2.2f * density,
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = tint,
                radius = 3.2f * density,
                center = Offset(w * (0.28f + 0.44f * knob), h * y),
            )
        }
    }
}

/**
 * The chapter pass, said quietly: pages done out of total, and a cross to stop it. It sits away from
 * the page and never takes a tap meant for the reader.
 */
@Composable
fun ChapterPassChip(
    done: Int,
    total: Int,
    note: String?,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        tonalElevation = 2.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.padding(start = 14.dp, top = 5.dp, bottom = 5.dp)) {
                Text(
                    text = "الترجمة $done/$total",
                    style = MaterialTheme.typography.labelMedium,
                )
                // Only while it is true: a provider that is making us wait, in one quiet line.
                if (note != null) {
                    Text(
                        text = note,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            Text(
                text = "✕",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier
                    .pointerInput(Unit) { detectTapGestures { onStop() } }
                    .semantics { contentDescription = "وقّف ترجمة الفصل" }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}
