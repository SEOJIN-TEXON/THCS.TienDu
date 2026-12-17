package vn.tiendu.cabin

data class Lang(val tag: String, val name: String) {
    /** Languages written without spaces between words are chunked by characters. */
    val noSpaces: Boolean get() = tag.startsWith("zh") || tag.startsWith("ja") || tag.startsWith("th")
    override fun toString() = name
}

val LANGUAGES = listOf(
    Lang("en-US", "English"),
    Lang("vi-VN", "Tiếng Việt"),
    Lang("zh-CN", "中文"),
    Lang("ja-JP", "日本語"),
    Lang("ko-KR", "한국어"),
    Lang("fr-FR", "Français"),
    Lang("de-DE", "Deutsch"),
    Lang("es-ES", "Español"),
    Lang("ru-RU", "Русский"),
    Lang("th-TH", "ไทย"),
)

private val FLAGS = mapOf(
    "en" to "🇺🇸", "vi" to "🇻🇳", "zh" to "🇨🇳", "ja" to "🇯🇵", "ko" to "🇰🇷",
    "fr" to "🇫🇷", "de" to "🇩🇪", "es" to "🇪🇸", "ru" to "🇷🇺", "th" to "🇹🇭",
)

fun flagOf(tag: String) = FLAGS[tag.take(2).lowercase()] ?: "🌐"

/** Maps a short code such as "ko" to a full tag from [LANGUAGES], keeping unknown codes. */
fun tagOf(code: String): String =
    LANGUAGES.firstOrNull { it.tag.take(2).equals(code.take(2), ignoreCase = true) }?.tag ?: code

fun noSpacesTag(tag: String) = tag.startsWith("zh") || tag.startsWith("ja") || tag.startsWith("th")

/** Rough script of a language, used to tell which side of the pair a sentence is in. */
private fun scriptOf(tag: String) = when (tag.take(2)) {
    "ko" -> "hangul"; "ja" -> "kana"; "zh" -> "han"; "th" -> "thai"; "ru" -> "cyrillic"
    "vi" -> "viet"; else -> "latin"
}

private val VIET_CHARS = Regex("[ăâđêôơưĂÂĐÊÔƠƯàảãáạằẳẵắặầẩẫấậèẻẽéẹềểễếệìỉĩíịòỏõóọồổỗốộờởỡớợùủũúụừửữứựỳỷỹýỵ]")

/** Script detected in [text] by counting characters; null when there is no letter. */
private fun scriptIn(text: String): String? {
    var hangul = 0; var kana = 0; var han = 0; var thai = 0; var cyr = 0; var latin = 0
    for (c in text) when (c.code) {
        in 0xAC00..0xD7A3, in 0x1100..0x11FF, in 0x3130..0x318F -> hangul++
        in 0x3040..0x30FF -> kana++
        in 0x4E00..0x9FFF -> han++
        in 0x0E00..0x0E7F -> thai++
        in 0x0400..0x04FF -> cyr++
        else -> if (c.isLetter()) latin++
    }
    val best = mapOf("hangul" to hangul, "kana" to kana, "han" to han, "thai" to thai, "cyrillic" to cyr)
        .maxByOrNull { it.value }!!
    if (best.value > 0 && best.value * 2 >= latin) return if (best.key == "han" && kana > 0) "kana" else best.key
    if (latin == 0) return null
    return if (VIET_CHARS.containsMatchIn(text.lowercase())) "viet" else "latin"
}

/**
 * Which language of the pair [a]/[b] the recognized [text] is in. [hint] is the language
 * the recognizer reported, if any. Falls back to [a] when the text can't tell them apart.
 */
fun pickSide(text: String, a: Lang, b: Lang, hint: String?): Lang {
    if (hint != null) {
        if (hint.take(2).equals(a.tag.take(2), true)) return a
        if (hint.take(2).equals(b.tag.take(2), true)) return b
    }
    val s = scriptIn(text) ?: return a
    val sa = scriptOf(a.tag); val sb = scriptOf(b.tag)
    return when {
        s == sb && s != sa -> b
        s == sa -> a
        // Vietnamese without diacritics in the text, or English words: treat Latin as the Latin-script side.
        s == "latin" && sb == "viet" && sa != "latin" && sa != "viet" -> b
        s == "viet" && sb == "latin" && sa != "latin" -> b
        else -> a
    }
}
