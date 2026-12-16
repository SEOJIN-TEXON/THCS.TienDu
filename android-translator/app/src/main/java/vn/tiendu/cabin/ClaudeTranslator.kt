package vn.tiendu.cabin

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.MessageCreateParams
import java.util.concurrent.Executors

/**
 * Streams translations of speech fragments from Claude.
 *
 * Fragments are translated in parallel (up to 3 in flight) so a slow response never
 * blocks the next one; the caller re-orders results by segment index. Each request
 * carries the most recent source fragments (and their translations, when ready) as
 * context so consecutive fragments read as one continuous speech.
 */
class ClaudeTranslator(apiKey: String, private val model: String) {

    private val client: AnthropicClient = AnthropicOkHttpClient.builder().apiKey(apiKey).build()
    private val pool = Executors.newFixedThreadPool(3)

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
            try {
                val params = buildParams(fragment, context, source, target)
                client.beta().messages().createStreaming(params).use { response ->
                    response.stream().forEach { event ->
                        event.contentBlockDelta().ifPresent { d ->
                            d.delta().text().ifPresent { t -> onDelta(t.text()) }
                        }
                    }
                }
                onDone()
            } catch (e: Exception) {
                onError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun buildParams(
        fragment: String,
        context: List<Pair<String, String?>>,
        source: Lang,
        target: Lang,
    ): MessageCreateParams {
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

        val builder = MessageCreateParams.builder()
            .model(model)
            .maxTokens(2048L)
            .system(systemPrompt(source, target))
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
            .addUserMessage(prompt)

        // Server-side refusal fallback; Haiku has no server-side fallback.
        if (model != MODEL_HAIKU) {
            builder.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault()
        }
        return builder.build()
    }

    private fun systemPrompt(source: Lang, target: Lang) = """
        You are a professional simultaneous (cabin) interpreter, translating a live speech from ${source.name} into ${target.name}.
        The speech reaches you as short fragments from automatic speech recognition, so a fragment may be an unfinished sentence, lack punctuation, or contain misrecognized words. The <context> block shows the fragments just before it.
        Translate only the text inside <fragment>, so that it continues smoothly from the previous translation. Say it the way a skilled interpreter would say it aloud: natural, spoken, idiomatic ${target.name} that keeps the speaker's meaning and tone, not a word-for-word rendering. Use forms of address that fit the context. Silently fix obvious recognition errors.
        Reply with the translation only: no quotes, notes, labels or explanations. If the fragment holds only filler sounds, reply with nothing.
    """.trimIndent()

    fun shutdown() {
        pool.shutdownNow()
        client.close()
    }

    companion object {
        const val MODEL_OPUS = "claude-opus-5-5"
        const val MODEL_HAIKU = "claude-haiku-5-5"
    }
}
