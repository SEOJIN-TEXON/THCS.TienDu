package vn.tiendu.cabin

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * "🧪 Live" mode: Gemini Live Translate over the Live API WebSocket.
 *
 * A Live Translate session translates into one target language only, so two sessions run
 * side by side on the same microphone stream: one into [b] (it translates what is said in
 * [a]) and one into [a]. With echoTargetLanguage off, each session stays silent while the
 * other language is spoken, so every sentence is translated exactly once, whichever side
 * speaks. Callbacks come on background threads.
 */
class LiveTranslator(
    private val model: String,
    private val a: Lang,
    private val b: Lang,
    /** A usable API key, or null when none is left (may block briefly). */
    private val keyProvider: () -> String?,
    /** The server refused [key]: [permanent] = invalid key, else quota. */
    private val onKeyFailed: (key: String, permanent: Boolean) -> Unit,
    private val listener: Listener,
) {
    interface Listener {
        /** Text of one turn so far. [side] 0 = spoken in a (translated into b), 1 = spoken in b. */
        fun onTurn(side: Int, source: String, translation: String, speaker: String?, final: Boolean)
        fun onStatus(text: String)
        fun onError(text: String)
    }

    @Volatile var playAudio = false
    @Volatile private var running = false
    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val sessions = listOf(Session(0, a, b), Session(1, b, a))
    private val player = Player()

    fun start() {
        running = true
        player.start()
        sessions.forEach { it.connect() }
    }

    fun stop() {
        running = false
        sessions.forEach { it.close() }
        player.stop()
    }

    /** 16 kHz mono 16-bit PCM from the microphone. */
    fun send(pcm: ByteArray) {
        // While our own translated voice plays, the mic would hear it and translate it back:
        // send silence instead (use headphones to keep listening while it speaks).
        val data = if (player.busy()) ByteArray(pcm.size) else pcm
        val msg = JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
            .put("data", Base64.encodeToString(data, Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000"))).toString()
        sessions.forEach { it.send(msg) }
    }

    private inner class Session(val side: Int, val from: Lang, val to: Lang) : WebSocketListener() {
        private var ws: WebSocket? = null
        @Volatile private var ready = false
        private var key: String? = null
        private var failures = 0
        private val heard = StringBuilder()
        private val said = StringBuilder()
        private var speaker: String? = null

        fun connect() {
            if (!running) return
            Thread {
                val k = keyProvider() ?: run { listener.onError("Không còn key Gemini dùng được"); return@Thread }
                key = k
                val req = Request.Builder()
                    .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
                    .header("x-goog-api-key", k)
                    .build()
                ws = http.newWebSocket(req, this)
            }.start()
        }

        fun close() {
            ready = false
            ws?.close(1000, null)
            ws = null
        }

        fun send(msg: String) { if (ready) ws?.send(msg) }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val setup = JSONObject()
                .put("model", "models/$model")
                .put("generationConfig", JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put("translationConfig", JSONObject()
                        .put("targetLanguageCode", to.tag.take(2))
                        .put("echoTargetLanguage", false)))
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
            webSocket.send(JSONObject().put("setup", setup).toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())

        private fun handle(text: String) {
            val m = runCatching { JSONObject(text) }.getOrNull() ?: return
            if (m.has("setupComplete")) {
                ready = true; failures = 0
                if (side == 1) listener.onStatus("🧪 Live đã kết nối · ${flagOf(a.tag)} ⇄ ${flagOf(b.tag)} · $model")
                return
            }
            if (m.has("goAway")) { reconnect(300); return }
            val sc = m.optJSONObject("serverContent") ?: return
            sc.optJSONObject("inputTranscription")?.let { t ->
                val chunk = t.optString("text")
                val lang = t.optString("languageCode")
                // Only what is said in this session's source language; the other session
                // handles the rest.
                val other = if (lang.isNotBlank()) lang.take(2).equals(to.tag.take(2), true)
                    else chunk.isNotBlank() && pickSide(chunk, from, to, null) == to
                if (!other) heard.append(chunk)
                t.optString("speakerLabel").takeIf { it.isNotBlank() }?.let { speaker = it }
            }
            var changed = false
            sc.optJSONObject("outputTranscription")?.let { t ->
                val chunk = t.optString("text")
                if (chunk.isNotEmpty()) { said.append(chunk); changed = true }
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val d = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    if (playAudio) player.play(Base64.decode(d.optString("data"), Base64.DEFAULT))
                }
            }
            val done = sc.optBoolean("turnComplete") || sc.optBoolean("generationComplete")
            if (said.isNotBlank() && (changed || done)) {
                listener.onTurn(side, heard.toString().trim(), said.toString().trim(), speaker, done)
            }
            if (done) {
                if (said.isNotBlank() || heard.length > 400) heard.clear()
                said.clear()
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            failed(webSocket, code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            failed(webSocket, response?.code ?: -1, t.message ?: t.javaClass.simpleName)
        }

        private fun failed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws) return   // an old connection, or one we closed ourselves
            ws = null
            ready = false
            if (!running) return
            val k = key
            val r = reason.lowercase()
            when {
                k != null && ("api key" in r || "permission" in r || code == 401 || code == 403) -> {
                    onKeyFailed(k, true); listener.onStatus("Key bị từ chối, thử key khác…")
                }
                k != null && ("quota" in r || "exhausted" in r || "rate" in r || code == 429) -> {
                    onKeyFailed(k, false); listener.onStatus("Key hết lượt, thử key khác…")
                }
                "not found" in r || "not supported" in r || code == 404 -> {
                    running = false
                    listener.onError("Model $model không dùng được với key này: $reason")
                    return
                }
            }
            if (++failures > 6) { listener.onError("Mất kết nối Live: ${reason.ifBlank { "mã $code" }}"); return }
            reconnect(1000L * failures)
        }

        private fun reconnect(delayMs: Long) {
            close()
            if (!running) return
            Thread { SystemClock.sleep(delayMs); connect() }.start()
        }
    }

    /** Plays the translated voice (24 kHz mono 16-bit PCM). */
    private inner class Player {
        private val queue = LinkedBlockingQueue<ByteArray>()
        @Volatile private var until = 0L
        private var thread: Thread? = null

        fun busy() = SystemClock.elapsedRealtime() < until + 400

        fun play(pcm: ByteArray) {
            val now = SystemClock.elapsedRealtime()
            until = maxOf(until, now) + pcm.size * 1000L / (24_000 * 2)
            queue.offer(pcm)
        }

        fun start() {
            if (thread != null) return
            thread = Thread {
                val min = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setSampleRate(24_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(min, 24_000))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                try {
                    while (true) {
                        val pcm = queue.take()
                        track.write(pcm, 0, pcm.size)
                    }
                } catch (_: InterruptedException) {
                } finally {
                    runCatching { track.stop() }; track.release()
                }
            }.apply { name = "live-player"; start() }
        }

        fun stop() {
            thread?.interrupt(); thread = null
            queue.clear(); until = 0
        }
    }

    companion object {
        const val MODEL = "gemini-4-live-translate"
    }
}
