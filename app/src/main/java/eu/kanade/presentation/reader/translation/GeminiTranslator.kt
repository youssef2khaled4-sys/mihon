package eu.kanade.presentation.reader.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The generative backend: the page's dialogue is sent as one scene with one id per line, and the
 * reply must come back as exactly one `id|text` line per id that was sent. Anything else is treated
 * as a failed translation, so a bad reply can never put a line on the wrong bubble.
 *
 * The key is the user's own. It travels in a header, never in the URL, and is never logged.
 */
object GeminiTranslator {
    /**
     * The model is not hardcoded: Google retires ids for new keys, so the key is asked what it can
     * use, a flash-tier model is picked from the answer and remembered. A 404 on the remembered id
     * means it was retired too, so it is asked again and the call retried once.
     */
    @Volatile
    var model: String? = null

    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models"

    /** Preferred first, then any other flash model the key offers. */
    private val preferred = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.5-flash",
        "gemini-3-flash",
        "gemini-3-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-flash-latest",
    )

    class Outcome(val lines: Map<Int, String>?, val error: String?)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    suspend fun translate(
        key: String,
        lines: List<Pair<Int, String>>,
        dialect: TranslationDialect,
        focus: Int? = null,
        refine: String? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        if (lines.isEmpty()) return@withContext Outcome(emptyMap(), null)
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put(
                                "text",
                                if (focus ==
                                    null
                                ) {
                                    dialoguePrompt(lines, dialect)
                                } else {
                                    bubblePrompt(focus, lines, dialect, refine)
                                },
                            ),
                        ),
                    ),
                ),
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("topP", 0.95)
                    .put("maxOutputTokens", 4096),
            )
        }
        var id = model ?: resolveModel(key)?.first
        if (id == null) return@withContext Outcome(null, lastResolveError ?: "مش قادر أجيب موديل للمفتاح ده")
        var payload = call(key, id, body.toString())
        if (payload.error != null && payload.error.contains("404")) {
            // The id was retired under us: ask again and retry the same request once.
            model = null
            id = resolveModel(key)?.first
            if (id == null) return@withContext Outcome(null, lastResolveError ?: payload.error)
            payload = call(key, id, body.toString())
        }
        if (payload.error != null) return@withContext Outcome(null, payload.error)
        val parsed = parseReply(
            payload.text.orEmpty(),
            if (focus == null) lines.map { it.first } else listOf(focus),
        )
        if (parsed == null) {
            Outcome(null, "رد الموديل مش مطابق: لازم سطر واحد لكل id")
        } else {
            Outcome(parsed, null)
        }
    }

    /** What the key offers, as (id, displayName) pairs, and the reason when it offers nothing. */
    @Volatile
    private var lastResolveError: String? = null

    suspend fun resolveModel(key: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        lastResolveError = null
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("x-goog-api-key", key)
            .get()
            .build()
        val body = try {
            client.newCall(request).execute().use { response ->
                val payload = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    lastResolveError = providerError(payload, response.code)
                    return@withContext null
                }
                payload
            }
        } catch (e: Exception) {
            lastResolveError = "${e.javaClass.simpleName}: ${e.message}"
            return@withContext null
        }
        val names = runCatching {
            val models = JSONObject(body).optJSONArray("models") ?: JSONArray()
            val usable = ArrayList<Pair<String, String>>()
            for (index in 0 until models.length()) {
                val entry = models.optJSONObject(index) ?: continue
                val name = entry.optString("name").removePrefix("models/")
                if (name.isEmpty()) continue
                val methods = entry.optJSONArray("supportedGenerationMethods") ?: continue
                if (!methods.toString().contains("generateContent")) continue
                if (name.contains("embedding") || name.contains("aqa") || name.contains("imagen")) continue
                usable += name to entry.optString("displayName")
            }
            usable
        }.getOrNull() ?: emptyList()
        if (names.isEmpty()) {
            lastResolveError = "المفتاح مش شايف أي موديل بيقبل generateContent"
            return@withContext null
        }
        val chosen = preferred.firstOrNull { wanted -> names.any { it.first == wanted } }
            ?: names.map { it.first }.firstOrNull { it.contains("flash") }
            ?: names.first().first
        model = chosen
        chosen to (names.firstOrNull { it.first == chosen }?.second ?: chosen)
    }

    /** The smallest possible request, so the user learns plainly whether the key works. */
    suspend fun testKey(key: String): String? = withContext(Dispatchers.IO) {
        val chosen = model ?: resolveModel(key)?.first
        if (chosen == null) return@withContext lastResolveError ?: "مش قادر أجيب موديل للمفتاح ده"
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "اكتب كلمة: تمام"))),
                ),
            )
            put("generationConfig", JSONObject().put("temperature", 0.0).put("maxOutputTokens", 16))
        }
        call(key, chosen, body.toString()).error
    }

    private class Payload(val text: String?, val error: String?)

    private fun call(key: String, id: String, body: String): Payload {
        val request = Request.Builder()
            .url("$ENDPOINT/$id:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toRequestBody(jsonType))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val payload = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    Payload(payload, null)
                } else {
                    Payload(null, providerError(payload, response.code))
                }
            }
        } catch (e: Exception) {
            Payload(null, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun providerError(payload: String, code: Int): String {
        val error = runCatching { JSONObject(payload).optJSONObject("error") }.getOrNull()
        val status = error?.optString("status").orEmpty()
        val message = error?.optString("message").orEmpty()
        val cause = when {
            message.contains("API key not valid", ignoreCase = true) ||
                message.contains("API_KEY_INVALID", ignoreCase = true) -> "المفتاح غلط أو مش صالح"
            message.contains("SERVICE_DISABLED", ignoreCase = true) ||
                message.contains("has not been used in project", ignoreCase = true) ->
                "الـ Generative Language API مش مفعّل على مشروع المفتاح"
            message.contains("location is not supported", ignoreCase = true) ->
                "جوجل بترفض الطلبات من الدولة دي، ومصر من الدول اللي بتترفض"
            code == 404 -> "الموديل اللي بيستخدمه التطبيق مش متاح للمفتاح ده"
            code == 429 -> "عدّيت الحد المسموح، استنى شوية وجرب تاني"
            code == 401 -> "المفتاح مرفوض"
            code == 403 -> "المفتاح مش مسموح له يستخدم الخدمة دي"
            status == "FAILED_PRECONDITION" -> "جوجل رافضة الطلب من الدولة أو الحساب ده"
            code == 400 -> "الطلب مرفوض، غالبًا المفتاح مش صالح للخدمة دي"
            else -> "الطلب اترفض"
        }
        val detail = if (message.isBlank()) "HTTP $code" else "HTTP $code $status: $message"
        return "$cause. ($detail)"
    }

    /** Reads the reply into id to line, and refuses anything that is not exactly the ids we sent. */
    private fun parseReply(payload: String, ids: List<Int>): Map<Int, String>? {
        val text = runCatching {
            val parts = JSONObject(payload)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: return null
            buildString {
                for (index in 0 until parts.length()) {
                    append(parts.optJSONObject(index)?.optString("text").orEmpty())
                }
            }
        }.getOrNull() ?: return null

        val translated = HashMap<Int, String>()
        for (raw in text.lines()) {
            val line = raw.trim().trim('`').trim()
            val separator = line.indexOf('|')
            if (separator <= 0) continue
            val id = line.substring(0, separator).trim().toIntOrNull() ?: continue
            val value = line.substring(separator + 1).trim()
            if (value.isNotEmpty()) translated[id] = value
        }
        if (translated.size != ids.size) return null
        if (!ids.all { translated.containsKey(it) }) return null
        return translated
    }
}
