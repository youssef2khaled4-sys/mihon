package eu.kanade.presentation.reader.translation

/** How the drawn Arabic is lettered. */
enum class LetteringFont(val label: String) {
    DEFAULT_BOLD("الافتراضي (عريض)"),
    SANS("بدون زخرفة"),
    SERIF("بخط النسخ"),
    MONO("عرض ثابت"),
}

/** What colour the drawn Arabic is, or the colour the bubble itself asks for. */
enum class LetteringColour(val label: String) {
    ORIGINAL("الأصلي"),
    BLACK("أسود"),
    WHITE("أبيض"),
    YELLOW("أصفر"),
}

/** What sits behind the drawn Arabic: nothing, or the bubble's own sampled colour. */
enum class LetteringFill(val label: String) {
    PAPER("لون الفقاعة"),
    TRANSPARENT("من غير خلفية"),
}

/** Letter case of the drawn text. Arabic has no case, so this only touches Latin left in a line. */
enum class LetterCase(val label: String) {
    ORIGINAL("الأصلي"),
    UPPER("ABC"),
    LOWER("abc"),
    TITLE("Abc"),
}

/**
 * Everything the translate sheet sets, in one value, so the reader and the drawing step agree.
 * [quality] is the reading dial: 0 is the fast pass, 100 is the careful one that re-reads each line
 * and reworks it, and the careful pass only runs at the top of the dial.
 */
data class TranslationLook(
    val font: LetteringFont = LetteringFont.DEFAULT_BOLD,
    val colour: LetteringColour = LetteringColour.ORIGINAL,
    val sizePercent: Int = 100,
    val letterCase: LetterCase = LetterCase.ORIGINAL,
    val quality: Int = 60,
    val showBeforeTranslation: Boolean = false,
    val autoPageTurn: Boolean = false,
    val fromLanguage: String = "auto",
    val fill: LetteringFill = LetteringFill.PAPER,
    /** His own instruction to the model, sent with every page. Empty means nothing is added. */
    val instructions: String = "",
) {
    /** The careful re-read only runs when the dial is at its quality end. */
    val careful: Boolean get() = quality >= 80
}
