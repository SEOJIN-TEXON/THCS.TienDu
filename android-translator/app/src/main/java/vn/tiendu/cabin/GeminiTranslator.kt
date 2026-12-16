package vn.tiendu.cabin

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Streams translations of speech fragments from the Gemini API (free tier works).
 *
 * Fragments are translated in parallel (up to 3 in flight); the caller keeps them in
 * order. Each request carries the most recent fragments as context so consecutive
 * pieces read as one continuous speech.
 */
class GeminiTranslator(private val apiKey: String, private val model: String) {

    private val pool = Executors.newFixedThreadPool(3)
    @Volatile private var sendThinkingConfig = true

    fun translate(
        fragment: String,
        context: List<Pair<String, String?>>,
        source: Lang,
        target: Lang,
        onDelta: (String) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ) {
        pool.execute {
            var attempt = 0
            while (true) {
                try {
                    stream(buildBody(fragment, context, source, target), onDelta)
                    onDone()
                    return@execute
                } catch (e: HttpError) {
                    attempt++
                    when {
                        // Older/newer models may reject the thinking setting: drop it once.
                        e.code == 400 && sendThinkingConfig && e.body.contains("thinking", ignoreCase = true) -> {
                            sendThinkingConfig = false
                        }
                        // Free-tier rate limit or overload: back off and retry.
                        (e.code == 429 || e.code == 503) && attempt <= 3 -> Thread.sleep(1500L * attempt)
                        e.code == 429 -> { onError("Hết lượt miễn phí (429), chờ một lúc rồi nói tiếp"); return@execute }
                        e.code == 400 || e.code == 403 -> { onError("API key hoặc model không hợp lệ (${e.code})"); return@execute }
                        else -> { onError("HTTP ${e.code}"); return@execute }
                    }
                } catch (e: Exception) {
                    if (++attempt <= 2) { Thread.sleep(500); continue }
                    onError(e.message ?: e.javaClass.simpleName)
                    return@execute
                }
            }
        }
    }

    private class HttpError(val code: Int, val body: String) : IOException("HTTP $code")

    private fun stream(body: String, onDelta: (String) -> Unit) {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code != 200) {
                throw HttpError(code, conn.errorStream?.bufferedReader()?.readText().orEmpty())
            }
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!line.startsWith("data:")) continue
                    val json = JSONObject(line.removePrefix("data:").trim())
                    val parts = json.optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        if (p.optBoolean("thought")) continue
                        val t = p.optString("text")
                        if (t.isNotEmpty()) onDelta(t)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun buildBody(
        fragment: String,
        context: List<Pair<String, String?>>,
        source: Lang,
        target: Lang,
    ): String {
        val prompt = buildString {
            if (context.isNotEmpty()) {
                append("<context>\n")
                for ((src, tr) in context) {
                    append("${source.name}: ").append(src).append('\n')
                    if (tr != null) append("${target.name}: ").append(tr).append('\n')
                }
                append("</context>\n\n")
            }
            append("<fragment>").append(fragment).append("</fragment>")
        }
        val generationConfig = JSONObject().put("temperature", 0.3)
        // Turn thinking off for the lowest latency (Gemini 2.5 Flash / Flash-Lite).
        if (sendThinkingConfig) generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))

        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt(source, target)))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", generationConfig)
            .toString()
    }

    private fun systemPrompt(source: Lang, target: Lang) = """
        You are a professional simultaneous (cabin) interpreter, translating a live speech from ${source.name} into ${target.name}.
        The speech reaches you as short fragments from automatic speech recognition, so a fragment may be an unfinished sentence, lack punctuation, or contain misrecognized words. The <context> block shows the fragments just before it.
        Translate only the text inside <fragment>, so that it continues smoothly from the previous translation. Say it the way a skilled interpreter would say it aloud: natural, spoken, idiomatic ${target.name} that keeps the speaker's meaning and tone, not a word-for-word rendering. Use forms of address that fit the context. Silently fix obvious recognition errors.
        Reply with the translation only: no quotes, notes, labels or explanations. If the fragment holds only filler sounds, reply with nothing.
    """.trimIndent()

    fun shutdown() = pool.shutdownNow()

    companion object {
        const val MODEL_FLASH_LITE = "gemini-2.5-flash-lite"
        const val MODEL_FLASH = "gemini-2.5-flash"
    }
}
