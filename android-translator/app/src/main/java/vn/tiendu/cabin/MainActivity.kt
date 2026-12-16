package vn.tiendu.cabin

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    /** One translated piece of speech. Touched only on the main thread. */
    private class Segment(val src: String) {
        val text = StringBuilder()
        var done = false
        var error: String? = null
    }

    private lateinit var spSource: Spinner
    private lateinit var spTarget: Spinner
    private lateinit var tvStatus: TextView
    private lateinit var tvTrStatus: TextView
    private lateinit var tvSource: TextView
    private lateinit var tvTarget: TextView
    private lateinit var svSource: ScrollView
    private lateinit var svTarget: ScrollView
    private lateinit var btnMic: Button
    private lateinit var swSpeak: MaterialSwitch

    private val prefs by lazy { getSharedPreferences("cabin", MODE_PRIVATE) }
    private lateinit var recognizer: ContinuousRecognizer
    private var translator: GeminiTranslator? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var listening = false
    private val segments = mutableListOf<Segment>()
    private var nextToSpeak = 0
    private val sourceLog = StringBuilder()
    private var pendingTail = ""
    private var committed = 0 // tokens of the current utterance already sent for translation

    private val source get() = spSource.selectedItem as Lang
    private val target get() = spTarget.selectedItem as Lang

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startListening() else tvStatus.text = "Cần quyền micro để nghe"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        spSource = findViewById(R.id.spSource)
        spTarget = findViewById(R.id.spTarget)
        tvStatus = findViewById(R.id.tvStatus)
        tvTrStatus = findViewById(R.id.tvTrStatus)
        tvSource = findViewById(R.id.tvSource)
        tvTarget = findViewById(R.id.tvTarget)
        svSource = findViewById(R.id.svSource)
        svTarget = findViewById(R.id.svTarget)
        btnMic = findViewById(R.id.btnMic)
        swSpeak = findViewById(R.id.swSpeak)

        for (sp in listOf(spSource, spTarget)) {
            sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, LANGUAGES)
        }
        spSource.setSelection(prefs.getInt("src", 0))
        spTarget.setSelection(prefs.getInt("tgt", 1))
        val onLangChange = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.edit().putInt("src", spSource.selectedItemPosition)
                    .putInt("tgt", spTarget.selectedItemPosition).apply()
                applyTtsLanguage()
                if (listening) { recognizer.stop(); committed = 0; recognizer.start(source.tag) }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        spSource.onItemSelectedListener = onLangChange
        spTarget.onItemSelectedListener = onLangChange

        findViewById<Button>(R.id.btnSwap).setOnClickListener {
            val s = spSource.selectedItemPosition
            spSource.setSelection(spTarget.selectedItemPosition)
            spTarget.setSelection(s)
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { clearAll() }
        btnMic.setOnClickListener { if (listening) stopListening() else requestStart() }

        swSpeak.isChecked = prefs.getBoolean("speak", false)
        swSpeak.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("speak", on).apply()
            if (on) {
                ensureTts()
                tvStatus.text = "Nên dùng tai nghe để micro không thu lại tiếng đọc"
            } else tts?.stop()
        }
        if (swSpeak.isChecked) ensureTts()

        recognizer = ContinuousRecognizer(this, ::onPartial, ::onFinal, { tvStatus.text = it }) { msg ->
            stopListening()
            tvStatus.text = msg
        }
        rebuildTranslator()
        if (translator == null) showSettings()
    }

    // ---------- listening ----------

    private fun requestStart() {
        if (translator == null) { showSettings(); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            tvStatus.text = "Máy chưa có dịch vụ nhận giọng nói (cài Google app)"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED) startListening()
        else askMic.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startListening() {
        listening = true
        committed = 0
        btnMic.text = "⏹  Dừng"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        recognizer.start(source.tag)
    }

    private fun stopListening() {
        listening = false
        recognizer.stop()
        if (pendingTail.isNotBlank()) onFinal(pendingTail)
        btnMic.text = "🎤  Bắt đầu"
        tvStatus.text = "Đã dừng"
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---------- chunking: send stable pieces while the speaker is still talking ----------

    private fun tokens(text: String): List<String> =
        if (source.noSpaces) text.filterNot { it.isWhitespace() }.map { it.toString() }
        else text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun join(toks: List<String>) = toks.joinToString(if (source.noSpaces) "" else " ")

    private fun onPartial(text: String) {
        val toks = tokens(text)
        val chunk = if (source.noSpaces) CHUNK_CHARS else CHUNK_WORDS
        val tail = if (source.noSpaces) 4 else 2 // last tokens of a partial result still change often
        if (toks.size - committed >= chunk + tail) {
            val end = toks.size - tail
            submit(join(toks.subList(committed, end)))
            committed = end
        }
        pendingTail = if (toks.size > committed) join(toks.subList(committed, toks.size)) else ""
        renderSource()
    }

    private fun onFinal(text: String) {
        val toks = tokens(text)
        if (toks.size > committed) submit(join(toks.subList(committed, toks.size)))
        committed = 0
        pendingTail = ""
        renderSource()
    }

    private fun submit(fragment: String) {
        val tr = translator ?: return
        if (fragment.isBlank()) return
        val ctx = segments.takeLast(3).map { it.src to (if (it.done) it.text.toString() else null) }
        val seg = Segment(fragment)
        segments += seg
        if (sourceLog.isNotEmpty()) sourceLog.append(if (source.noSpaces) "" else " ")
        sourceLog.append(fragment)
        renderTarget()

        // Watchdog: never leave a piece stuck on "…".
        tvTarget.postDelayed({
            if (!seg.done && seg.text.isEmpty()) {
                seg.done = true; seg.error = "timeout"
                tvTrStatus.text = "✗ Gemini không trả lời sau 25 giây (mạng chậm hoặc key bị giới hạn)"
                renderTarget(); speakReady()
            }
        }, 25_000)
        tr.translate(fragment, ctx, source, target,
            onDelta = { d -> runOnUiThread { if (seg.error == null) { seg.text.append(d); renderTarget() } } },
            onDone = { runOnUiThread { if (!seg.done) { seg.done = true; renderTarget(); speakReady() } } },
            onError = { msg -> runOnUiThread {
                if (seg.done) return@runOnUiThread
                seg.done = true; seg.error = msg; tvTrStatus.text = "✗ Lỗi dịch: $msg"; renderTarget(); speakReady()
            } },
        )
    }

    // ---------- rendering ----------

    private fun renderSource() {
        val sep = if (sourceLog.isEmpty() || pendingTail.isEmpty() || source.noSpaces) "" else " "
        tvSource.text = sourceLog.takeLast(MAX_SOURCE_CHARS).toString() + sep + pendingTail
        svSource.post { svSource.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderTarget() {
        val sep = if (target.noSpaces) "" else " "
        tvTarget.text = segments.joinToString(sep) { s ->
            when {
                s.error != null -> "[⚠]"
                s.text.isEmpty() && !s.done -> "…"
                else -> s.text.toString().trim()
            }
        }
        svTarget.post { svTarget.fullScroll(View.FOCUS_DOWN) }
    }

    private fun clearAll() {
        segments.clear()
        nextToSpeak = 0
        sourceLog.clear()
        pendingTail = ""
        tts?.stop()
        renderSource()
        renderTarget()
    }

    // ---------- text to speech (in order) ----------

    private fun ensureTts() {
        if (tts != null) return
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            applyTtsLanguage()
        }
    }

    private fun applyTtsLanguage() {
        if (ttsReady) tts?.language = Locale.forLanguageTag(target.tag)
    }

    private fun speakReady() {
        while (nextToSpeak < segments.size && segments[nextToSpeak].done) {
            val s = segments[nextToSpeak++]
            if (swSpeak.isChecked && ttsReady && s.error == null && s.text.isNotBlank()) {
                tts?.speak(s.text.toString(), TextToSpeech.QUEUE_ADD, null, "seg$nextToSpeak")
            }
        }
    }

    // ---------- settings ----------

    private fun savedKeys(): List<String> =
        (prefs.getString("gkeys", null) ?: prefs.getString("gkey", "")).orEmpty()
            .split('\n', ',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }

    private fun rebuildTranslator() {
        translator?.shutdown()
        val keys = savedKeys()
        val lite = prefs.getBoolean("lite", true)
        translator = if (keys.isEmpty()) null else GeminiTranslator(keys, lite) { msg ->
            runOnUiThread { tvTrStatus.text = msg }
        }
        tvTrStatus.text = if (keys.isEmpty()) "Nhập Gemini API key trong ⚙"
        else "Đang kiểm tra key và tìm model Gemini mới nhất…"
    }

    private fun showSettings() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val keyInput = EditText(this).apply {
            hint = "Mỗi dòng một Gemini API key (AIza…)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            maxLines = 8
            textSize = 13f
            setText(savedKeys().joinToString("\n"))
        }
        val lite = RadioButton(this).apply { text = "Flash-Lite mới nhất — nhanh, nhiều lượt free"; id = View.generateViewId() }
        val flash = RadioButton(this).apply { text = "Flash mới nhất — dịch hay hơn, ít lượt free"; id = View.generateViewId() }
        val group = RadioGroup(this).apply { addView(lite); addView(flash) }
        group.check(if (prefs.getBoolean("lite", true)) lite.id else flash.id)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(TextView(context).apply {
                text = "API key (hết lượt key này sẽ tự chuyển sang key sau)"; alpha = 0.7f
            })
            addView(keyInput)
            addView(TextView(context).apply { text = "\nModel (tự chọn bản mới nhất)"; alpha = 0.7f })
            addView(group)
        }
        AlertDialog.Builder(this)
            .setTitle("Cài đặt")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val keys = keyInput.text.toString().split('\n', ',', ' ', ';')
                    .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                prefs.edit()
                    .putString("gkeys", keys.joinToString("\n"))
                    .putBoolean("lite", group.checkedRadioButtonId == lite.id)
                    .apply()
                rebuildTranslator()
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    override fun onDestroy() {
        recognizer.destroy()
        translator?.shutdown()
        tts?.shutdown()
        super.onDestroy()
    }

    companion object {
        const val CHUNK_WORDS = 12
        const val CHUNK_CHARS = 24
        const val MAX_SOURCE_CHARS = 4000
    }
}
