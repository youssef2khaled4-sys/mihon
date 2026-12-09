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

    fun engine(context: Context): TranslationEngine = TranslationEngine.from(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_ENGINE, null),
    )

    fun setEngine(context: Context, engine: TranslationEngine) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_ENGINE, engine.name)
            .apply()
    }
}
