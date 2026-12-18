package eu.kanade.presentation.reader.translation

import android.content.Context

/** Which translator reads the page. */
enum class TranslationEngine(val label: String) {
    ONLINE("أونلاين (Google)"),
    DEVICE("على الجهاز (ML Kit)"),
    AI_KEY("مفتاحي (Gemini)"),
    ;

    companion object {
        fun from(name: String?): TranslationEngine = entries.firstOrNull { it.name == name } ?: ONLINE
    }
}

/** Which free translator the reader uses when his own keys cannot do the page. */
enum class FreeEngine(val label: String, val where: String) {
    MICROSOFT(
        "مايكروسوفت",
        "النص بيتبعت لمايكروسوفت (Bing). عربي نضيف، وهو اللي جربته وطلع الأفضل.",
    ),
    GOOGLE(
        "جوجل",
        "النص بيتبعت لجوجل. أسرع وأثبت، عربيته نضيفة.",
    ),
    YANDEX(
        "ياندكس",
        "النص بيتبعت لياندكس. حرفي شوية في العربي، ومحتاج مفتاح من Yandex Cloud " +
            "لأن النسخة المجانية القديمة اتقفلت — لحد ما تضيف المفتاح الصفحة بتتترجم بجوجل.",
    ),
    CAIYUN(
        "كاييون",
        "النص بيتبعت لكاييون. مترجم صيني مش بيدعم الترجمة للعربي خالص، " +
            "فمش هيترجم هنا — الصفحة بتتترجم بجوجل.",
    ),
    ;

    companion object {
        fun from(name: String?): FreeEngine = entries.firstOrNull { it.name == name } ?: MICROSOFT
    }
}

/** Which engine the reader uses. Not a secret, so it lives in plain preferences. */
object TranslationSettings {
    private const val CACHE_VERSION = 10

    private const val PREFS = "translation_engine"
    private const val PREF_ENGINE = "engine"
    private const val PREF_AUTO_NEXT = "auto_next"
    private const val PREF_GEMINI_MODEL = "gemini_model"
    private const val PREF_CAREFUL = "careful_reread"
    private const val PREF_FILL_DEFAULTED = "fill_default_paper"
    private const val PREF_CACHE_VERSION = "translation_cache_version"
    private const val PREF_COLOUR_DEFAULTED = "colour_default_original"
    private const val PREF_INSTRUCTIONS = "instructions"
    private const val PREF_FREE_FALLBACK = "free_fallback"
    private const val PREF_FREE_ENGINE = "free_engine"

    /**
     * Drops everything an older build cached, once, so a page he already read is translated again
     * with the current pipeline instead of showing the text it was drawn with months of builds ago.
     * The stores are keyed by version too; this also reclaims the disk the old entries hold.
     */
    fun migrateCache(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(PREF_CACHE_VERSION, 0) >= CACHE_VERSION) return
        TranslationStore.clear(context)
        prefs.edit().putInt(PREF_CACHE_VERSION, CACHE_VERSION).apply()
    }

    fun engine(context: Context): TranslationEngine = TranslationEngine.from(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_ENGINE, null),
    )

    /**
     * Whether he has picked an engine in the sheet, which is the only place that writes it and the
     * only place the card saying what the engine does with the page is on screen. A chapter pass
     * spends requests, so it never runs on an engine nobody picked.
     */
    fun hasChosenEngine(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(PREF_ENGINE)

    /** Whether the pages he moves to are translated too while translation is on. On by default. */
    fun autoNext(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_AUTO_NEXT, true)

    fun setAutoNext(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_AUTO_NEXT, on)
            .apply()
    }

    /** The whole translate sheet, read once and written back as one value. */
    fun look(context: Context): TranslationLook {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return TranslationLook(
            font = LetteringFont.entries.firstOrNull { it.name == prefs.getString("font", null) }
                ?: LetteringFont.DEFAULT_BOLD,
            // Automatic is black on a light bubble and white on a dark one, and nothing else. A
            // stored colour from an earlier build (the yellow he was left fighting with) is cleared
            // once; the palette stays in the sheet for whenever he wants it.
            colour = if (prefs.getBoolean(PREF_COLOUR_DEFAULTED, false)) {
                LetteringColour.entries.firstOrNull { it.name == prefs.getString("colour", null) }
                    ?: LetteringColour.ORIGINAL
            } else {
                LetteringColour.ORIGINAL
            },
            sizePercent = prefs.getInt("size_percent", 100),
            letterCase = LetterCase.entries.firstOrNull { it.name == prefs.getString("letter_case", null) }
                ?: LetterCase.ORIGINAL,
            quality = prefs.getInt("quality", 60),
            showBeforeTranslation = prefs.getBoolean("show_before_translation", false),
            autoPageTurn = prefs.getBoolean("auto_page_turn", false),
            fromLanguage = prefs.getString("from_language", "auto") ?: "auto",
            // The fill went back to the bubble's own colour after a build where the default was no
            // background at all and the English lettering showed through the Arabic. Anyone carrying
            // that old default over is moved once; a choice he makes after that sticks.
            fill = if (prefs.getBoolean(PREF_FILL_DEFAULTED, false)) {
                LetteringFill.entries.firstOrNull { it.name == prefs.getString("fill", null) }
                    ?: LetteringFill.PAPER
            } else {
                LetteringFill.PAPER
            },
            instructions = prefs.getString(PREF_INSTRUCTIONS, "").orEmpty(),
        )
    }

    fun setLook(context: Context, look: TranslationLook) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("font", look.font.name)
            .putString("colour", look.colour.name)
            .putInt("size_percent", look.sizePercent)
            .putString("letter_case", look.letterCase.name)
            .putInt("quality", look.quality)
            .putBoolean("show_before_translation", look.showBeforeTranslation)
            .putBoolean("auto_page_turn", look.autoPageTurn)
            .putString("from_language", look.fromLanguage)
            .putString("fill", look.fill.name)
            .putString(PREF_INSTRUCTIONS, look.instructions)
            .putBoolean(PREF_FILL_DEFAULTED, true)
            .putBoolean(PREF_COLOUR_DEFAULTED, true)
            .apply()
    }

    /**
     * Whether a page his key cannot translate goes on with the free Google translator instead of
     * stopping on the on-device one. Off by default: it is the free endpoint, the text leaves the
     * device and the quality is lower, so he turns it on himself.
     */
    fun freeFallback(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_FREE_FALLBACK, false)

    /** Which free translator the fallback uses. Microsoft by default: his own pick after testing both. */
    fun freeEngine(context: Context): FreeEngine =
        FreeEngine.from(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_FREE_ENGINE, null))

    fun setFreeEngine(context: Context, engine: FreeEngine) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_FREE_ENGINE, engine.name)
            .apply()
    }

    fun setFreeFallback(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_FREE_FALLBACK, on)
            .apply()
    }

    /** A second pass over each bubble with its first Arabic as reference. Off by default: double cost. */
    fun carefulReread(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_CAREFUL, false)

    fun setCarefulReread(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_CAREFUL, on)
            .apply()
    }

    /** The model id the key offered last time, so the app does not ask again on every start. */
    fun geminiModel(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(PREF_GEMINI_MODEL, null)

    fun setGeminiModel(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_GEMINI_MODEL, id)
            .apply()
    }

    fun setEngine(context: Context, engine: TranslationEngine) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_ENGINE, engine.name)
            .apply()
    }
}
