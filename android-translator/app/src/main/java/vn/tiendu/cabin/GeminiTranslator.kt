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
class GeminiTranslator(
    private val apiKey: String,
    @Volatile var model: String,
    private val preferLite: Boolean,
    /** Called (on a worker thread) when the configured model is gone and another was picked. */
    private val onModelChanged: (String) -> Unit,
) {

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
                        // Model retired or renamed: ask Google which models exist and pick one.
                        e.code == 404 && attempt <= 1 -> {
                            val picked = pickModel()
                                ?: run { onError("Không tìm thấy model Gemini nào dùng được (404)"); return@execute }
                            model = picked
                            onModelChanged(picked)
                        }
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

    /** Lists the models this key can use and picks the newest stable Flash(-Lite) text model. */
    private fun pickModel(): String? {
        val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 15_000
            setRequestProperty("x-goog-api-key", apiKey)
        }
        val names = try {
            if (conn.responseCode != 200) return null
            val arr = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("models") ?: return null
            (0 until arr.length()).map { arr.getJSONObject(it) }.filter { m ->
                val methods = m.optJSONArray("supportedGenerationMethods")
                methods != null && (0 until methods.length()).any { methods.getString(it) == "generateContent" }
            }.map { it.getString("name").removePrefix("models/") }
        } finally { conn.disconnect() }

        val text = names.filter { n ->
            n.contains("flash") && listOf("image", "tts", "audio", "live", "embedding", "thinking", "exp")
                .none { n.contains(it) }
        }
        fun version(n: String) = Regex("[0-9]+([.][0-9]+)?").find(n)?.value?.toDoubleOrNull() ?: 0.0
        fun best(c: List<String>) = c.sortedWith(
            compareBy<String> { it.contains("preview") }.thenByDescending { version(it) }
        ).firstOrNull()

        val lite = text.filter { it.contains("lite") }
        val full = text.filterNot { it.contains("lite") }
        return if (preferLite) best(lite) ?: best(full) else best(full) ?: best(lite)
    }

    fun shutdown() = pool.shutdownNow()

    companion object {
        // Google's aliases for the current Flash models; if they ever 404, pickModel() takes over.
        const val MODEL_FLASH_LITE = "gemini-flash-lite-latest"
        const val MODEL_FLASH = "gemini-flash-latest"
    }
}
