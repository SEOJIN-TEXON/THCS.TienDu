package vn.tiendu.cabin

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Records the microphone (16 kHz mono) and cuts it into utterances for Gemini.
 *
 * - Uses the phone's noise suppression and gain control when available.
 * - Normal mode: a voice detector against a noise floor measured over the last 3 s
 *   (a low percentile, so loud talk doesn't raise it) cuts at pauses.
 * - Noisy mode ([noisy]): no detection at all; sends steady 3–6 s pieces cut at the
 *   quietest moment, and lets Gemini pick the voices out of the noise.
 * Each piece is volume-normalized and delivered as a WAV file.
 */
class AudioCapture(
    private val onChunk: (wav: ByteArray, seconds: Double) -> Unit,
    /** 0..1 input level, for the UI meter. Called from the recording thread. */
    private val onLevel: (Float) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile var noisy = false
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // the caller checks RECORD_AUDIO first
    fun start() {
        if (running) return
        running = true
        thread = Thread {
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // VOICE_COMMUNICATION turns on the phone's call-grade noise reduction on most devices.
            // VOICE_COMMUNICATION also boosts quiet voices (gain control); raw VOICE_RECOGNITION is often very quiet.
            val src = MediaRecorder.AudioSource.VOICE_COMMUNICATION
            val rec = try {
                AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, FRAME * 2 * 8))
            } catch (e: Exception) { onError("Không mở được micro: ${e.message}"); running = false; return@Thread }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                onError("Micro đang bị app khác dùng"); running = false; rec.release(); return@Thread
            }
            val ns = if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull() else null
            val agc = if (AutomaticGainControl.isAvailable()) runCatching { AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull() else null
            try { loop(rec) } finally {
                rec.stop(); ns?.release(); agc?.release(); rec.release()
            }
        }.apply { name = "audio-capture"; start() }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
    }

    private fun loop(rec: AudioRecord) {
        rec.startRecording()
        val frame = ShortArray(FRAME)
        val preRoll = ArrayDeque<ShortArray>()
        val chunk = ByteArrayOutputStream()
        val history = ArrayDeque<Double>()   // recent frame levels, for the noise floor
        var noise = 200.0
        var inSpeech = false
        var loudRun = 0
        var speechFrames = 0
        var silentFrames = 0
        var chunkFrames = 0
        var frameNo = 0

        fun flush(force: Boolean) {
            val needed = if (noisy) NOISY_SPEECH_FRAMES else MIN_SPEECH_FRAMES
            if (force || speechFrames >= needed) {
                onChunk(wav(normalize(chunk.toByteArray())), chunkFrames * FRAME / RATE.toDouble())
            }
            chunk.reset(); inSpeech = false; speechFrames = 0; silentFrames = 0; chunkFrames = 0; loudRun = 0
        }

        while (running) {
            val n = rec.read(frame, 0, FRAME)
            if (n <= 0) continue
            var sum = 0.0
            for (i in 0 until n) sum += frame[i].toDouble() * frame[i]
            val rms = sqrt(sum / n)
            onLevel((rms / 4000.0).coerceIn(0.0, 1.0).toFloat())

            history.addLast(rms); if (history.size > 150) history.removeFirst()
            if (++frameNo % 10 == 0 && history.size >= 25) {
                val sorted = history.sorted()
                noise = max(sorted[sorted.size * 15 / 100], 30.0)
            }
            // Sensitive thresholds: soft speech starts a recording; Gemini decides if it was words.
            val startLevel = max(max(noise * 1.6, noise + 70), 110.0)
            val keepLevel = max(noise * 1.25, noise + 35)

            if (noisy) {
                // Steady pieces; cut at a dip after 3 s, or at 6 s regardless. Only pieces
                // with clear voice above the noise are sent: pure noise makes Gemini invent speech.
                write(chunk, frame.copyOf(n)); chunkFrames++
                if (rms > max(noise * 1.5, noise + 90)) speechFrames++
                val dip = rms < noise * 1.3
                if ((chunkFrames >= NOISY_MIN_FRAMES && dip) || chunkFrames >= NOISY_MAX_FRAMES) flush(false)
                continue
            }

            if (!inSpeech) {
                preRoll.addLast(frame.copyOf(n)); if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                loudRun = if (rms > startLevel) loudRun + 1 else 0
                if (loudRun >= 2) {   // 40 ms above the noise, not a single click
                    inSpeech = true
                    preRoll.forEach { write(chunk, it); chunkFrames++ }
                    preRoll.clear()
                    speechFrames = loudRun
                }
                continue
            }
            write(chunk, frame.copyOf(n)); chunkFrames++
            if (rms > keepLevel) { speechFrames++; silentFrames = 0 } else silentFrames++

            val pauseNeeded = if (chunkFrames > SOFT_MAX_FRAMES) SHORT_PAUSE_FRAMES else PAUSE_FRAMES
            if (silentFrames >= pauseNeeded || chunkFrames >= HARD_MAX_FRAMES) flush(false)
        }
        if (inSpeech || (noisy && chunkFrames > 25)) flush(false)
    }

    /** Raises quiet recordings so Gemini hears distant voices (gain capped at 8x). */
    private fun normalize(pcm: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val s = ShortArray(buf.remaining()).also { buf.get(it) }
        var peak = 1
        for (v in s) peak = max(peak, abs(v.toInt()))
        val gain = (22000.0 / peak).coerceIn(1.0, 5.0)  // lift soft voices; more would turn noise into "voices"
        if (gain < 1.05) return pcm
        val out = ByteBuffer.allocate(pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        for (v in s) out.putShort((v * gain).toInt().coerceIn(-32768, 32767).toShort())
        return out.array()
    }

    private fun write(out: ByteArrayOutputStream, s: ShortArray) {
        val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        s.forEach { b.putShort(it) }
        out.write(b.array())
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2)
            .putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(pcm.size)
        return h.array() + pcm
    }

    companion object {
        const val RATE = 16_000
        const val FRAME = 320                 // 20 ms
        const val PRE_ROLL_FRAMES = 15        // 300 ms kept before speech starts
        const val PAUSE_FRAMES = 25           // 500 ms of silence ends an utterance
        const val SHORT_PAUSE_FRAMES = 10     // after 4 s, a 200 ms pause is enough
        const val SOFT_MAX_FRAMES = 200       // 4 s
        const val HARD_MAX_FRAMES = 400       // 8 s: cut even without a pause
        const val MIN_SPEECH_FRAMES = 12      // ignore clicks and coughs under 240 ms
        const val NOISY_SPEECH_FRAMES = 20    // noisy mode: at least 0.4 s of voice
        const val NOISY_MIN_FRAMES = 150      // noisy mode: pieces of 3–6 s
        const val NOISY_MAX_FRAMES = 300
    }
}
