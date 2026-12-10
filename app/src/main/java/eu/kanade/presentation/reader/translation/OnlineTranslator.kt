package eu.kanade.presentation.reader.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/**
 * The online backend: Google's public translate endpoint, the same service the app he compares us to
 * uses by default. No key and no account. It is a public endpoint, so it can rate limit (HTTP 429) or
 * drop a request under load: every failure is returned as an error and the caller falls back to the
 * on-device translator instead of failing the page.
 *
 * The page is sent as one text in reading order so the lines keep their context; the reply is split
 * back per line and the count is checked, and when it does not match, the lines are sent one by one.
 */
object OnlineTranslator {
    private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"

    /** One request stays well under a query string's length limit. */
    private const val MAX_SCENE_CHARS = 1400

    class Outcome(val lines: Map<Int, String>?, val error: String?)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun translate(lines: List<Pair<Int, String>>): Outcome = withContext(Dispatchers.IO) {
        if (lines.isEmpty()) return@withContext Outcome(emptyMap(), null)
        // The whole page in reading order, every line tagged with its id: the same shape the key
        // engine gets. Sending the lines one by one is what made the Arabic read word for word.
        val result = HashMap<Int, String>()
        for (chunk in chunksOf(lines)) {
            val scene = chunk.joinToString("\n") { (id, text) -> "$id|" + text.replace("\n", " ") }
            val whole = call(scene)
            if (whole.error != null) return@withContext Outcome(null, whole.error)
            val tagged = parseTagged(whole.text.orEmpty(), chunk.map { it.first })
            if (tagged != null) {
                result += tagged
                continue
            }
            // The endpoint reformatted the tags: split by line, then finally one by one.
            val split = whole.text.orEmpty().split("\n").map { it.trim() }
            if (split.size == chunk.size && split.none { it.isEmpty() }) {
                chunk.forEachIndexed { index, line -> result[line.first] = split[index] }
                continue
            }
            for ((id, text) in chunk) {
                val single = call(text)
                if (single.error != null) return@withContext Outcome(null, single.error)
                val value = single.text?.trim().orEmpty()
                if (value.isEmpty()) return@withContext Outcome(null, "رد فاضي من الترجمة الأونلاين")
                result[id] = value
            }
        }
        Outcome(result, null)
    }

    /** The page split into requests small enough for a query string. */
    private fun chunksOf(lines: List<Pair<Int, String>>): List<List<Pair<Int, String>>> {
        val chunks = ArrayList<List<Pair<Int, String>>>()
        var current = ArrayList<Pair<Int, String>>()
        var length = 0
        for (line in lines) {
            val size = line.second.length + 8
            if (current.isNotEmpty() && length + size > MAX_SCENE_CHARS) {
                chunks += current
                current = ArrayList()
                length = 0
            }
            current += line
            length += size
        }
        if (current.isNotEmpty()) chunks += current
        return chunks
    }

    /** id to line from a reply that kept the `id|` tags. */
    private fun parseTagged(reply: String, ids: List<Int>): Map<Int, String>? {
        val found = HashMap<Int, String>()
        for (raw in reply.lines()) {
            val line = raw.trim()
            val separator = line.indexOf('|')
            if (separator <= 0) continue
            val id = line.substring(0, separator).trim().toIntOrNull() ?: continue
            val value = line.substring(separator + 1).trim()
            if (value.isNotEmpty()) found[id] = value
        }
        return if (ids.all { found.containsKey(it) }) found else null
    }

    private class Reply(val text: String?, val error: String?)

    private fun call(text: String): Reply {
        val url = ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", "auto")
            .addQueryParameter("tl", "ar")
            .addQueryParameter("dt", "t")
            .addQueryParameter("q", text)
            .build()
        return try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Reply(null, "HTTP ${response.code}")
                } else {
                    Reply(parse(body), null)
                }
            }
        } catch (e: Exception) {
            Reply(null, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** `[[["translated","source",…],…],…]`: the first element of every segment is the translation. */
    private fun parse(body: String): String? = runCatching {
        val segments = JSONArray(body).optJSONArray(0) ?: return null
        buildString {
            for (index in 0 until segments.length()) {
                append(segments.optJSONArray(index)?.optString(0).orEmpty())
            }
        }
    }.getOrNull()
}
