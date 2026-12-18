package eu.kanade.presentation.reader.translation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * The translate sheet: the engine and its own status card, how pictures are read and lettered, the
 * page-turn toggle, and one primary button that changes with what is missing.
 */
@Composable
fun TranslationEngineDialog(
    engine: TranslationEngine,
    hasKey: Boolean,
    keys: List<String>,
    activeKey: Int,
    look: TranslationLook,
    onLookChange: (TranslationLook) -> Unit,
    onEngineChange: (TranslationEngine) -> Unit,
    onSave: (String) -> Unit,
    onRemoveKey: (Int) -> Unit,
    onUseKey: (Int) -> Unit,
    onTest: suspend (String) -> String?,
    onAutoNextChange: (Boolean) -> Unit,
    autoNext: Boolean,
    freeFallback: Boolean,
    onFreeFallbackChange: (Boolean) -> Unit,
    freeEngine: FreeEngine,
    onFreeEngineChange: (FreeEngine) -> Unit,
    onTranslateAgain: () -> Unit,
    onShowOriginal: () -> Unit,
    onDismiss: () -> Unit,
) {
    var key by remember { mutableStateOf("") }
    // The sheet keeps its own copy of what is chosen, so a tap, a drag or a switch shows its own
    // result immediately instead of waiting for the screen behind it to recompose.
    var sheet by remember { mutableStateOf(look) }
    val update: (TranslationLook) -> Unit = {
        sheet = it
        onLookChange(it)
    }
    var autoNextOn by remember { mutableStateOf(autoNext) }
    var freeFallbackOn by remember { mutableStateOf(freeFallback) }
    var freeEngineNow by remember { mutableStateOf(freeEngine) }
    var typed by remember(sheet.instructions) { mutableStateOf(sheet.instructions) }
    var status by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = {
            // Text he typed and did not save is kept rather than thrown away with the sheet.
            if (typed != sheet.instructions) update(sheet.copy(instructions = typed))
            onDismiss()
        },
        title = { Text("الترجمة") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                // From / To
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("من", style = MaterialTheme.typography.labelSmall)
                        Text(
                            if (sheet.fromLanguage == "auto") "اكتشاف اللغة" else sheet.fromLanguage,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    TextButton(
                        onClick = {
                            update(sheet.copy(fromLanguage = if (sheet.fromLanguage == "auto") "en" else "auto"))
                        },
                    ) {
                        Text("⇄")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("إلى", style = MaterialTheme.typography.labelSmall)
                        Text("العربية", style = MaterialTheme.typography.bodyMedium)
                    }
                }

                SectionTitle("الترجمة بـ")
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TranslationEngine.entries.forEach { option ->
                        Choice(
                            label = option.shortLabel,
                            selected = engine == option,
                            modifier = Modifier.weight(1f),
                            onClick = { onEngineChange(option) },
                        )
                    }
                }

                // The card for the chosen engine, saying what actually happens to the page.
                Card {
                    when (engine) {
                        TranslationEngine.ONLINE -> {
                            Text("ترجمة أونلاين مجانية", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "جوجل، وكل فقاعة بتتقرأ جنب اللي حواليها. النص والكلمات اللي في الصور " +
                                    "بيتبعتوا لجوجل، ومفيش أي حاجة تانية عن الصفحة بتتبعت.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TranslationEngine.DEVICE -> {
                            Text("على الجهاز", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "موديل الترجمة بيتحمّل مرة واحدة على الموبايل، وبعدها بيشتغل من غير نت " +
                                    "ومفيش حاجة بتطلع من الموبايل. أول صفحة بتستنى التحميل.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TranslationEngine.AI_KEY -> {
                            Text("موديلك انت", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (hasKey) {
                                    "المفتاح متحفظ. الموديل اللي مفتاحك بيقبله: " +
                                        (GeminiTranslator.model ?: "لسه بيتحدد")
                                } else {
                                    "مفتاحك انت، Gemini أو أي خدمة بتتكلم بروتوكول OpenAI. ضيف مفتاح من تحت."
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                if (engine == TranslationEngine.AI_KEY) {
                    // Every key he stored, which one is working, and how many are left after it.
                    if (keys.isNotEmpty()) {
                        Text(
                            text = "المفاتيح: ${keys.size} · بستخدم المفتاح ${activeKey + 1} · " +
                                "فاضل ${(keys.size - activeKey - 1).coerceAtLeast(0)}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Text(
                            text = "لما مفتاح يوصل لحد الطلبات، التطبيق بيستنى ويعيد عليه لوحده. لو فضل " +
                                "رافض، بدّل مفتاح من القائمة. التبديل لوحده بيحصل بس لما المفتاح يبقى غلط أو " +
                                "ملوش صلاحية أو الموديل مش عنده.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        keys.forEachIndexed { index, stored ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "مفتاح ${index + 1} · ${maskedKey(stored)}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    if (index == activeKey) {
                                        Text(
                                            text = "شغّال دلوقتي",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                if (index != activeKey) {
                                    TextButton(
                                        onClick = {
                                            onUseKey(index)
                                            status = "بقى بيستخدم مفتاح ${index + 1}"
                                        },
                                    ) {
                                        Text("استخدمه")
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        onRemoveKey(index)
                                        status = "اتحذف مفتاح ${index + 1}"
                                    },
                                ) {
                                    Text("حذف")
                                }
                            }
                        }
                    }
                    SwitchRow(
                        title = "كمّل بالمترجم المجاني لما المفاتيح تخلص",
                        body = "لو مفتاحك رفض الطلبات، الصفحة تتترجم بمترجم Google المجاني بدل ما " +
                            "توقف على ترجمة الجهاز. الجودة أقل والنص بيطلع من الموبايل للخدمة المجانية.",
                        checked = freeFallbackOn,
                        onChange = {
                            freeFallbackOn = it
                            onFreeFallbackChange(it)
                        },
                    )
                    if (freeFallbackOn) {
                        Text(
                            text = "المترجم المجاني",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        // Every engine in the list, with the line that says where the page text goes.
                        FreeEngine.entries.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                pair.forEach { option ->
                                    Choice(
                                        label = option.label,
                                        selected = freeEngineNow == option,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            freeEngineNow = option
                                            onFreeEngineChange(option)
                                        },
                                    )
                                }
                            }
                        }
                        Text(
                            text = freeEngineNow.where,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    OutlinedTextField(
                        value = key,
                        onValueChange = {
                            key = it
                            status = null
                        },
                        label = { Text("ضيف مفتاح Gemini جديد") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                    )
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
                                        status = if (error == null) "المفتاح شغال" else "المفتاح مش شغال.\n$error"
                                        testing = false
                                    }
                                }
                            },
                            enabled = !testing,
                        ) {
                            Text("اختبار المفتاح")
                        }
                        TextButton(
                            onClick = {
                                onSave(key)
                                key = ""
                                status = "اتضاف المفتاح"
                            },
                            enabled = key.isNotBlank(),
                        ) {
                            Text("إضافة")
                        }
                    }
                }
                status?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                SectionTitle("تعليماتك للموديل")
                Text(
                    "اكتب هنا أي حاجة عايز الموديل يعملها في كل صفحة: كلمة متتترجمش، أو اسم يتكتب بشكل " +
                        "معين. بتتبعت مع كل طلب زي ما كتبتها.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = typed,
                    onValueChange = {
                        typed = it
                        status = null
                    },
                    label = { Text("تعليمات الترجمة (اختياري)") },
                    placeholder = {
                        Text("مثال: سيب كلمة \"الأخ\" زي ما هي، واكتب الاسم \"شاماس\" بالشكل ده")
                    },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                )
                Row {
                    TextButton(
                        onClick = {
                            update(sheet.copy(instructions = typed))
                            status = "اتحفظت التعليمات"
                        },
                        enabled = typed != sheet.instructions,
                    ) {
                        Text("حفظ التعليمات")
                    }
                    if (sheet.instructions.isNotBlank()) {
                        TextButton(
                            onClick = {
                                typed = ""
                                update(sheet.copy(instructions = ""))
                                status = "اتشالت التعليمات"
                            },
                        ) {
                            Text("مسح")
                        }
                    }
                }
                Text(
                    "بتتبعت لموديل مفتاحك. الترجمة الأونلاين المجانية خدمة ترجمة مش موديل، مفيش عندها مكان " +
                        "للتعليمات، فبتتجاهلها.",
                    style = MaterialTheme.typography.bodySmall,
                )

                SectionTitle("الصور")
                Text("قراءة الصور", style = MaterialTheme.typography.bodyMedium)
                // The dial is the careful re-read, and the re-read only exists on his own key. With
                // the other two engines it would be a control that lies, so it says so instead.
                val dialWorks = engine == TranslationEngine.AI_KEY && hasKey
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("سريع", style = MaterialTheme.typography.labelSmall)
                    Slider(
                        value = sheet.quality.toFloat(),
                        onValueChange = { update(sheet.copy(quality = it.toInt())) },
                        valueRange = 0f..100f,
                        enabled = dialWorks,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                    )
                    Text("إتقان", style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    text = qualityName(sheet.quality),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = if (dialWorks) {
                        "قراءة أدق لكل سطر، وبيرجع يقرأ السطر أكبر لو مش متأكد: أقل سطور بتتوه، " +
                            "من ثانيتين لستة في الصفحة. الطرف التاني أسرع وأخف."
                    } else {
                        "المستوى ده بيشتغل مع مفتاحك بس، لأنه بيخلي المحرك يقرا الفقاعة مرتين. " +
                            "أونلاين وعلى الجهاز بيترجموا مرة واحدة."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("خط الترجمة", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(sheet.font.label, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LetteringFont.entries.forEach { option ->
                        Choice(
                            label = option.label,
                            selected = sheet.font == option,
                            modifier = Modifier.weight(1f),
                            onClick = { update(sheet.copy(font = option)) },
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("لون الترجمة", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(sheet.colour.label, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LetteringColour.entries.forEach { option ->
                        Choice(
                            label = option.label,
                            selected = sheet.colour == option,
                            modifier = Modifier.weight(1f),
                            onClick = { update(sheet.copy(colour = option)) },
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("خلفية الترجمة", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(sheet.fill.label, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LetteringFill.entries.forEach { option ->
                        Choice(
                            label = option.label,
                            selected = sheet.fill == option,
                            modifier = Modifier.weight(1f),
                            onClick = { update(sheet.copy(fill = option)) },
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("حجم الترجمة", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text("${sheet.sizePercent}%", style = MaterialTheme.typography.bodyMedium)
                }
                Slider(
                    value = sheet.sizePercent.toFloat(),
                    onValueChange = { update(sheet.copy(sizePercent = it.toInt())) },
                    valueRange = 60f..130f,
                )
                Text(
                    text = "100% هو أكبر حجم بيدخل في الفقاعة، وأقل منه بيصغّر العربي جواها. فوق الـ100 " +
                        "الخلفية بتكبر مع الكلام جوه الفقاعة.",
                    style = MaterialTheme.typography.bodySmall,
                )

                Text("حالة الأحرف", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "زي ما الصورة اتكتبت: الحروف الكبيرة بتفضل كبيرة.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LetterCase.entries.forEach { option ->
                        Choice(
                            label = option.label,
                            selected = sheet.letterCase == option,
                            modifier = Modifier.weight(1f),
                            onClick = { update(sheet.copy(letterCase = option)) },
                        )
                    }
                }

                SwitchRow(
                    title = "اعرض الصور قبل ما تترجم",
                    body = "لو قافل، الصورة بتفضل مغبشة لحد ما ترجمتها تجهز.",
                    checked = sheet.showBeforeTranslation,
                    onChange = { update(sheet.copy(showBeforeTranslation = it)) },
                )
                SwitchRow(
                    title = "ترجمة الصفحات اللي بعدها تلقائيًا",
                    body = "لما تنتقل لصفحة جديدة بتترجم لوحدها، من غير ما تدوس ترجمة.",
                    checked = autoNextOn,
                    onChange = {
                        autoNextOn = it
                        onAutoNextChange(it)
                    },
                )
                SwitchRow(
                    title = "تقليب الصفحات تلقائيًا",
                    body = "بينقل للصفحة اللي بعدها لوحده بعد ما ترجمتها تجهز، وبيقف لو لمست الشاشة.",
                    checked = sheet.autoPageTurn,
                    onChange = { update(sheet.copy(autoPageTurn = it)) },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    when {
                        engine == TranslationEngine.AI_KEY && !hasKey -> status = "ضيف مفتاحك من فوق الأول"
                        else -> {
                            onDismiss()
                            onTranslateAgain()
                        }
                    }
                },
            ) {
                Text(
                    when {
                        engine == TranslationEngine.AI_KEY && !hasKey -> "ضيف مفتاح"
                        engine == TranslationEngine.DEVICE -> "اختار موديل / ترجم"
                        else -> "ترجم تاني"
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = {
                onDismiss()
                onShowOriginal()
            }) {
                Text("اعرض الأصل")
            }
        },
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.medium)
            .padding(10.dp),
    ) {
        content()
    }
}

@Composable
private fun Choice(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        textAlign = TextAlign.Center,
        color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        modifier = modifier
            .padding(vertical = 2.dp)
            .background(
                if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                MaterialTheme.shapes.small,
            )
            .clickable { onClick() }
            .padding(vertical = 6.dp, horizontal = 4.dp),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    body: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(body, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** A key is never shown again, only enough of its tail to tell two of them apart. */
private fun maskedKey(key: String): String =
    if (key.length <= 4) "••••" else "••••" + key.takeLast(4)

/** The reading dial's stop, named the way the sheet names it. */
private fun qualityName(quality: Int): String = when {
    quality >= 80 -> "متأني"
    quality >= 40 -> "متوازن"
    else -> "سريع"
}

private val TranslationEngine.shortLabel: String
    get() = when (this) {
        TranslationEngine.ONLINE -> "أونلاين"
        TranslationEngine.DEVICE -> "على الجهاز"
        TranslationEngine.AI_KEY -> "مفتاحي"
    }
