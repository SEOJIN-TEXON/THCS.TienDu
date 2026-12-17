package vn.tiendu.cabin

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Android's SpeechRecognizer stops after each utterance; this wrapper restarts it so
 * listening is continuous, and forwards partial + final results.
 *
 * Bilingual listening is not supported the same way on every phone, so it works in
 * levels and steps down until one works, remembering the level that worked:
 *  0. on-device recognizer with automatic language switching (Android 14+)
 *  1. Google recognizer with a second language and language detection (Android 13+)
 *  2. Google recognizer in one language (works everywhere)
 * Must be used from the main thread.
 */
class ContinuousRecognizer(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    /** Called when listening stopped for good (an error that retrying can't fix). */
    private val onGiveUp: (String) -> Unit,
) : RecognitionListener {

    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("cabin", Context.MODE_PRIVATE)
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var langTag = "en-US"
    private var otherTag: String? = null
    private var errorsInARow = 0

    /** Bilingual levels are opt-in (Settings): on some phones they listen silently forever. */
    private var level = 2
    private var builtLevel = -1
    /** Time with sound but no words this session; too much means this level doesn't work. */
    private var soundMs = 0L
    private var gotWords = false
    private var lastRms = 0L

    /** Language the recognizer detected for the current utterance (Android 14+, when supported). */
    var onLanguage: ((String) -> Unit)? = null

    /** Listens in [tag], and also in [other] where the phone supports bilingual recognition. */
    fun start(tag: String, other: String? = null) {
        langTag = tag
        otherTag = other
        running = true
        errorsInARow = 0
        soundMs = 0; gotWords = false
        level = if (prefs.getBoolean("bilingualRec", false)) prefs.getInt("recLevel3", 0) else 2
        listen()
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.cancel()
    }

    fun destroy() {
        stop()
        release()
    }

    private fun release() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun effectiveLevel(): Int {
        var l = if (otherTag == null) 2 else level
        if (l == 0 && (Build.VERSION.SDK_INT < 34 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context))) l = 1
        if (l == 1 && Build.VERSION.SDK_INT < 33) l = 2
        return l
    }

    private fun levelText(l: Int) = when (l) {
        0 -> "Đang nghe song ngữ (trên máy)…"
        1 -> "Đang nghe song ngữ…"
        else -> "Đang nghe…"
    }

    /** This level doesn't work on this phone: remember and drop to the next one. */
    private fun stepDown(reason: String): Boolean {
        val l = effectiveLevel()
        if (l >= 2) return false
        level = l + 1
        prefs.edit().putInt("recLevel3", level).apply()
        release()
        soundMs = 0; gotWords = false; errorsInARow = 0
        onStatus("$reason — chuyển sang cách nghe khác (${level + 1}/3)…")
        restart(300)
        return true
    }

    /**
     * Recognition services to try, best first: Google app, Google Speech Services, then the
     * phone's default (e.g. Samsung). The one that works is remembered.
     */
    private val services: List<ComponentName?> by lazy {
        val found = context.packageManager
            .queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
        val order = listOf("com.google.android.googlequicksearchbox", "com.google.android.tts")
        val google = order.mapNotNull { pkg -> found.firstOrNull { it.packageName == pkg } }
        val others = found.filter { it !in google }
        google + listOf<ComponentName?>(null) + others   // null = system default
    }
    private var svc = prefs.getInt("recSvc", 0)
    private var svcName = ""
    private var lastError = 0
    private var maxDb = 0f

    /** This service doesn't work here: try the next one. */
    private fun nextService(reason: String): Boolean {
        if (svc + 1 >= services.size) return false
        svc++
        prefs.edit().putInt("recSvc", svc).apply()
        release()
        errorsInARow = 0; soundMs = 0; gotWords = false
        onStatus("$reason — thử dịch vụ nhận giọng khác (${svc + 1}/${services.size})…")
        restart(300)
        return true
    }

    /** Diagnostics shown in the status line, so a screenshot tells what is happening. */
    private fun diag() = "dịch vụ: $svcName · mic ${maxDb.toInt()} dB" + (if (lastError != 0) " · lỗi $lastError" else "")

    private fun create(l: Int): SpeechRecognizer {
        builtLevel = l
        if (l == 0) {
            svcName = "on-device"
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { it.setRecognitionListener(this) }
        }
        if (svc >= services.size) svc = 0
        val c = services[svc]
        svcName = c?.packageName?.substringAfterLast('.') ?: "mặc định"
        val r = if (c != null) SpeechRecognizer.createSpeechRecognizer(context, c)
            else SpeechRecognizer.createSpeechRecognizer(context)
        r.setRecognitionListener(this)
        return r
    }

    private fun listen() {
        if (!running) return
        val l = effectiveLevel()
        if (recognizer != null && builtLevel != l) release()
        val r = recognizer ?: create(l).also { recognizer = it }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            val other = otherTag
            if (other != null && l <= 1) {
                putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf(other))
                if (Build.VERSION.SDK_INT >= 34) {
                    val both = arrayListOf(langTag, other)
                    putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
                    putStringArrayListExtra("android.speech.extra.LANGUAGE_DETECTION_ALLOWED_LANGUAGES", both)
                    if (l == 0) {
                        putExtra("android.speech.extra.ENABLE_LANGUAGE_SWITCH", "quick_response")
                        putStringArrayListExtra("android.speech.extra.LANGUAGE_SWITCH_ALLOWED_LANGUAGES", both)
                    }
                }
            }
        }
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            if (stepDown("Không khởi động được")) return
            release()
            retryAfterError("Lỗi khởi động nhận giọng nói: ${e.message}")
            return
        }
        // A recognizer that never gets ready, or never answers, is silently broken on this phone.
        handler.postDelayed(readyTimeout, 5000)
        handler.postDelayed(sessionTimeout, 15000)
    }

    private val readyTimeout = Runnable {
        if (running && !stepDown("Bộ nhận giọng không phản hồi")) nextService("Dịch vụ $svcName không phản hồi")
    }

    /** No words, no result and no error for 15 s: step down, or at least restart. */
    private val sessionTimeout = Runnable {
        if (!running) return@Runnable
        if (!stepDown("Bộ nhận giọng không trả kết quả") &&
            !(maxDb > 6f && nextService("Dịch vụ $svcName không ra chữ"))) { release(); restart(100) }
    }

    private fun restart(delayMs: Long = 0) {
        if (!running) return
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ listen() }, delayMs)
    }

    private fun retryAfterError(message: String) {
        errorsInARow++
        if (errorsInARow > 6) {
            running = false
            release()
            onGiveUp("$message — đã dừng sau nhiều lần thử")
            return
        }
        onStatus("$message, đang thử lại… (${diag()})")
        restart(300L * errorsInARow)
    }

    override fun onReadyForSpeech(params: Bundle?) {
        handler.removeCallbacks(readyTimeout)
        onStatus(levelText(builtLevel) + "  (" + diag() + ")")
    }

    override fun onBeginningOfSpeech() {}

    override fun onRmsChanged(rmsdB: Float) {
        val now = System.currentTimeMillis()
        val dt = if (lastRms == 0L) 0 else (now - lastRms).coerceAtMost(200)
        lastRms = now
        if (rmsdB > maxDb) maxDb = rmsdB
        if (rmsdB > 6f && !gotWords) {
            soundMs += dt
            // Several seconds of speech-level sound and not one word: this level is not working.
            if (soundMs > 6000 && effectiveLevel() < 2) stepDown("Nghe song ngữ không ra chữ trên máy này")
        }
    }

    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onLanguageDetection(results: Bundle) {
        results.getString("detected_language")?.let { onLanguage?.invoke(it) }
    }

    override fun onPartialResults(partialResults: Bundle?) {
        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull().orEmpty()
        if (text.isNotBlank()) {
            errorsInARow = 0; gotWords = true
            handler.removeCallbacks(sessionTimeout); handler.postDelayed(sessionTimeout, 15000)
            onPartial(text)
        }
    }

    override fun onResults(results: Bundle?) {
        errorsInARow = 0
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull().orEmpty()
        if (text.isNotBlank()) gotWords = true
        onFinal(text)
        restart()
    }

    override fun onError(error: Int) {
        if (!running) return
        handler.removeCallbacks(readyTimeout)
        if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) lastError = error
        onFinal("")
        when (error) {
            // Silence: not an error for continuous listening.
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restart()
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                running = false; onGiveUp("Chưa cấp quyền micro cho app")
            }
            12, 13 -> { // ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE
                if (stepDown("Máy chưa hỗ trợ ngôn ngữ này ở cách nghe hiện tại")) return
                if (nextService("Dịch vụ $svcName chưa có ngôn ngữ $langTag")) return
                running = false; release()
                onGiveUp("Máy chưa hỗ trợ nhận giọng nói ngôn ngữ $langTag. Vào Cài đặt → Google → Giọng nói để tải ngôn ngữ, hoặc cập nhật ứng dụng Google — hoặc dùng chế độ 🎧 Gemini nghe")
            }
            else -> {
                if (errorsInARow >= 1 && stepDown(errorText(error))) return
                if (errorsInARow >= 2 && nextService(errorText(error) + " ở $svcName")) return
                release() // stuck recognizers are common; start from a clean one
                retryAfterError(errorText(error))
            }
        }
    }

    private fun errorText(code: Int) = when (code) {
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Lỗi mạng khi nhận giọng nói ($code)"
        SpeechRecognizer.ERROR_AUDIO -> "Không thu được âm thanh từ micro ($code)"
        SpeechRecognizer.ERROR_SERVER, 11 -> "Máy chủ nhận giọng nói lỗi ($code)"
        SpeechRecognizer.ERROR_CLIENT -> "Dịch vụ nhận giọng nói bị kẹt ($code)"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Dịch vụ nhận giọng nói đang bận ($code)"
        10 -> "Nhận giọng nói bị giới hạn lượt ($code)"
        else -> "Lỗi nhận giọng nói ($code)"
    }
}
