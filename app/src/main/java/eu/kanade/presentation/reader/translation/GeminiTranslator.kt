package eu.kanade.presentation.reader.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    // A full flash model first: the lite ones are what makes a page read thin, and one request now
    // carries a whole page, so the limits are not the reason to start with the smaller model. The
    // lite ids stay in the list for a key that offers nothing else.
    private val preferred = listOf(
        "gemini-3.5-flash",
        "gemini-3-flash",
        "gemini-2.5-flash",
        "gemini-flash-latest",
        "gemini-3.5-flash-lite",
        "gemini-3-flash-lite",
        "gemini-2.5-flash-lite",
    )

    class Outcome(val lines: Map<Int, String>?, val error: String?)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * What the reader wrote in the sheet as his own instruction to the model, sent with every
     * request. Empty means the prompts are exactly what they were before the field existed.
     */
    @Volatile
    var instructions: String = ""

    /**
     * Every key he stored, in his order, and the one in use now. With one key this is that key and
     * nothing changes. With more, a key that is refused on its limit hands the next request to the
     * one after it, and the page carries on instead of stopping.
     */
    @Volatile
    var keys: List<String> = emptyList()

    @Volatile
    var activeKey: Int = 0

    /** Told which key is in use after a switch, so the sheet and the next start agree with it. */
    @Volatile
    var onKeySwitched: ((Int) -> Unit)? = null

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
                                    dialoguePrompt(lines, dialect, instructions)
                                } else {
                                    bubblePrompt(focus, lines, dialect, refine, instructions)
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
                    .put("maxOutputTokens", 8192),
            )
        }
        // His keys in his order, starting from the one in use. A key that is broken is skipped for
        // the next one; a key that is merely at its limit is not.
        val ring = if (keys.size > 1) keys else listOf(key)
        val start = activeKey.coerceIn(0, ring.size - 1)
        var lastError: String? = null
        for (step in ring.indices) {
            val index = (start + step) % ring.size
            val attempt = attempt(ring[index], body.toString(), lines, focus)
            val why = attempt.error
            if (why == null) {
                if (index != activeKey) {
                    activeKey = index
                    onKeySwitched?.invoke(index)
                    TranslationTrace.add("الترجمة بقت على مفتاح ${index + 1}")
                }
                return@withContext attempt
            }
            lastError = why
            // Only a broken key hands the request to the next one. A limit is waited out on the
            // same key, by the quiet retries inside the call, and then reported to him.
            if (!isBrokenKey(why)) return@withContext attempt
            if (ring.size > 1) TranslationTrace.add("مفتاح ${index + 1} بايظ، بجرّب اللي بعده")
        }
        Outcome(
            null,
            if (ring.size > 1) "كل المفاتيح بايظة. (${lastError ?: ""})" else lastError,
        )
    }

    /** One key, one request: the model it can use, the reply, and what went wrong if it did. */
    private suspend fun attempt(
        key: String,
        body: String,
        lines: List<Pair<Int, String>>,
        focus: Int?,
    ): Outcome {
        var id = model ?: resolveModel(key)?.first
        if (id == null) return Outcome(null, lastResolveError ?: "مش قادر أجيب موديل للمفتاح ده")
        var payload = callQuietly(key, id, body)
        if (payload.error != null && payload.code == 404) {
            // The id was retired under us: ask again and retry the same request once.
            model = null
            id = resolveModel(key)?.first
            if (id == null) return Outcome(null, lastResolveError ?: payload.error)
            payload = callQuietly(key, id, body)
        }
        if (payload.error != null) return Outcome(null, payload.error)
        val parsed = parseReply(
            payload.text.orEmpty(),
            if (focus == null) lines.map { it.first } else listOf(focus),
        )
        return if (parsed == null) {
            Outcome(null, "الموديل رد بشكل مش متوقع (مش سطر لكل فقاعة). بجرب تاني.")
        } else {
            Outcome(parsed, null)
        }
    }

    /**
     * Whether the key itself is broken: refused, revoked, not allowed the service, or without the
     * model. That is what another key can fix.
     *
     * A limit is deliberately not in this list. Gemini's limits are per project, and stepping to
     * another key to get more than the documented allowance is working around them, so a limited key
     * keeps waiting and retrying itself and the reader is the one who changes keys.
     */
    private fun isBrokenKey(error: String): Boolean {
        return "المفتاح غلط" in error ||
            "المفتاح مرفوض" in error ||
            "مش مسموح" in error ||
            "مش متاح للمفتاح" in error ||
            "مش مفعّلة" in error ||
            "API_KEY_INVALID" in error ||
            "PERMISSION_DENIED" in error ||
            "SERVICE_DISABLED" in error
    }

    /** The provider asking for a moment, which is waited out on the same key. */
    fun isQuotaError(error: String): Boolean {
        val lower = error.lowercase()
        return "429" in lower ||
            "quota" in lower ||
            "resource_exhausted" in lower ||
            "حد الطلبات" in error ||
            "الحد المسموح" in error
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
            ?: names.map { it.first }.firstOrNull { it.contains("gemini") }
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

    private class Payload(val text: String?, val error: String?, val code: Int = 0)

    /**
     * A refusal on quota is the provider asking for a moment, not a failed page: the limit refills
     * on its own, so the same request is sent again after a short wait instead of handing the page
     * a quota message. Three waits, and what is left after them is a real refusal.
     */
    private suspend fun callQuietly(key: String, id: String, body: String): Payload {
        var payload = call(key, id, body)
        for (wait in QUOTA_WAITS) {
            val why = payload.error
            if (why == null || !isQuota(payload.code, why)) return payload
            delay(wait)
            payload = call(key, id, body)
        }
        return payload
    }

    private fun isQuota(code: Int, error: String): Boolean {
        if (code == 429) return true
        val lower = error.lowercase()
        return "429" in lower || "resource_exhausted" in lower || "quota" in lower
    }

    private val QUOTA_WAITS = longArrayOf(6_000L, 15_000L, 30_000L)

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
                    Payload(payload, null, response.code)
                } else {
                    Payload(null, providerError(payload, response.code), response.code)
                }
            }
        } catch (e: Exception) {
            Payload(null, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * What he reads when the provider refuses. Each line says what happened and what he can do
     * about it, because a raw HTTP body is not something he can act on. The raw detail goes to the
     * trace, where the diagnostic panel can show it.
     */
    private fun providerError(payload: String, code: Int): String {
        val error = runCatching { JSONObject(payload).optJSONObject("error") }.getOrNull()
        val status = error?.optString("status").orEmpty()
        val message = error?.optString("message").orEmpty()
        TranslationTrace.add("Gemini: HTTP $code $status $message".trim())
        return when {
            message.contains("API key not valid", ignoreCase = true) ||
                message.contains("API_KEY_INVALID", ignoreCase = true) ->
                "المفتاح غلط أو مش صالح. امسحه من شاشة الترجمة والصق مفتاح جديد."
            message.contains("SERVICE_DISABLED", ignoreCase = true) ||
                message.contains("has not been used in project", ignoreCase = true) ->
                "خدمة Gemini مش مفعّلة على مشروع المفتاح ده. فعّلها من Google AI Studio وجرب تاني."
            message.contains("location is not supported", ignoreCase = true) ->
                "جوجل بترفض الطلبات من الدولة دي، ومصر من الدول المرفوضة. لازم VPN."
            code == 404 ->
                "الموديل اللي التطبيق اختاره مش متاح للمفتاح ده. بجرب موديل تاني لوحده."
            code == 429 ->
                "المفتاح وصل حد الطلبات دلوقتي. التطبيق بيستنى ويجرب لوحده، مش محتاج تعمل حاجة."
            code == 401 -> "المفتاح مرفوض. امسحه والصق مفتاح جديد من شاشة الترجمة."
            code == 403 ->
                "المفتاح مش مسموح له يستخدم الخدمة دي. اتأكد إنه مفتاح Gemini API من Google AI Studio."
            status == "FAILED_PRECONDITION" ->
                "جوجل رافضة الطلب من الحساب أو الدولة دي. جرب VPN."
            code == 400 -> "جوجل رفضت الطلب. غالبًا المفتاح مش بيقبل الموديل ده، وهنجرب موديل تاني."
            code >= 500 -> "سيرفر جوجل مش بيرد دلوقتي. هنجرب تاني لوحده."
            else -> "جوجل مردتش على الطلب (كود $code). هنجرب تاني لوحده."
        }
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
                    val part = parts.optJSONObject(index) ?: continue
                    // A thinking model may send its reasoning back as a part of its own. It is not
                    // the answer, and reading it as lines is what makes a good reply look wrong.
                    if (part.optBoolean("thought", false)) continue
                    append(part.optString("text").orEmpty())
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
