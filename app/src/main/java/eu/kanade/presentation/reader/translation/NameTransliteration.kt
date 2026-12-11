package eu.kanade.presentation.reader.translation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/**
 * The Arabic form of the names on his pages.
 *
 * The free engine translates a name like a word ("Shamas" becomes "الشماسة"), but a request that
 * contains nothing but names makes it transliterate them instead ("شاماس"). So the names a page
 * protected are asked for on their own, once, after the page has already been translated and drawn:
 * a name that is already known costs nothing, and nothing ever waits on this request.
 *
 * The answer is stored with the app's preferences, so a name he has seen once is Arabic from then on,
 * in every chapter.
 */
object NameTransliteration {
    private const val PREFS = "translation_names"
    private const val PREF_NAMES = "names"
    private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"

    private val BREAK = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)

    private val known = HashMap<String, String>()
    private var loaded = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun init(context: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(PREF_NAMES, emptySet())
                .orEmpty()
                .forEach { entry ->
                    val at = entry.indexOf('\u0000')
                    if (at > 0) known[entry.substring(0, at)] = entry.substring(at + 1)
                }
        }
    }

    /** The Arabic form of [name], or null while it is still unknown. */
    fun arabic(name: String): String? = known[name]

    /** Asks for the names this page protected that are not known yet. Never throws. */
    suspend fun fetch(context: Context, names: List<String>) = withContext(Dispatchers.IO) {
        init(context)
        val todo = names.filter { it.isNotBlank() && known[it] == null }.distinct().take(20)
        if (todo.isEmpty()) return@withContext
        val reply = runCatching { call(todo.joinToString("<br>")) }.getOrNull() ?: return@withContext
        val parts = reply.split(BREAK).map { it.trim() }
        if (parts.size != todo.size) return@withContext
        var added = false
        todo.forEachIndexed { index, name ->
            val arabic = parts[index]
            if (arabic.isNotEmpty() && arabic != name) {
                known[name] = arabic
                added = true
            }
        }
        if (added) save(context)
    }

    private fun save(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(PREF_NAMES, known.map { it.key + '\u0000' + it.value }.toSet())
                .apply()
        }
    }

    private fun call(text: String): String? {
        val url = ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", "en")
            .addQueryParameter("tl", "ar")
            .addQueryParameter("dt", "t")
            .addQueryParameter("q", text)
            .build()
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            val segments = JSONArray(body).optJSONArray(0) ?: return null
            return buildString {
                for (index in 0 until segments.length()) {
                    append(segments.optJSONArray(index)?.optString(0).orEmpty())
                }
            }
        }
    }
}
