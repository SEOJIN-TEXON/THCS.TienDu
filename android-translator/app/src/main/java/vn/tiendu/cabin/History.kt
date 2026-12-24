package vn.tiendu.cabin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One saved line of a conversation. */
class HistoryItem(
    val time: Long,
    val speaker: Int,
    val srcTag: String,
    val tgtTag: String,
    var source: String,
    var translation: String,
    var refined: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("t", time).put("s", speaker).put("sl", srcTag).put("tl", tgtTag)
        .put("src", source).put("tr", translation).put("ok", refined)

    companion object {
        fun fromJson(o: JSONObject) = HistoryItem(
            o.optLong("t"), o.optInt("s"), o.optString("sl"), o.optString("tl"),
            o.optString("src"), o.optString("tr"), o.optBoolean("ok"),
        )
    }
}

/** One listening session: from pressing Start to pressing Stop. */
class HistorySession(
    val id: Long,
    var title: String,
    val profile: String,
    val mode: String,       // "fast" or "audio"
    val srcTag: String,
    val tgtTag: String,
) {
    var end: Long = id
    var items: List<HistoryItem> = emptyList()

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("title", title).put("profile", profile).put("mode", mode)
        .put("src", srcTag).put("tgt", tgtTag).put("end", end)
        .put("items", JSONArray().also { a -> items.forEach { a.put(it.toJson()) } })

    fun displayTitle(): String = title.ifBlank { "Buổi ${DAY_TIME.format(Date(id))}" }

    fun matches(q: String): Boolean = q.isBlank() || displayTitle().contains(q, true) ||
        items.any { it.source.contains(q, true) || it.translation.contains(q, true) }

    /** Plain text for sharing (Zalo, mail, Drive…). */
    fun toText(): String = buildString {
        append(displayTitle()).append('\n')
        append(DAY_TIME.format(Date(id))).append(" – ").append(TIME.format(Date(end)))
        if (profile.isNotBlank()) append(" · ").append(profile)
        append("\n\n")
        for (it in items) {
            append('[').append(TIME.format(Date(it.time))).append("] ")
            append(speakerNameOf(it.speaker)).append(" (").append(flagOf(it.srcTag)).append("→")
                .append(flagOf(it.tgtTag)).append("): ").append(it.source).append('\n')
            append("    → ").append(it.translation).append("\n\n")
        }
    }

    companion object {
        val DAY_TIME = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        val TIME = SimpleDateFormat("HH:mm", Locale.getDefault())

        fun fromJson(o: JSONObject) = HistorySession(
            o.getLong("id"), o.optString("title"), o.optString("profile"), o.optString("mode"),
            o.optString("src"), o.optString("tgt"),
        ).apply {
            end = o.optLong("end", id)
            val a = o.optJSONArray("items") ?: JSONArray()
            items = (0 until a.length()).map { HistoryItem.fromJson(a.getJSONObject(it)) }
        }
    }
}

/** Sessions are kept as small JSON files in the app's private storage, one per session. */
class HistoryStore(context: Context) {
    private val dir = File(context.filesDir, "history").apply { mkdirs() }

    private fun file(id: Long) = File(dir, "$id.json")

    fun save(s: HistorySession) {
        val tmp = File(dir, "${s.id}.tmp")
        tmp.writeText(s.toJson().toString())
        tmp.renameTo(file(s.id))
    }

    fun delete(id: Long) { file(id).delete() }

    fun load(id: Long): HistorySession? =
        runCatching { HistorySession.fromJson(JSONObject(file(id).readText())) }.getOrNull()

    /** All sessions, newest first. */
    fun list(): List<HistorySession> = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
        .mapNotNull { runCatching { HistorySession.fromJson(JSONObject(it.readText())) }.getOrNull() }
        .sortedByDescending { it.id }

    /** Deletes sessions older than [days] days; 0 keeps everything. */
    fun purge(days: Int) {
        if (days <= 0) return
        val cut = System.currentTimeMillis() - days * 24L * 3600_000L
        dir.listFiles()?.forEach { f -> f.nameWithoutExtension.toLongOrNull()?.let { if (it < cut) f.delete() } }
    }
}

private val SPEAKER_COLORS = intArrayOf(
    0xFF1A73E8.toInt(), 0xFFD93025.toInt(), 0xFF188038.toInt(),
    0xFF8E24AA.toInt(), 0xFFE37400.toInt(), 0xFF00838F.toInt(), 0xFF5D4037.toInt(),
)

fun speakerColorOf(s: Int) = if (s <= 0) 0xFF1F2328.toInt() else SPEAKER_COLORS[(s - 1) % SPEAKER_COLORS.size]
fun speakerNameOf(s: Int) = if (s <= 0) "Người nói" else "Người $s"

fun langOf(tag: String, fallback: Lang = LANGUAGES[0]): Lang =
    LANGUAGES.firstOrNull { it.tag == tag } ?: LANGUAGES.firstOrNull { it.tag.take(2) == tag.take(2) } ?: fallback

/**
 * Keys as (name, key). One per line, optionally named: "Tên: AIza…" or "Tên = AIza…".
 * Unnamed keys are called "Key 1", "Key 2"…
 */
fun parseKeys(text: String): List<Pair<String, String>> {
    val out = mutableListOf<Pair<String, String>>()
    val keyRx = Regex("AIza[0-9A-Za-z_\\-]{20,}")
    for (raw in text.lines()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val found = keyRx.findAll(line).map { it.value }.toList()
        if (found.isEmpty()) {           // not a Google key format: take the last word as key
            val parts = line.split(Regex("[:=\\s]+")).filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            val name = parts.dropLast(1).joinToString(" ")
            out += (name.ifBlank { "Key ${out.size + 1}" }) to parts.last()
            continue
        }
        val name = line.substringBefore(found[0]).trim().trimEnd(':', '=', '-', ' ').trim()
        found.forEachIndexed { j, k ->
            out += (if (name.isNotBlank() && j == 0) name else "Key ${out.size + 1}") to k
        }
    }
    return out.distinctBy { it.second }
}

fun savedKeys(prefs: android.content.SharedPreferences): List<Pair<String, String>> =
    parseKeys((prefs.getString("gkeys", null) ?: prefs.getString("gkey", "")).orEmpty())
