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
 * listening is continuous, and forwards partial + final results. On any real error it
 * throws the recognizer away and builds a fresh one, since many devices leave it stuck.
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
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var langTag = "en-US"
    private var otherTag: String? = null
    private var errorsInARow = 0
    /** Android 14+: try the on-device recognizer first, which can switch languages by itself. */
    private var useOnDevice = Build.VERSION.SDK_INT >= 34
    private var onDeviceActive = false

    /** Language the recognizer detected for the current utterance (Android 14+, when supported). */
    var onLanguage: ((String) -> Unit)? = null

    /** Listens in [tag], and also in [other] where the phone supports bilingual recognition. */
    fun start(tag: String, other: String? = null) {
        langTag = tag
        otherTag = other
        running = true
        errorsInARow = 0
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

    /** Prefer Google's recognizer: other vendors' services often fail when restarted quickly. */
    private fun create(): SpeechRecognizer {
        if (useOnDevice && otherTag != null && Build.VERSION.SDK_INT >= 34 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            onDeviceActive = true
            onStatus("Nghe song ngữ trên máy…")
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { it.setRecognitionListener(this) }
        }
        onDeviceActive = false
        val services = context.packageManager
            .queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        val google = services.firstOrNull { it.serviceInfo.packageName == "com.google.android.googlequicksearchbox" }
            ?: services.firstOrNull { it.serviceInfo.packageName.startsWith("com.google.") }
        val r = if (google != null) {
            SpeechRecognizer.createSpeechRecognizer(
                context, ComponentName(google.serviceInfo.packageName, google.serviceInfo.name)
            )
        } else SpeechRecognizer.createSpeechRecognizer(context)
        r.setRecognitionListener(this)
        return r
    }

    private fun listen() {
        if (!running) return
        val r = recognizer ?: create().also { recognizer = it }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            val other = otherTag
            if (other != null) {
                if (Build.VERSION.SDK_INT >= 33) {
                    putExtra(RecognizerIntent.EXTRA_EXTRA_ADDITIONAL_LANGUAGES, arrayOf(other))
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    val both = arrayListOf(langTag, other)
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, both)
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_QUICK_RESPONSE)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, both)
                }
            }
        }
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            release()
            retryAfterError("Lỗi khởi động nhận giọng nói: ${e.message}")
        }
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
        onStatus("$message, đang thử lại…")
        restart(300L * errorsInARow)
    }

    override fun onReadyForSpeech(params: Bundle?) = onStatus("Đang nghe…")
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onLanguageDetection(results: Bundle) {
        results.getString(SpeechRecognizer.DETECTED_LANGUAGE)?.let { onLanguage?.invoke(it) }
    }

    /** The on-device recognizer failed: fall back to the normal one for the rest of the session. */
    private fun dropOnDevice(): Boolean {
        if (!onDeviceActive) return false
        useOnDevice = false
        release()
        onStatus("Máy không hỗ trợ nghe song ngữ trên máy, chuyển sang nhận dạng thường…")
        restart(300)
        return true
    }

    override fun onPartialResults(partialResults: Bundle?) {
        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull().orEmpty()
        if (text.isNotBlank()) { errorsInARow = 0; onPartial(text) }
    }

    override fun onResults(results: Bundle?) {
        errorsInARow = 0
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull().orEmpty()
        onFinal(text)
        restart()
    }

    override fun onError(error: Int) {
        if (!running) return
        onFinal("")
        when (error) {
            // Silence: not an error for continuous listening.
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restart()
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                running = false; onGiveUp("Chưa cấp quyền micro cho app")
            }
            12, 13 -> { // ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE
                if (dropOnDevice()) return
                running = false; release()
                onGiveUp("Máy chưa hỗ trợ nhận giọng nói ngôn ngữ $langTag. Vào Cài đặt → Google → Giọng nói để tải ngôn ngữ, hoặc cập nhật ứng dụng Google")
            }
            else -> {
                if (errorsInARow >= 1 && dropOnDevice()) return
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
