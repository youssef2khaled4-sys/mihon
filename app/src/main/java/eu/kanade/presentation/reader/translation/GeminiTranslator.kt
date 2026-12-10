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
    const val MODEL = "gemini-2.5-flash"
    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models"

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
    ): Outcome = withContext(Dispatchers.IO) {
        if (lines.isEmpty()) return@withContext Outcome(emptyMap(), null)
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", dialoguePrompt(lines, dialect))),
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
        val payload = call(key, body.toString())
        if (payload.error != null) return@withContext Outcome(null, payload.error)
        val parsed = parseReply(payload.text.orEmpty(), lines.map { it.first })
        if (parsed == null) {
            Outcome(null, "رد الموديل مش مطابق: لازم سطر واحد لكل id")
        } else {
            Outcome(parsed, null)
        }
    }

    /** The smallest possible request, so the user learns plainly whether the key works. */
    suspend fun testKey(key: String): String? = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "اكتب كلمة: تمام"))),
                ),
            )
            put("generationConfig", JSONObject().put("temperature", 0.0).put("maxOutputTokens", 16))
        }
        call(key, body.toString()).error
    }

    private class Payload(val text: String?, val error: String?)

    private fun call(key: String, body: String): Payload {
        val request = Request.Builder()
            .url("$ENDPOINT/$MODEL:generateContent")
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
            code == 404 -> "الموديل $MODEL مش متاح للمفتاح ده"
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
