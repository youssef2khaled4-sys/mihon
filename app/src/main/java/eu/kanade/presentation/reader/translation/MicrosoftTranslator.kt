package eu.kanade.presentation.reader.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The second free backend: Microsoft Translator, the service the app he compares us to offers next to
 * Google. No key and no account of his, the same public endpoints the Edge browser translates with:
 * a short-lived token from edge.microsoft.com, then one request that carries the page's bubbles as a
 * list and gets the Arabic back in the same order.
 *
 * A free endpoint can rate limit or refuse: every failure comes back as an error and the caller moves
 * on, so a dead Microsoft never costs the page.
 */
object MicrosoftTranslator {
    private const val TOKEN_ENDPOINT = "https://edge.microsoft.com/translate/auth"
    private const val ENDPOINT = "https://api-edge.cognitive.microsofttranslator.com/translate"

    /** The page split into requests: Microsoft takes a list, so this is a count, not a length. */
    private const val MAX_LINES = 25

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** The token lives about ten minutes; kept here so a page is one request, not two. */
    @Volatile
    private var token: String? = null

    @Volatile
    private var tokenAt: Long = 0L

    suspend fun translate(lines: List<Pair<Int, String>>): OnlineTranslator.Outcome =
        withContext(Dispatchers.IO) {
            if (lines.isEmpty()) return@withContext OnlineTranslator.Outcome(emptyMap(), null)
            val result = HashMap<Int, String>()
            for (chunk in lines.chunked(MAX_LINES)) {
                val reply = call(chunk)
                if (reply.error != null) return@withContext OnlineTranslator.Outcome(null, reply.error)
                val texts = reply.lines.orEmpty()
                if (texts.size != chunk.size) {
                    return@withContext OnlineTranslator.Outcome(
                        null,
                        "رد مايكروسوفت مش قد الفقاعات (${texts.size}/${chunk.size})",
                    )
                }
                chunk.forEachIndexed { index, line -> result[line.first] = texts[index] }
            }
            OnlineTranslator.Outcome(result, null)
        }

    private class Reply(val lines: List<String>?, val error: String?)

    private fun call(chunk: List<Pair<Int, String>>): Reply {
        val (bearer, tokenError) = token()
        if (bearer == null) return Reply(null, tokenError.orEmpty())
        val payload = JSONArray()
        for ((_, text) in chunk) {
            payload.put(JSONObject().put("Text", text.replace("\n", " ").trim()))
        }
        val url = ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("api-version", "3.0")
            .addQueryParameter("to", "ar")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $bearer")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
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

    /** `[{"translations":[{"text":"…","to":"ar"}]},…]`, one entry per bubble, in the order sent. */
    private fun parse(body: String): List<String>? = runCatching {
        val array = JSONArray(body)
        val out = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val text = array.optJSONObject(index)
                ?.optJSONArray("translations")
                ?.optJSONObject(0)
                ?.optString("text")
                .orEmpty()
            out += text
        }
        out
    }.getOrNull()

    /** The token, refreshed when the old one is close to its ten minutes. */
    private fun token(): Pair<String?, String?> {
        val now = System.currentTimeMillis()
        val held = token
        if (held != null && now - tokenAt < 8 * 60 * 1000L) return held to null
        val request = Request.Builder().url(TOKEN_ENDPOINT).build()
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty().trim()
                if (!response.isSuccessful || body.isEmpty()) {
                    null to "توكن مايكروسوفت: HTTP ${response.code}"
                } else {
                    token = body
                    tokenAt = now
                    body to null
                }
            }
        } catch (e: Exception) {
            null to "توكن مايكروسوفت: ${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
