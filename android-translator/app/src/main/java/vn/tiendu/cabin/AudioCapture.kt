package vn.tiendu.cabin

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Records the microphone (16 kHz mono) and cuts it into utterances at pauses, using a
 * simple energy-based voice detector with an adaptive noise floor. Each utterance is
 * delivered as a WAV file, ready to send to Gemini.
 */
class AudioCapture(
    private val onChunk: (wav: ByteArray, seconds: Double) -> Unit,
    /** 0..1 input level, for the UI meter. Called from the recording thread. */
    private val onLevel: (Float) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // the caller checks RECORD_AUDIO first
    fun start() {
        if (running) return
        running = true
        thread = Thread {
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, FRAME * 2 * 8))
            } catch (e: Exception) { onError("Không mở được micro: ${e.message}"); running = false; return@Thread }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                onError("Micro đang bị app khác dùng"); running = false; rec.release(); return@Thread
            }
            try { loop(rec) } finally { rec.stop(); rec.release() }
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
        val preRoll = ArrayDeque<ShortArray>()      // audio just before speech starts
        val chunk = ByteArrayOutputStream()
        var noise = 300.0
        var inSpeech = false
        var speechFrames = 0
        var silentFrames = 0
        var chunkFrames = 0

        fun flush() {
            if (speechFrames >= MIN_SPEECH_FRAMES) {
                onChunk(wav(chunk.toByteArray()), chunkFrames * FRAME / RATE.toDouble())
            }
            chunk.reset(); inSpeech = false; speechFrames = 0; silentFrames = 0; chunkFrames = 0
        }

        while (running) {
            val n = rec.read(frame, 0, FRAME)
            if (n <= 0) continue
            var sum = 0.0
            for (i in 0 until n) sum += frame[i].toDouble() * frame[i]
            val rms = sqrt(sum / n)
            onLevel((rms / 4000.0).coerceIn(0.0, 1.0).toFloat())

            val loud = rms > max(noise * 2.5, 250.0)
            if (!loud) noise = noise * 0.97 + rms * 0.03 else noise = noise * 0.999 + rms * 0.001

            if (!inSpeech) {
                preRoll.addLast(frame.copyOf(n)); if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                if (loud) {
                    inSpeech = true
                    preRoll.forEach { write(chunk, it); chunkFrames++ }
                    preRoll.clear()
                }
                continue
            }
            write(chunk, frame.copyOf(n)); chunkFrames++
            if (loud) { speechFrames++; silentFrames = 0 } else silentFrames++

            val pauseNeeded = if (chunkFrames > SOFT_MAX_FRAMES) SHORT_PAUSE_FRAMES else PAUSE_FRAMES
            if (silentFrames >= pauseNeeded || chunkFrames >= HARD_MAX_FRAMES) flush()
        }
        if (inSpeech) flush()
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
        const val PAUSE_FRAMES = 35           // 700 ms of silence ends an utterance
        const val SHORT_PAUSE_FRAMES = 12     // after 6 s, a 240 ms pause is enough
        const val SOFT_MAX_FRAMES = 300       // 6 s
        const val HARD_MAX_FRAMES = 600       // 12 s: cut even without a pause
        const val MIN_SPEECH_FRAMES = 15      // ignore clicks and coughs under 300 ms
    }
}
