package eu.kanade.presentation.reader.translation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * The translation engine setting: which backend translates the page, the user's own key for the
 * generative one, a way to test that key and a way to remove it.
 */
@Composable
fun TranslationEngineDialog(
    engine: TranslationEngine,
    hasKey: Boolean,
    autoNext: Boolean,
    onAutoNextChange: (Boolean) -> Unit,
    careful: Boolean,
    onCarefulChange: (Boolean) -> Unit,
    onEngineChange: (TranslationEngine) -> Unit,
    onSave: (String) -> Unit,
    onRemove: () -> Unit,
    onTest: suspend (String) -> String?,
    onDismiss: () -> Unit,
) {
    var key by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("إعدادات الترجمة") },
        text = {
            Column {
                Text(
                    text = "المحرك الحالي: ${engine.label}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TranslationEngine.entries.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onEngineChange(option) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = engine == option, onClick = { onEngineChange(option) })
                        Text(text = option.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (engine == TranslationEngine.AI_KEY) {
                    GeminiTranslator.model?.let { id ->
                        Text(
                            text = "الموديل: $id",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                Text(
                    text = if (engine == TranslationEngine.AI_KEY && !hasKey && key.isNotBlank()) {
                        "المفتاح اللي كتبته لسه مش متحفظ، دوس حفظ."
                    } else if (engine == TranslationEngine.AI_KEY && !hasKey) {
                        "مفيش مفتاح محفوظ، فهيترجم أونلاين لحد ما تحفظ مفتاح."
                    } else {
                        "لو المحرك اللي مختاره فشل، بيرجع للأونلاين وبعدها للترجمة على الجهاز، مش بيفشل الصفحة."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onAutoNextChange(!autoNext) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Switch(checked = autoNext, onCheckedChange = { onAutoNextChange(it) })
                    Text(
                        text = "ترجمة الصفحات اللي بعدها تلقائيًا",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onCarefulChange(!careful) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Switch(checked = careful, onCheckedChange = { onCarefulChange(it) })
                    Text(
                        text = "مراجعة تانية أدق (أبطأ، بضعف التكلفة، على مفتاحك بس)",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                Text(
                    text = "الأونلاين بيبعت نص الصفحة لجوجل. لو عايز كل حاجة على الجهاز اختار «على الجهاز (ML Kit)».",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
                OutlinedTextField(
                    value = key,
                    onValueChange = {
                        key = it
                        status = null
                    },
                    label = { Text("مفتاح Gemini") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                )
                status?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(key)
                    key = ""
                    status = "اتحفظ المفتاح"
                },
                enabled = key.isNotBlank(),
            ) {
                Text("حفظ")
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        if (key.isBlank()) {
                            status = "اكتب المفتاح الأول"
                        } else {
                            testing = true
                            status = "بختبر المفتاح..."
                            scope.launch {
                                val error = onTest(key)
                                status = if (error == null) {
                                    "المفتاح شغال"
                                } else {
                                    "المفتاح مش شغال.\n$error"
                                }
                                testing = false
                            }
                        }
                    },
                    enabled = !testing,
                ) {
                    Text("اختبار المفتاح")
                }
                if (hasKey) {
                    TextButton(
                        onClick = {
                            onRemove()
                            status = "اتحذف المفتاح"
                        },
                    ) {
                        Text("حذف المفتاح")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("إغلاق")
                }
            }
        },
    )
}
