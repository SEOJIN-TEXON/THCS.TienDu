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
