package eu.kanade.presentation.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/**
 * What a word in a translated balloon should say instead.
 *
 * The balloon is shown so he can see where the word sits, the tapped word is named above the field,
 * and what he types is remembered for every page after this one. It is the only way into the
 * correction list: no settings screen, just the word he is looking at.
 */
@Composable
fun WordCorrectionDialog(
    balloon: String,
    word: String,
    source: String = "",
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var typed by remember(word) { mutableStateOf(word) }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = true),
        title = { Text("صحّح الكلمة") },
        text = {
            Column {
                Text(
                    text = balloon,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (source.isNotBlank()) {
                    Text(
                        text = "اللي قُرئ: $source",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Text(
                    text = "الكلمة: $word",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 12.dp),
                )
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    singleLine = true,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    text = "هتتصلّح في كل الصفحات الجاية.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(typed) }, enabled = typed.isNotBlank()) {
                Text("تمام")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("إلغاء") }
        },
    )
}
