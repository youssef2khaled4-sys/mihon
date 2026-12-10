package eu.kanade.presentation.reader.translation

/** How the translated dialogue should read. Switching it is a one-line change, nothing else. */
enum class TranslationDialect {
    MODERN_STANDARD,
    EGYPTIAN,
}

/** The dialect used for page translation. */
val DIALECT: TranslationDialect = TranslationDialect.MODERN_STANDARD

/**
 * The request shape for a model that can follow instructions: the page's dialogue as one scene, in
 * reading order, one id per line, and one instruction covering tone, names and bubble length.
 *
 * The on-device ML Kit translator used by [PageTranslator] takes a plain string, has no prompt, no
 * temperature and a single Arabic model, so it only uses the scene text: the lines are sent joined
 * in reading order. This function is the shape to send when a generative backend is configured, so
 * that adding one needs no other change.
 */
fun dialoguePrompt(lines: List<Pair<Int, String>>, dialect: TranslationDialect): String {
    val target = when (dialect) {
        TranslationDialect.MODERN_STANDARD -> "العربية الفصحى المبسطة"
        TranslationDialect.EGYPTIAN -> "العربية المصرية العامية"
    }
    val rules = """
        أنت مترجم مانهوا محترف. حوّل الحوار التالي إلى $target كما تُقرأ القصص المصورة:
        - ترجم كل سطر إلى كلام طبيعي مفهوم، وانقل المعنى والنبرة لا الكلمات.
        - حافظ على الأسماء وألقاب الاحترام ونبرة المشهد.
        - اجعل كل سطر قصيرًا يناسب فقاعة الكلام، بلا شرح أو إضافات.
        - الأوامر تفضل أوامر بصيغة الأمر: "اقبضوا عليهم!" مش "القبض عليهم!"، والتعجب يفضل تعجب.
        - ابعد عن التراكيب الجامدة: "أنت شجاع" أو "عندك شجاعة" أحسن من "لديك الشجاعة".
        - استخدم عربية محترمة: ممنوع أي ألفاظ كفرية أو بذيئة، وأعد صياغة السطر بأدب يحفظ معناه بدل حذفه.
        - أعِد سطرًا واحدًا لكل id بالترتيب وبالشكل: id|النص. لا تزد أو تنقص أو تدمج أي id.
    """.trimIndent()
    val scene = lines.joinToString("\n") { (id, text) -> "$id|$text" }
    return rules + "\n\nالحوار:\n" + scene
}
