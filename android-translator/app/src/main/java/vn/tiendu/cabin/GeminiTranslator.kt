package vn.tiendu.cabin

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Streams translations of speech fragments from the Gemini API free tier.
 *
 * - On start it lists the models the key can use and picks the newest stable
 *   Flash-Lite (or Flash) text model, so retired model names never break the app.
 * - It rotates through several API keys: when one runs out of free quota (429) or is
 *   rejected, it rests that key and moves on to the next.
 * - Fragments are translated in parallel (up to 3 in flight); the caller keeps order.
 */
class GeminiTranslator(
    keys: List<String>,
    private val preferLite: Boolean,
    /** Status messages for the user; called on a worker thread. */
    private val onInfo: (String) -> Unit,
) {
    private val keys = keys.distinct()
    private val restUntil = LongArray(this.keys.size)
    private var current = 0
    private val pool = Executors.newFixedThreadPool(3)

    @Volatile var model: String = if (preferLite) ALIAS_LITE else ALIAS_FLASH
        private set
    @Volatile private var sendThinkingConfig = true

    init {
        pool.execute { refreshModel(); selfTest() }
    }

    /** One tiny request so problems show up right after saving settings, not mid-speech. */
    private fun selfTest() {
        val (i, key) = nextKey() ?: return
        try {
            val sb = StringBuilder()
            stream(key, buildBody("xin chào", emptyList(), LANGUAGES[1], LANGUAGES[0], null), { sb.append(it) })
            onInfo("✓ Dịch OK · $model · ${keys.size} key")
        } catch (e: HttpError) {
            if (e.code == 400 && sendThinkingConfig && e.body.contains("thinking", ignoreCase = true)) {
                sendThinkingConfig = false; selfTest(); return
            }
            onInfo("✗ Key #${i + 1}, $model: HTTP ${e.code} ${e.googleMessage()}")
        } catch (e: Exception) {
            onInfo("✗ Không kết nối được Gemini: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun translate(
        fragment: String,
        context: List<Pair<String, String?>>,
        source: Lang,
        target: Lang,
        profile: Profile?,
        onDelta: (String) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ) {
        pool.execute {
            var attempts = 0
            var refreshed = false
            while (attempts++ < keys.size * 2 + 4) {
                val (i, key) = nextKey() ?: run { onError("Tất cả key đều hết lượt, thử lại sau ít phút"); return@execute }
                try {
                    stream(key, buildBody(fragment, context, source, target, profile), onDelta)
                    onDone()
                    return@execute
                } catch (e: HttpError) {
                    when {
                        e.code == 400 && sendThinkingConfig && e.body.contains("thinking", ignoreCase = true) ->
                            sendThinkingConfig = false
                        e.code == 404 && !refreshed -> { refreshed = true; refreshModel(key) }
                        e.code == 429 -> {
                            val perDay = e.body.contains("PerDay", ignoreCase = true)
                            rest(i, if (perDay) 6 * HOUR else MINUTE)
                            onInfo("Key #${i + 1} hết lượt ${if (perDay) "trong ngày" else "tạm thời"}${switchText(i)}")
                        }
                        e.code == 503 || e.code == 500 -> Thread.sleep(800)
                        e.code == 401 || e.code == 403 || e.body.contains("API_KEY_INVALID") ||
                            e.body.contains("API key not valid", ignoreCase = true) -> {
                            rest(i, 365 * 24 * HOUR)
                            onInfo("Key #${i + 1} không hợp lệ (${e.code})${switchText(i)}")
                        }
                        else -> { onError("HTTP ${e.code} ${e.googleMessage()}"); return@execute }
                    }
                } catch (e: Exception) {
                    if (attempts > 2) { onError("Mạng: ${e.message ?: e.javaClass.simpleName}"); return@execute }
                    Thread.sleep(500)
                }
            }
            onError("Không dịch được sau nhiều lần thử")
        }
    }

    // ---------- keys ----------

    private fun switchText(i: Int): String {
        val now = System.currentTimeMillis()
        val next = keys.indices.map { (i + 1 + it) % keys.size }.firstOrNull { restUntil[it] <= now }
        return if (next == null || next == i) "" else ", chuyển sang key #${next + 1}"
    }

    @Synchronized private fun rest(i: Int, ms: Long) {
        restUntil[i] = System.currentTimeMillis() + ms
        if (current == i) current = (i + 1) % keys.size
    }

    /** The current key if usable, else the next usable one; waits briefly if all are resting. */
    private fun nextKey(): Pair<Int, String>? {
        repeat(2) {
            synchronized(this) {
                val now = System.currentTimeMillis()
                for (k in keys.indices) {
                    val i = (current + k) % keys.size
                    if (restUntil[i] <= now) { current = i; return i to keys[i] }
                }
            }
            val wait = restUntil.min() - System.currentTimeMillis()
            if (wait > 20_000) return null
            Thread.sleep(wait.coerceAtLeast(0))
        }
        return null
    }

    // ---------- model choice ----------

    /** Picks the newest stable Flash-Lite / Flash text model this key can use. */
    private fun refreshModel(key: String = keys.first()) {
        val names = try { listModels(key) } catch (e: Exception) { return } ?: return
        val text = names.filter { n ->
            n.startsWith("gemini") && n.contains("flash") &&
                listOf("image", "tts", "audio", "live", "embedding", "thinking", "exp", "latest")
                    .none { n.contains(it) }
        }
        fun version(n: String) = Regex("[0-9]+([.][0-9]+)?").find(n)?.value?.toDoubleOrNull() ?: 0.0
        fun best(c: List<String>) = c.sortedWith(
            compareBy<String> { it.contains("preview") }.thenByDescending { version(it) }
        ).firstOrNull()
        val lite = text.filter { it.contains("lite") }
        val full = text.filterNot { it.contains("lite") }
        val picked = (if (preferLite) best(lite) ?: best(full) else best(full) ?: best(lite)) ?: return
        if (picked != model) {
            model = picked
            sendThinkingConfig = true
        }
        onInfo("Sẵn sàng · $picked · ${keys.size} key")
    }

    private fun listModels(key: String): List<String>? {
        val conn = (URL("$BASE/models?pageSize=200").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 15_000
            setRequestProperty("x-goog-api-key", key)
        }
        try {
            if (conn.responseCode != 200) return null
            val arr = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("models") ?: return null
            return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { m ->
                val methods = m.optJSONArray("supportedGenerationMethods")
                methods != null && (0 until methods.length()).any { methods.getString(it) == "generateContent" }
            }.map { it.getString("name").removePrefix("models/") }
        } finally { conn.disconnect() }
    }

    // ---------- request ----------

    private class HttpError(val code: Int, val body: String) : IOException("HTTP $code") {
        /** Google's error text, shortened for the status line. */
        fun googleMessage(): String = try {
            JSONObject(body).getJSONObject("error").optString("message")
        } catch (e: Exception) { body }.take(160)
    }

    private fun stream(key: String, body: String, onDelta: (String) -> Unit) {
        val conn = (URL("$BASE/models/$model:streamGenerateContent?alt=sse")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", key)
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code != 200) throw HttpError(code, conn.errorStream?.bufferedReader()?.readText().orEmpty())
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!line.startsWith("data:")) continue
                    val parts = JSONObject(line.removePrefix("data:").trim())
                        .optJSONArray("candidates")?.optJSONObject(0)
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
        profile: Profile?,
    ): String {
        val prompt = buildString {
            val examples = profile?.relevantExamples(
                fragment + " " + context.joinToString(" ") { it.first }, source, target
            ).orEmpty()
            if (examples.isNotEmpty()) {
                append("<examples note=\"approved translations by this user; follow their wording and style\">\n")
                for (e in examples) append("${source.name}: ").append(e.src).append("\n${target.name}: ").append(e.tgt).append("\n\n")
                append("</examples>\n\n")
            }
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
        // Thinking off = lowest latency. Models that reject this get it dropped automatically.
        if (sendThinkingConfig) {
            val m = model
            generationConfig.put("thinkingConfig",
                if (m.contains("2.5") || m.contains("2.0")) JSONObject().put("thinkingBudget", 0)
                else JSONObject().put("thinkingLevel", "minimal"))
        }

        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt(source, target, profile)))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", generationConfig)
            .toString()
    }

    private fun systemPrompt(source: Lang, target: Lang, profile: Profile?) = buildString {
        append(basePrompt(source, target))
        if (profile != null && profile.context.isNotBlank()) {
            append("\n\n<domain>\n").append(profile.context.trim()).append("\n</domain>")
        }
        if (profile != null && profile.glossary.isNotBlank()) {
            append("\n\n<glossary note=\"preferred terms; each line gives the same term in several languages separated by '='. Use the matching term in ${target.name}\">\n")
            append(profile.glossary.trim().take(6000)).append("\n</glossary>")
        }
    }

    private fun basePrompt(source: Lang, target: Lang) = """
        You are a professional simultaneous (cabin) interpreter, translating a live speech from ${source.name} into ${target.name}.
        The speech reaches you as short fragments from automatic speech recognition, so a fragment may be an unfinished sentence, lack punctuation, or contain misrecognized words. The <context> block shows the fragments just before it.
        Translate only the text inside <fragment>, so that it continues smoothly from the previous translation. Say it the way a skilled interpreter would say it aloud: natural, spoken, idiomatic ${target.name} that keeps the speaker's meaning and tone, not a word-for-word rendering. Use forms of address that fit the context. Silently fix obvious recognition errors.
        Use the <domain> description, the <glossary> terms and the <examples>, when given, to choose terminology and to work out what a misrecognized word was meant to be.
        Write the whole reply in ${target.name} only. Never answer in another language, not even for greetings (do not output English unless ${target.name} is English); keep only codes, abbreviations and proper names as they are.
        Reply with the translation only: no quotes, notes, labels or explanations. If the fragment holds only filler sounds or repeats text already translated, reply with nothing.
    """.trimIndent()

    fun shutdown() = pool.shutdownNow()

    companion object {
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        // Used only until the model list arrives.
        const val ALIAS_LITE = "gemini-flash-lite-latest"
        const val ALIAS_FLASH = "gemini-flash-latest"
    }
}
