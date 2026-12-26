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
    /** 0 = normal, 1 = high, 2 = very high: how soft a voice may be and still be recorded. */
    @Volatile var sensitivity = 1
    /** Live mode: every 100 ms of filtered audio goes here instead of being cut into utterances. */
    @Volatile var stream: ((ByteArray) -> Unit)? = null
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
        // Rumble filter for the audio we send; speech-band filters for the voice detector, so
        // machine hum, fans and traffic rumble no longer look like voices (or hide soft ones).
        val rumble = Biquad.highPass(RATE, 120.0)
        val bandLo = Biquad.highPass(RATE, 300.0)
        val bandHi = Biquad.lowPass(RATE, 3400.0)
        var gateGain = 1.0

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
            val clean = DoubleArray(n)
            for (i in 0 until n) {
                val x = rumble.apply(frame[i].toDouble())
                clean[i] = x
                val v = bandHi.apply(bandLo.apply(x))
                sum += v * v
            }
            val rms = sqrt(sum / n)    // voice-band level
            onLevel((rms / 3000.0).coerceIn(0.0, 1.0).toFloat())

            history.addLast(rms); if (history.size > 150) history.removeFirst()
            if (++frameNo % 10 == 0 && history.size >= 25) {
                val sorted = history.sorted()
                noise = max(sorted[sorted.size * 15 / 100], 30.0)
            }
            // Sensitive thresholds: soft speech starts a recording; Gemini decides if it was words.
            val (mul, add, floor) = when (sensitivity) {
                0 -> Triple(1.6, 70.0, 110.0)
                2 -> Triple(1.3, 30.0, 50.0)
                else -> Triple(1.45, 45.0, 75.0)
            }
            val startLevel = max(max(noise * mul, noise + add), floor)
            val keepLevel = max(noise * 1.15, noise + add / 2)

            // Gentle noise gate: frames at the noise floor are turned down (not muted, so the
            // start of a soft word survives); smoothed to avoid clicks.
            val gateTarget = if (rms < noise * 1.15) 0.35 else 1.0
            for (i in 0 until n) {
                gateGain += (gateTarget - gateGain) * (if (gateTarget > gateGain) 0.05 else 0.002)
                frame[i] = (clean[i] * gateGain).toInt().coerceIn(-32768, 32767).toShort()
            }

            val out = stream
            if (out != null) {
                write(chunk, frame.copyOf(n)); chunkFrames++
                if (chunkFrames >= 5) { out(chunk.toByteArray()); chunk.reset(); chunkFrames = 0 }
                continue
            }

            if (noisy) {
                // Steady pieces; cut at a dip after 3 s, or at 6 s regardless. Only pieces
                // with clear voice above the noise are sent: pure noise makes Gemini invent speech.
                write(chunk, frame.copyOf(n)); chunkFrames++
                if (rms > max(noise * (mul - 0.05), noise + add)) speechFrames++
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

    /** Second-order IIR filter (RBJ audio-EQ cookbook). */
    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
        fun apply(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
        companion object {
            private fun make(rate: Int, f: Double, high: Boolean): Biquad {
                val w = 2 * Math.PI * f / rate
                val alpha = kotlin.math.sin(w) / (2 * 0.7071)
                val c = kotlin.math.cos(w)
                val a0 = 1 + alpha
                val b0 = if (high) (1 + c) / 2 else (1 - c) / 2
                val b1 = if (high) -(1 + c) else 1 - c
                return Biquad(b0 / a0, b1 / a0, b0 / a0, -2 * c / a0, (1 - alpha) / a0)
            }
            fun highPass(rate: Int, f: Double) = make(rate, f, true)
            fun lowPass(rate: Int, f: Double) = make(rate, f, false)
        }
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
