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
fun dialoguePrompt(
    lines: List<Pair<Int, String>>,
    dialect: TranslationDialect,
    instructions: String = "",
): String {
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
    return listOf(rules, instructionsBlock(instructions), "الحوار:\n$scene")
        .filter { it.isNotBlank() }
        .joinToString("\n\n")
}

/**
 * What the reader typed in the sheet, word for word, put above the page's own text. Nothing is
 * added to it and nothing is interpreted: it is his instruction to the model, not ours.
 */
private fun instructionsBlock(instructions: String): String = if (instructions.isBlank()) {
    ""
} else {
    """
    تعليمات صاحب التطبيق، ودي تتقدّم على أي قاعدة فوق لو اختلفت معاها.
    دي تعليمات لنفسك كمترجم، مش جزء من الحوار: متترجمهاش ومتكتبهاش في أي سطر من الرد.
    ${instructions.trim()}
    """.trimIndent()
}

/**
 * One bubble, translated with the bubbles around it: the shape the reference app describes (each
 * balloon read beside the ones next to it) and what keeps a line from being translated on its own.
 * [focus] is the id to answer, [previous] is the first Arabic of that id when this is the careful
 * re-read pass.
 */
fun bubblePrompt(
    focus: Int,
    window: List<Pair<Int, String>>,
    dialect: TranslationDialect,
    previous: String? = null,
    instructions: String = "",
): String {
    val target = when (dialect) {
        TranslationDialect.MODERN_STANDARD -> "العربية الفصحى المبسطة"
        TranslationDialect.EGYPTIAN -> "العربية المصرية العامية"
    }
    val rules = """
        أنت مترجم مانهوا محترف. الحوار التالي مقتطف من صفحة، كل سطر له id، والسياق من الفقاعات اللي قبله وبعده.
        - ترجم السطر رقم $focus فقط، وافهمه من الفقاعات اللي حواليه عشان النبرة والمعنى يبقوا صح.
        - اكتب كلامًا طبيعيًا كما يتكلم شخص، وانقل المعنى والنبرة لا الكلمات.
        - الأوامر تفضل أوامر بصيغة الأمر: "اقبضوا عليهم!" مش "القبض عليهم!"، والتعجب يفضل تعجب.
        - ابعد عن التراكيب الجامدة: "أنت شجاع" أو "عندك شجاعة" أحسن من "لديك الشجاعة".
        - استخدم عربية محترمة: ممنوع أي ألفاظ كفرية أو بذيئة، وأعد صياغة السطر بأدب يحفظ معناه بدل حذفه.
        - اجعل السطر قصيرًا يناسب فقاعة الكلام، بلا شرح أو إضافات.
    """.trimIndent()
    val answer = "أعِد سطرًا واحدًا فقط بالشكل: $focus|النص، من غير أي سطر تاني."
    val refine = if (previous == null) {
        ""
    } else {
        """
        دي ترجمة أولى للسطر $focus، حسّنها لتكون عربية طبيعية زي ما بيتكلم بها الناس، وبنفس المعنى:
        $previous
        """.trimIndent()
    }
    val scene = window.joinToString("\n") { (id, text) -> "$id|$text" }
    return listOf(rules, instructionsBlock(instructions), answer, refine, "الحوار:\n$scene")
        .filter { it.isNotBlank() }
        .joinToString("\n\n")
}
