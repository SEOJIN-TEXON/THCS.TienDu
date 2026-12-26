package vn.tiendu.cabin

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** One speaker turn returned by "Gemini listens" mode. */
data class HeardItem(val speaker: Int, val lang: String, val source: String, val translation: String, val sure: Int = 5)

/**
 * Talks to the Gemini API free tier.
 *
 * - Picks the newest stable Flash-Lite (or Flash) model the key can use, on start.
 * - Rotates through several API keys when one runs out of free quota.
 * - Text mode: streams the translation of a recognized fragment.
 * - Audio mode: sends a recorded utterance; Gemini transcribes, separates speakers and
 *   translates in both directions of the language pair.
 */
class GeminiTranslator(
    /** (name, key) pairs; the name is only shown to the user. */
    namedKeys: List<Pair<String, String>>,
    private val preferLite: Boolean,
    /** Status messages for the user; called on a worker thread. */
    private val onInfo: (String) -> Unit,
    /** Send a tiny test request on start and report it through [onInfo]. */
    test: Boolean = true,
) {
    private val named = namedKeys.distinctBy { it.second }
    private val keys = named.map { it.second }
    private val names = named.map { it.first }
    private val restUntil = LongArray(this.keys.size)
    private val used = IntArray(this.keys.size)       // requests sent since the app started
    private val invalid = BooleanArray(this.keys.size)
    private var current = 0
    private val pool = Executors.newFixedThreadPool(4)

    @Volatile var model: String = if (preferLite) ALIAS_LITE else ALIAS_FLASH
        private set
    @Volatile private var sendThinkingConfig = true
    /** Best full Flash model, for careful second passes. */
    @Volatile var refineModel: String = ALIAS_FLASH
        private set
    /** Until when (ms) a key hit its rate limit: the caller sends bigger fragments meanwhile. */
    @Volatile var throttledUntil = 0L
        private set

    init {
        pool.execute { refreshModel(); if (test) selfTest() }
    }

    // ---------- public API ----------

    fun translate(
        fragment: String,
        context: List<Pair<String, String?>>,
        source: Lang,
        target: Lang,
        profile: Profile?,
        onDelta: (String) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ) = pool.execute {
        runWithKeys(onError) { key ->
            val body = request(
                systemPrompt(textRules(source, target), profile, target,
                    fragment + " " + context.joinToString(" ") { it.first }),
                listOf(textPart(textPrompt(fragment, context, source, target, profile))),
                json = false,
            )
            stream(key, body, onDelta)
            onDone()
        }
    }

    /**
     * Sends one recorded utterance. Gemini streams one line per speaker turn, so
     * [onUpdate] is called repeatedly with the turns heard so far (the last one may still
     * be growing), then once with final = true.
     */
    fun translateAudio(
        wav: ByteArray,
        history: List<String>,
        source: Lang,
        target: Lang,
        profile: Profile?,
        onUpdate: (items: List<HeardItem>, final: Boolean) -> Unit,
        onError: (String) -> Unit,
    ) = pool.execute {
        val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
        runWithKeys(onError) { key ->
            val prompt = buildString {
                val ex = profile?.relevantExamples(history.joinToString(" "), source, target).orEmpty()
                if (ex.isNotEmpty()) {
                    append("<examples note=\"approved translations by this user; follow their wording\">\n")
                    ex.forEach { append(it.src).append("\n→ ").append(it.tgt).append("\n\n") }
                    append("</examples>\n\n")
                }
                if (history.isNotEmpty()) {
                    append("<transcript note=\"what was said just before this clip\">\n")
                    history.forEach { append(it).append('\n') }
                    append("</transcript>\n\n")
                }
                append("Transcribe and translate the attached audio clip.")
            }
            val body = request(
                systemPrompt(audioRules(source, target), profile, target),
                listOf(textPart(prompt), JSONObject().put("inline_data",
                    JSONObject().put("mime_type", "audio/wav").put("data", b64))),
                json = false,
                temperature = 0.0,
            )
            val sb = StringBuilder()
            stream(key, body) { delta ->
                sb.append(delta)
                onUpdate(parseTurns(sb.toString()), false)
            }
            onUpdate(parseTurns(sb.toString()), true)
        }
    }

    /**
     * Parses "speaker|lang|sure|said|translation" lines (a growing last line counts once it
     * has all bars). Turns Gemini itself rates as guessed (sure 1–2) are dropped.
     */
    private fun parseTurns(text: String): List<HeardItem> = text.lines().mapNotNull { line ->
        val p = line.trim().trim('`').split('|', limit = 5)
        if (p.size < 5) return@mapNotNull null
        val speaker = p[0].filter { it.isDigit() }.toIntOrNull() ?: 1
        val sure = p[2].filter { it.isDigit() }.toIntOrNull() ?: 3
        if (sure <= 2) return@mapNotNull null
        HeardItem(speaker, p[1].trim(), p[3].trim(), p[4].trim(), sure)
    }.filter { it.source.isNotEmpty() || it.translation.isNotEmpty() }

    fun shutdown() = pool.shutdownNow()

    /** For Live mode: the key to use now (may wait briefly), and reporting a refused key. */
    fun liveKey(): String? = nextKey()?.let { (i, k) -> used[i]++; k }

    fun liveKeyFailed(key: String, permanent: Boolean) {
        val i = keys.indexOf(key)
        if (i < 0) return
        if (permanent) invalid[i] = true
        rest(i, if (permanent) 365 * 24 * HOUR else MINUTE)
        onInfo("Key «${names[i]}» ${if (permanent) "không hợp lệ" else "hết lượt"}${switchText(i)}")
    }

    // ---------- second passes ("chuốt lại") ----------

    /** Use full Flash for second passes (better, but only ~20 free requests a day). */
    @Volatile var refineWithFlash = false

    /** Runs [call] with the careful Flash model, falling back to the fast one if Flash is unavailable. */
    private fun careful(call: (m: String) -> String): String {
        val m = refineModel
        if (!refineWithFlash || m == model) return call(model)
        return try { call(m) } catch (e: HttpError) {
            if (e.code == 429 || e.code == 404 || e.code == 400) call(model) else throw e
        }
    }

    /** Re-translates a whole sentence that fast mode translated piece by piece. */
    fun refineText(
        sentence: String,
        draft: String,
        context: List<Pair<String, String?>>,
        from: Lang,
        to: Lang,
        profile: Profile?,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
    ) = pool.execute {
        runWithKeys(onError) { key ->
            val prompt = textPrompt(sentence, context, from, to, profile)
                .replace("<fragment>", "<draft>$draft</draft>\n\n<sentence>")
                .replace("</fragment>", "</sentence>")
            val body = request(
                systemPrompt(refineRules(from, to), profile, to, sentence + " " + context.joinToString(" ") { it.first }),
                listOf(textPart(prompt)), json = false, temperature = 0.2,
            )
            onResult(generate(key, body).trim())
        }
    }

    /** Listens to a clip again with the careful model, correcting the quick [draft]. */
    fun refineAudio(
        wav: ByteArray,
        history: List<String>,
        draft: List<HeardItem>,
        source: Lang,
        target: Lang,
        profile: Profile?,
        onResult: (List<HeardItem>) -> Unit,
        onError: (String) -> Unit,
    ) = pool.execute {
        val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
        runWithKeys(onError) { key ->
            val prompt = buildString {
                if (history.isNotEmpty()) {
                    append("<transcript note=\"what was said just before this clip\">\n")
                    history.forEach { append(it).append('\n') }
                    append("</transcript>\n\n")
                }
                append("<draft note=\"a quick first listen by a faster model; may be wrong\">\n")
                draft.forEach { append("${it.speaker}|${it.lang}|${it.sure}|${it.source}|${it.translation}\n") }
                append("</draft>\n\n")
                append("Listen to the attached clip again carefully and output the corrected lines.")
            }
            val text = careful { m ->
                generate(key, request(
                    systemPrompt(audioRules(source, target) + "\n" + AUDIO_REFINE, profile, target),
                    listOf(textPart(prompt), JSONObject().put("inline_data",
                        JSONObject().put("mime_type", "audio/wav").put("data", b64))),
                    json = false, temperature = 0.0, m = m,
                ), m)
            }
            onResult(parseTurns(text))
        }
    }

    /**
     * Revises the translations of a finished session with the whole conversation in view.
     * [onResult] gets one translation per item (null = keep the old one).
     */
    fun refineSession(
        items: List<HistoryItem>,
        profile: Profile?,
        onProgress: (done: Int, total: Int) -> Unit,
        onResult: (List<String?>) -> Unit,
        onError: (String) -> Unit,
    ) = pool.execute {
        val out = MutableList<String?>(items.size) { null }
        val step = 30
        var failed: String? = null
        var start = 0
        while (start < items.size && failed == null) {
            val end = minOf(items.size, start + step)
            val before = items.subList(maxOf(0, start - 6), start)
            runWithKeys({ failed = it }) { key ->
                val prompt = buildString {
                    if (before.isNotEmpty()) {
                        append("<earlier note=\"already revised, for context only\">\n")
                        before.forEach { append("${speakerNameOf(it.speaker)}: ${it.source} → ${it.translation}\n") }
                        append("</earlier>\n\n")
                    }
                    append("<lines>\n")
                    for (i in start until end) {
                        val item = items[i]
                        append("$i|${speakerNameOf(item.speaker)}|${item.srcTag.take(2)}>${item.tgtTag.take(2)}|")
                            .append(item.source.replace('|', '/')).append('|').append(item.translation.replace('|', '/')).append('\n')
                    }
                    append("</lines>")
                }
                val text = careful { m ->
                    generate(key, request(systemPrompt(SESSION_RULES.replace("SHARED_RULES", sharedRules), profile,
                        langOf(items[start].tgtTag), items.subList(start, end).joinToString(" ") { it.source }),
                        listOf(textPart(prompt)), json = false, temperature = 0.2, m = m), m)
                }
                for (line in text.lines()) {
                    val p = line.trim().split('|', limit = 2)
                    val n = p.getOrNull(0)?.trim()?.toIntOrNull() ?: continue
                    val t = p.getOrNull(1)?.trim().orEmpty()
                    if (n in start until end && t.isNotEmpty()) out[n] = t
                }
            }
            start = end
            onProgress(start, items.size)
        }
        failed?.let { onError(it) }
        onResult(out)
    }

    /** One line per key: name, state and requests sent this session. */
    fun keyReport(): String = keys.joinToString("\n") { k -> "${names[keys.indexOf(k)]}: ${statusOf(k)}" }

    /** State of one key since the app started, or null if this translator does not use it. */
    fun statusOf(key: String): String? {
        val i = keys.indexOf(key)
        if (i < 0) return null
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        val state = when {
            invalid[i] -> "✗ không hợp lệ"
            restUntil[i] > System.currentTimeMillis() -> "⏸ hết lượt, dùng lại lúc ${fmt.format(java.util.Date(restUntil[i]))}"
            i == current -> "▶ đang dùng"
            else -> "✓ sẵn sàng"
        }
        return "$state · ${used[i]} lượt"
    }

    // ---------- retries and key rotation ----------

    private fun runWithKeys(onError: (String) -> Unit, call: (String) -> Unit) {
        var attempts = 0
        var refreshed = false
        while (attempts++ < keys.size * 2 + 4) {
            val (i, key) = nextKey() ?: run { onError("Tất cả key đều hết lượt, thử lại sau ít phút"); return }
            try {
                used[i]++
                call(key)
                return
            } catch (e: HttpError) {
                when {
                    e.code == 400 && sendThinkingConfig && e.body.contains("thinking", ignoreCase = true) ->
                        sendThinkingConfig = false
                    e.code == 404 && !refreshed -> { refreshed = true; refreshModel(key) }
                    e.code == 429 -> {
                        val perDay = e.body.contains("PerDay", ignoreCase = true)
                        rest(i, if (perDay) 6 * HOUR else MINUTE)
                        throttledUntil = System.currentTimeMillis() + 2 * MINUTE
                        onInfo("Key «${names[i]}» hết lượt ${if (perDay) "trong ngày" else "tạm thời"}${switchText(i)}")
                    }
                    e.code == 503 || e.code == 500 -> Thread.sleep(800)
                    e.code == 401 || e.code == 403 || e.body.contains("API_KEY_INVALID") ||
                        e.body.contains("API key not valid", ignoreCase = true) -> {
                        rest(i, 365 * 24 * HOUR)
                        invalid[i] = true
                        onInfo("Key «${names[i]}» không hợp lệ (${e.code})${switchText(i)}")
                    }
                    else -> { onError("HTTP ${e.code} ${e.googleMessage()}"); return }
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                if (attempts > 2) { onError("Mạng: ${e.message ?: e.javaClass.simpleName}"); return }
                Thread.sleep(500)
            }
        }
        onError("Không dịch được sau nhiều lần thử")
    }

    private fun switchText(i: Int): String {
        val now = System.currentTimeMillis()
        val next = keys.indices.map { (i + 1 + it) % keys.size }.firstOrNull { restUntil[it] <= now }
        return if (next == null || next == i) "" else ", chuyển sang «${names[next]}»"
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

    // ---------- model choice and self-test ----------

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
        refineModel = best(full) ?: picked
        if (picked != model) { model = picked; sendThinkingConfig = true }
    }

    private fun selfTest() {
        val (i, key) = nextKey() ?: return
        try {
            val body = request(textRules(LANGUAGES[1], LANGUAGES[0]), listOf(textPart("<fragment>xin chào</fragment>")), json = false)
            stream(key, body) {}
            onInfo("✓ Sẵn sàng · $model · ${keys.size} key")
        } catch (e: HttpError) {
            if (e.code == 400 && sendThinkingConfig && e.body.contains("thinking", ignoreCase = true)) {
                sendThinkingConfig = false; selfTest(); return
            }
            onInfo("✗ Key «${names[i]}», $model: HTTP ${e.code} ${e.googleMessage()}")
        } catch (e: Exception) {
            onInfo("✗ Không kết nối được Gemini: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun listModels(key: String): List<String>? {
        val conn = open("$BASE/models?pageSize=200", key)
        try {
            if (conn.responseCode != 200) return null
            val arr = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("models") ?: return null
            return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { m ->
                val methods = m.optJSONArray("supportedGenerationMethods")
                methods != null && (0 until methods.length()).any { methods.getString(it) == "generateContent" }
            }.map { it.getString("name").removePrefix("models/") }
        } finally { runCatching { conn.inputStream.close() } }
    }

    // ---------- HTTP ----------

    private class HttpError(val code: Int, val body: String) : IOException("HTTP $code") {
        fun googleMessage(): String = try {
            JSONObject(body).getJSONObject("error").optString("message")
        } catch (e: Exception) { body }.take(160)
    }

    private fun open(url: String, key: String, readTimeoutMs: Int = 15_000) =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = readTimeoutMs
            setRequestProperty("x-goog-api-key", key)
        }

    private fun post(url: String, key: String, body: String, readTimeoutMs: Int): HttpURLConnection {
        val conn = open(url, key, readTimeoutMs)
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        if (code != 200) {
            val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            throw HttpError(code, err)
        }
        return conn
    }

    private fun textOf(response: JSONObject, onText: (String) -> Unit) {
        val parts = response.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (p.optBoolean("thought")) continue
            val t = p.optString("text")
            if (t.isNotEmpty()) onText(t)
        }
    }

    private fun stream(key: String, body: String, onDelta: (String) -> Unit) {
        val conn = post("$BASE/models/$model:streamGenerateContent?alt=sse", key, body, 15_000)
        try {
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("data:")) textOf(JSONObject(line.removePrefix("data:").trim()), onDelta)
                }
            }
        } finally { runCatching { conn.inputStream.close() } }
    }

    private fun generate(key: String, body: String, m: String = model): String {
        val conn = post("$BASE/models/$m:generateContent", key, body, 60_000)
        try {
            val sb = StringBuilder()
            textOf(JSONObject(conn.inputStream.bufferedReader().readText())) { sb.append(it) }
            return sb.toString()
        } finally { runCatching { conn.inputStream.close() } }
    }

    // ---------- prompts ----------

    private fun textPart(t: String) = JSONObject().put("text", t)

    private fun request(
        system: String, parts: List<JSONObject>, json: Boolean, temperature: Double = 0.3, m: String = model,
    ): String {
        val gen = JSONObject().put("temperature", temperature)
        if (sendThinkingConfig) {
            gen.put("thinkingConfig",
                if (m.contains("2.5") || m.contains("2.0")) JSONObject().put("thinkingBudget", 0)
                else JSONObject().put("thinkingLevel", "minimal"))
        }
        if (json) {
            gen.put("responseMimeType", "application/json")
            gen.put("responseSchema", JSONObject().put("type", "ARRAY").put("items", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("speaker", JSONObject().put("type", "INTEGER"))
                    .put("lang", JSONObject().put("type", "STRING"))
                    .put("source", JSONObject().put("type", "STRING"))
                    .put("translation", JSONObject().put("type", "STRING")))
                .put("required", JSONArray(listOf("speaker", "lang", "source", "translation")))))
        }
        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(textPart(system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray(parts))))
            .put("generationConfig", gen)
            .toString()
    }

    /** Warms DNS + TLS so the first translation does not pay for the handshake. */
    fun warmUp() = pool.execute {
        val key = keys.firstOrNull() ?: return@execute
        try { listModels(key) } catch (_: Exception) {}
    }

    /** Glossary lines whose terms occur in [text]; all lines if the glossary is short. */
    private fun relevantGlossary(glossary: String, text: String?): String {
        val lines = glossary.lines().filter { it.isNotBlank() }
        if (text == null || lines.size <= 15) return glossary.trim()
        val t = text.lowercase()
        return lines.filter { line ->
            line.split('=', ',', ';', '/', '(', ')').map { it.trim().lowercase() }
                .any { term -> term.length >= 2 && t.contains(term) }
        }.joinToString("\n")
    }

    private fun systemPrompt(rules: String, profile: Profile?, target: Lang, text: String? = null) = buildString {
        append(rules)
        if (profile != null && profile.context.isNotBlank()) {
            append("\n\n<domain>\n").append(profile.context.trim()).append("\n</domain>")
        }
        val gloss = if (profile != null && profile.glossary.isNotBlank()) relevantGlossary(profile.glossary, text) else ""
        if (gloss.isNotBlank()) {
            append("\n\n<glossary note=\"preferred terms; each line gives the same term in several languages separated by '='. Use the term in the language you are writing\">\n")
            append(gloss.take(6000)).append("\n</glossary>")
        }
    }

    private fun textPrompt(
        fragment: String,
        context: List<Pair<String, String?>>,
        source: Lang,
        target: Lang,
        profile: Profile?,
    ) = buildString {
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
                append("Said: ").append(src).append('\n')
                if (tr != null) append("Translated: ").append(tr).append('\n')
            }
            append("</context>\n\n")
        }
        append("<fragment>").append(fragment).append("</fragment>")
    }

    private val sharedRules = """
        People in this conversation often mix English into their speech: Vietnamese–English and Korean–English code-switching inside one sentence is normal (e.g. "lô hàng này check invoice chưa", "이거 BOM 확인했어요?"). Understand the mixed sentence as a whole and translate its full meaning. Keep English technical terms, codes and abbreviations that professionals in the target language also use (BOM, invoice, B/L, HS, FOB…); translate the other English words.
        Use the <domain> description, the <glossary> terms and the <examples>, when given, to choose terminology and to work out what a misheard word was meant to be.
    """.trimIndent()

    private fun textRules(source: Lang, target: Lang) = """
        You are a professional simultaneous (cabin) interpreter, translating a live conversation from ${source.name} into ${target.name}.
        The speech reaches you as short fragments from automatic speech recognition, so a fragment may be an unfinished sentence, lack punctuation, or contain misrecognized words. Several people may be talking. The <context> block shows the fragments just before it.
        Translate only the text inside <fragment>, so that it continues smoothly from the previous translation. The conversation goes both ways: if the fragment is actually in ${target.name}, translate it into ${source.name} instead. Say it the way a skilled interpreter would say it aloud: natural, spoken, idiomatic ${target.name} that keeps the speaker's meaning and tone, not a word-for-word rendering. Use forms of address that fit the context. Silently fix obvious recognition errors.
        SHARED_RULES
        Write the whole reply in the language you translate into (keeping the professional terms above). Never answer in a third language, not even for greetings.
        Reply with the translation only: no quotes, notes, labels or explanations. If the fragment holds only filler sounds or repeats text already translated, reply with nothing.
    """.trimIndent().replace("SHARED_RULES", sharedRules)

    private fun refineRules(from: Lang, to: Lang) = """
        You are a senior interpreter checking a live translation from ${from.name} into ${to.name}.
        <sentence> is one complete utterance from automatic speech recognition. <draft> is the quick translation made piece by piece while it was being spoken, so it may be choppy, repeat itself, or miss the meaning of the whole sentence. The <context> block shows what was said just before.
        Write the best final translation of the whole <sentence>: natural, spoken, idiomatic ${to.name} that keeps the speaker's meaning and tone, consistent with the context and the terminology. If the sentence is actually in ${to.name}, translate it into ${from.name} instead. Silently fix obvious recognition errors. Never add anything that was not said.
        SHARED_RULES
        Reply with the translation only: no quotes, notes, labels or explanations.
    """.trimIndent().replace("SHARED_RULES", sharedRules)

    private fun audioRules(a: Lang, b: Lang) = """
        You are a professional interpreter listening to a short audio clip cut from a live conversation between ${a.name} and ${b.name} speakers. Several people may talk, sometimes over each other.
        The clip may be recorded in a noisy place (machines, traffic, other conversations far away) and may start or end in the middle of a word. Focus on the nearest, clearest voices talking to each other; ignore distant chatter and noise. The audio was turned up to make soft voices audible: a quiet but clear voice is real speech, transcribe it.
        MOST IMPORTANT: transcribe only words you actually hear in this clip. Never invent, guess or complete a sentence. The <domain>, <glossary>, <examples> and <transcript> are only there to spell and translate words you clearly hear; they are not things that were said. If the clip holds only noise, music, or speech too faint or unclear to make out, output nothing at all. Outputting nothing is always better than a made-up line.
        For each speaker turn in the clip, in the order spoken:
        - speaker: a number for the voice. Tell voices apart by pitch (high/low), timbre, gender, age, accent, loudness/distance from the microphone, speaking speed and language. Use the numbers from <transcript> when it is clearly the same person (same voice, continuing the same thought); give a new voice the next unused number. Split the clip into separate turns whenever the voice changes, even mid-sentence or for a short reply ("yes", "네", "ok"). When two people talk at the same time, write each person's words as their own turn, in the order they started. A question and its answer are almost always two different speakers.
        - lang: the main language of the turn as a short code ("${a.tag.take(2)}", "${b.tag.take(2)}", "en", …).
        - source: exactly what was said, in the language(s) spoken, including mixed-in English words. Fix obvious mishearings using the context.
        - translation: ALWAYS translate, in both directions: a turn spoken mainly in ${b.name} is translated into ${a.name}; a turn spoken in ${a.name} (or any other language) is translated into ${b.name}. Never copy a turn unchanged into translation and never leave it in the language it was spoken in. A sentence that mixes languages is translated as a whole into the other language of the pair. Natural, spoken, idiomatic, like a skilled interpreter, not word-for-word.
        SHARED_RULES
        - sure: 1 to 5, how sure you are that these exact words were really spoken in this clip (5 = heard clearly, 3 = mostly clear, 1 = guessing). Be honest: soft or noisy speech that you still understand is 3 or 4; anything you are reconstructing is 1 or 2.
        Output exactly one line per turn, as soon as you know it, in this form and nothing else (no header, no markdown, no extra text):
        speaker|lang|sure|source|translation
        for example: 2|ko|5|이거 BOM 확인했어요?|Cái này đã kiểm tra BOM chưa?
        Never use the character | inside a field. Leave out background noise, music, coughs and filler sounds. If nothing intelligible was said, output nothing.
    """.trimIndent().replace("SHARED_RULES", sharedRules)

    companion object {
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        const val ALIAS_LITE = "gemini-flash-lite-latest"
        const val ALIAS_FLASH = "gemini-flash-latest"

        /** Tries a key with a tiny free request (model list). Returns null if it works, else why not. */
        fun checkKey(key: String): String? = try {
            val conn = (URL("$BASE/models?pageSize=1").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 10_000
                setRequestProperty("x-goog-api-key", key)
            }
            val code = conn.responseCode
            if (code == 200) null else {
                val body = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                val msg = runCatching { JSONObject(body).getJSONObject("error").optString("message") }.getOrNull()
                "HTTP $code ${msg ?: ""}".take(160)
            }
        } catch (e: Exception) { "Mạng: ${e.message ?: e.javaClass.simpleName}" }

        private val AUDIO_REFINE = """
            This is a second, careful listen. The <draft> lines were written by a faster model after one quick listen; they may contain misheard words, wrong speaker splits, wrong translations, or lines that were never said. Listen to the whole clip again and output the corrected lines in the same format. Keep a draft line only if you really hear it; drop it otherwise. Add turns the draft missed. Rate sure honestly for what you heard yourself.
        """.trimIndent()

        private val SESSION_RULES = """
            You are a senior interpreter revising the transcript of a finished interpreted conversation.
            Each line in <lines> is: number|speaker|from>to language codes|what was said|draft translation. The drafts were made live, one fragment at a time, without the whole conversation in view.
            Using the whole conversation as context, write the best final translation of each line into its target language: correct meaning, consistent terminology across the conversation, natural spoken style, and forms of address that fit who is talking to whom. Do not change what was said and never add content.
            SHARED_RULES
            Output exactly one line per input line, in this form and nothing else: number|translation
            Never use the character | inside the translation.
        """.trimIndent()
    }
}
