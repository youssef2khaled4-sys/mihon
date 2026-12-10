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

/** Which engine the reader uses. Not a secret, so it lives in plain preferences. */
object TranslationSettings {
    private const val PREFS = "translation_engine"
    private const val PREF_ENGINE = "engine"
    private const val PREF_AUTO_NEXT = "auto_next"
    private const val PREF_GEMINI_MODEL = "gemini_model"
    private const val PREF_CAREFUL = "careful_reread"

    fun engine(context: Context): TranslationEngine = TranslationEngine.from(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_ENGINE, null),
    )

    /** Whether the pages he moves to are translated too while translation is on. On by default. */
    fun autoNext(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_AUTO_NEXT, true)

    fun setAutoNext(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_AUTO_NEXT, on)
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
