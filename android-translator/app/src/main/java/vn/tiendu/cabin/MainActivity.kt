package vn.tiendu.cabin

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    /** One translated piece of text. Touched only on the main thread. */
    private class Seg(val src: String) {
        val text = StringBuilder()
        var done = false
        var error: String? = null
    }

    /** One bubble in the conversation: an utterance by one speaker and its translation. */
    private inner class Card(var speaker: Int, var srcTag: String, var tgtTag: String) {
        val segs = mutableListOf<Seg>()
        var closed = false
        var pending = false          // audio sent, waiting for Gemini
        var error: String? = null
        var showName = true          // fast mode shows only the languages
        val created = System.currentTimeMillis()
        var refinedTr: String? = null  // translation after the second pass
        var refining = false
        var refined = false
        var doubt = false            // the second listen could not confirm it
        var sure = 5                 // Gemini's own rating, audio mode
        var wav: ByteArray? = null   // audio mode: the clip this bubble came from
        var group: MutableList<Card>? = null  // audio mode: bubbles from the same clip
        var hs: LiveSession? = null  // history session this bubble belongs to
        var noTts = false            // Live mode speaks with Gemini's own voice
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(5), 0, dp(5)) }
        }
        val tvHead = TextView(this@MainActivity).apply { textSize = 12f; typeface = Typeface.DEFAULT_BOLD }
        val tvSrc = TextView(this@MainActivity).apply {
            textSize = 15f; setTextColor(ContextCompat.getColor(context, R.color.text_soft)); setPadding(0, dp(4), 0, 0)
        }
        val tvTr = TextView(this@MainActivity).apply {
            textSize = 21f; setLineSpacing(0f, 1.12f); setPadding(0, dp(4), 0, 0)
        }

        init {
            view.addView(tvHead); view.addView(tvSrc); view.addView(tvTr)
            view.setOnLongClickListener { correct(this); true }
            view.setOnClickListener { cardMenu(this) }
        }

        val complete get() = closed && !pending && segs.all { it.done }

        fun srcText() = segs.joinToString(if (noSpacesTag(srcTag)) "" else " ") { it.src }

        fun trText() = refinedTr ?: segs.joinToString(if (noSpacesTag(tgtTag)) "" else " ") { s ->
            when {
                s.error != null -> "[⚠]"
                s.text.isEmpty() && !s.done -> "…"
                else -> s.text.toString().trim()
            }
        }

        fun render() {
            val color = speakerColor(speaker)
            view.background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), (color and 0x00FFFFFF) or 0x55000000)
            }
            tvHead.setTextColor(color)
            val mark = when {
                refining -> "   ✨ đang chuốt…"
                doubt -> "   ⚠ chưa chắc"
                refined -> "   ✓"
                else -> ""
            }
            tvHead.text = when {
                pending -> "🎧 Gemini đang nghe và dịch…"
                showName -> "● ${speakerName(speaker)}   ${flagOf(srcTag)} → ${flagOf(tgtTag)}$mark"
                else -> "● ${flagOf(srcTag)} → ${flagOf(tgtTag)}$mark"
            }
            val src = srcText()
            tvSrc.text = src
            tvSrc.visibility = if (src.isBlank()) View.GONE else View.VISIBLE
            tvTr.setTextColor(color)
            tvTr.text = error?.let { "⚠ $it" } ?: trText()
            tvTr.visibility = if (pending && error == null) View.GONE else View.VISIBLE
            if (complete) touchHistory(this)
        }
    }

    /** The history session being recorded, and the bubbles that belong to it. */
    private class LiveSession(val meta: HistorySession) {
        val cards = mutableListOf<Card>()
    }

    private lateinit var spSource: Spinner
    private lateinit var spTarget: Spinner
    private lateinit var spProfile: Spinner
    private lateinit var tgMode: MaterialButtonToggleGroup
    private lateinit var tvModeHint: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvTrStatus: TextView
    private lateinit var tvLive: TextView
    private lateinit var pbLevel: ProgressBar
    private lateinit var svConversation: ScrollView
    private lateinit var llConversation: LinearLayout
    private lateinit var btnMic: Button
    private lateinit var swSpeak: MaterialSwitch
    private lateinit var swNoisy: MaterialSwitch

    private val prefs by lazy { getSharedPreferences("cabin", MODE_PRIVATE) }
    private val profileStore by lazy { ProfileStore(prefs) }
    private lateinit var profiles: MutableList<Profile>
    private val activeProfile: Profile? get() = profiles.getOrNull(spProfile.selectedItemPosition)

    private lateinit var recognizer: ContinuousRecognizer
    private lateinit var capture: AudioCapture
    private var translator: GeminiTranslator? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var listening = false
    private val audioMode get() = tgMode.checkedButtonId == R.id.btnModeAudio
    private val liveMode get() = tgMode.checkedButtonId == R.id.btnModeLive
    private val modeName get() = when { audioMode -> "audio"; liveMode -> "live"; else -> "fast" }
    private var live: LiveTranslator? = null
    private val liveCards = arrayOfNulls<Card>(2)
    private val liveSpeakers = mutableMapOf<String, Int>()
    private val cards = mutableListOf<Card>()
    private var currentCard: Card? = null   // fast mode: the utterance being spoken
    private var nextToSpeak = 0
    private var pendingTail = ""
    private var committed = 0 // tokens of the current utterance already sent for translation

    private val source get() = LANGUAGES[spSource.selectedItemPosition.coerceAtLeast(0)]
    private val target get() = LANGUAGES[spTarget.selectedItemPosition.coerceAtLeast(0)]

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startListening() else tvStatus.text = "Cần quyền micro để nghe"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun speakerColor(s: Int) = speakerColorOf(s)
    private fun speakerName(s: Int) = speakerNameOf(s)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        spSource = findViewById(R.id.spSource)
        spTarget = findViewById(R.id.spTarget)
        spProfile = findViewById(R.id.spProfile)
        tgMode = findViewById(R.id.tgMode)
        tvModeHint = findViewById(R.id.tvModeHint)
        tvStatus = findViewById(R.id.tvStatus)
        tvTrStatus = findViewById(R.id.tvTrStatus)
        tvLive = findViewById(R.id.tvLive)
        pbLevel = findViewById(R.id.pbLevel)
        svConversation = findViewById(R.id.svConversation)
        llConversation = findViewById(R.id.llConversation)
        btnMic = findViewById(R.id.btnMic)
        swSpeak = findViewById(R.id.swSpeak)
        swNoisy = findViewById(R.id.swNoisy)

        for (sp in listOf(spSource, spTarget)) {
            sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                LANGUAGES.map { "${flagOf(it.tag)}  ${it.name}" })
        }
        spSource.setSelection(prefs.getInt("src", 1))
        spTarget.setSelection(prefs.getInt("tgt", 4))
        val onLangChange = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.edit().putInt("src", spSource.selectedItemPosition)
                    .putInt("tgt", spTarget.selectedItemPosition).apply()
                applyTtsLanguage(target.tag)
                updateModeHint()
                if (listening && liveMode) { stopListening(); requestStart() }
                if (listening && !audioMode && !liveMode) { closeCurrentCard(); recognizer.stop(); committed = 0; recognizer.start(source.tag, target.tag) }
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

        profiles = profileStore.load()
        refreshProfileSpinner(profileStore.active)
        spProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { profileStore.active = pos }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        findViewById<Button>(R.id.btnProfile).setOnClickListener { activeProfile?.let { editProfile(it) } }

        tgMode.check(when (prefs.getString("mode", "fast")) {
            "audio" -> R.id.btnModeAudio
            "live" -> R.id.btnModeLive
            else -> R.id.btnModeFast
        })
        tgMode.addOnButtonCheckedListener { _, _, checked ->
            if (!checked) return@addOnButtonCheckedListener
            if (listening) stopListening()
            prefs.edit().putString("mode", modeName).apply()
            updateModeHint()
        }
        updateModeHint()

        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnHistory).setOnClickListener {
            flushHistory.run()
            startActivity(android.content.Intent(this, HistoryActivity::class.java))
        }
        historyStore.purge(prefs.getInt("histDays", 0))
        findViewById<Button>(R.id.btnClear).setOnClickListener { clearAll() }
        btnMic.setOnClickListener { if (listening) stopListening() else requestStart() }

        swSpeak.isChecked = prefs.getBoolean("speak", false)
        swSpeak.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("speak", on).apply()
            live?.playAudio = on
            if (on) {
                ensureTts()
                tvStatus.text = "🔊 Đọc to bản dịch — nên dùng tai nghe để micro không thu lại tiếng đọc"
            } else tts?.stop()
        }
        if (swSpeak.isChecked) ensureTts()

        recognizer = ContinuousRecognizer(this, ::onPartial, ::onFinal, { tvStatus.text = it }) { msg ->
            stopListening()
            tvStatus.text = msg
        }
        recognizer.onLanguage = { tag -> langHint = tag }
        capture = AudioCapture(
            onChunk = { wav, _ -> runOnUiThread { submitAudio(wav) } },
            onLevel = { lvl -> pbLevel.post { pbLevel.progress = (lvl * 100).toInt() } },
            onError = { msg -> runOnUiThread { stopListening(); tvStatus.text = msg } },
        )
        swNoisy.isChecked = prefs.getBoolean("noisy", false)
        capture.noisy = swNoisy.isChecked
        capture.sensitivity = prefs.getInt("sens", 1)
        swNoisy.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("noisy", on).apply()
            capture.noisy = on
            if (listening && audioMode) { capture.stop(); capture.start() }  // switch the mic's noise filter
            if (on) tvStatus.text = "🏭 Chỗ ồn: gửi âm thanh mỗi 3–6 giây cho Gemini tự lọc — tốn lượt free hơn"
        }

        rebuildTranslator()
        if (translator == null) showSettings()
        updater.check(manual = false)
    }

    private val updater by lazy { Updater(this) { tvStatus.text = it } }

    private fun updateModeHint() {
        swNoisy.visibility = if (audioMode) View.VISIBLE else View.GONE
        if (liveMode) {
            tvModeHint.text = "🧪 Gemini 4 Live Translate (thử nghiệm): nghe liên tục và dịch song song ${flagOf(source.tag)} ⇄ ${flagOf(target.tag)} gần như tức thì; bật 🔊 để nghe giọng dịch (nên dùng tai nghe). Chưa tách người nói. ${if (prefs.getBoolean("refineLive", true)) "Mỗi câu tự chuốt lại theo bối cảnh (Flash-Lite)." else "Chạm vào câu để chuốt lại theo bối cảnh."}"
            return
        }
        tvModeHint.text = if (audioMode)
            "Gemini nghe trực tiếp: chính xác hơn, tách màu từng người nói, dịch 2 chiều ${flagOf(source.tag)} ⇄ ${flagOf(target.tag)}. Chậm hơn 1–3 giây, tốn lượt free hơn."
        else
            if (prefs.getBoolean("bilingualRec", true))
                "Điện thoại thử nghe song ngữ ${flagOf(source.tag)} ⇄ ${flagOf(target.tag)}, tự đổi chiều dịch. Nhanh nhất, không tách người nói."
            else
                "Điện thoại nghe ${flagOf(source.tag)}, dịch sang ${flagOf(target.tag)} (câu có chữ ${flagOf(target.tag)} tự dịch ngược lại). Nhanh nhất. Hai bên nói 2 thứ tiếng → dùng 🎧 Gemini nghe."
    }

    // ---------- listening ----------

    private fun requestStart() {
        if (translator == null) { showSettings(); return }
        if (!audioMode && !liveMode && !SpeechRecognizer.isRecognitionAvailable(this)) {
            tvStatus.text = "Máy chưa có dịch vụ nhận giọng nói (cài Google app) — hãy dùng chế độ 🎧 Gemini nghe"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED) startListening()
        else askMic.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startListening() {
        listening = true
        committed = 0
        liveSession = LiveSession(HistorySession(System.currentTimeMillis(), "",
            activeProfile?.name.orEmpty(), modeName, source.tag, target.tag))
        btnMic.text = "⏹  Dừng"
        btnMic.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.stop))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (liveMode) {
            startLive()
        } else if (audioMode) {
            pbLevel.visibility = View.VISIBLE
            tvStatus.text = "🎧 Đang nghe — mỗi khi người nói ngừng, Gemini sẽ dịch đoạn đó"
            capture.start()
        } else {
            translator?.warmUp()
            recognizer.start(source.tag, target.tag)
        }
    }

    private fun stopListening() {
        listening = false
        ui.removeCallbacks(flushPause)
        recognizer.stop()
        capture.stop()          // sends the last unfinished utterance, if any
        capture.stream = null
        live?.stop(); live = null
        liveCards.forEach { it?.let { c -> c.closed = true; c.segs.forEach { s -> s.done = true }; c.render() } }
        liveCards.fill(null)
        if (pendingTail.isNotBlank()) onFinal(pendingTail)
        closeCurrentCard()
        liveSession?.let { markDirty(it) }
        liveSession = null
        pbLevel.visibility = View.GONE
        tvLive.visibility = View.GONE
        btnMic.text = "🎤  Bắt đầu"
        btnMic.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        tvStatus.text = "Đã dừng"
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---------- fast mode: phone recognizes, Gemini translates text ----------

    private var langHint: String? = null   // language the recognizer reported, if any

    /** Which side of the pair the current speech is in: decides the translation direction. */
    private fun sideOf(text: String) = pickSide(text, source, target, langHint)

    private fun tokens(text: String, lang: Lang): List<String> =
        if (lang.noSpaces) text.filterNot { it.isWhitespace() }.map { it.toString() }
        else text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun join(toks: List<String>, lang: Lang) = toks.joinToString(if (lang.noSpaces) "" else " ")

    private val ui = Handler(Looper.getMainLooper())
    private var lastToks: List<String> = emptyList()
    private var lastSide: Lang? = null

    /** Speaker paused briefly: translate what is pending without waiting for the final result. */
    private val flushPause = Runnable {
        val side = lastSide ?: return@Runnable
        if (listening && lastToks.size > committed) {
            submit(join(lastToks.subList(committed, lastToks.size), side), side)
            committed = lastToks.size
            pendingTail = ""
            showLive()
        }
    }

    private fun onPartial(text: String) {
        val side = sideOf(text)
        val toks = tokens(text, side)
        // Small fragments = fast first words; bigger ones while the free quota is throttled.
        val throttled = (translator?.throttledUntil ?: 0L) > System.currentTimeMillis()
        val chunk = when {
            side.noSpaces -> if (throttled) CHUNK_CHARS * 2 else CHUNK_CHARS
            else -> if (throttled) CHUNK_WORDS * 2 else CHUNK_WORDS
        }
        val tail = if (side.noSpaces) 2 else 1 // last tokens of a partial result still change often
        lastToks = toks
        lastSide = side
        ui.removeCallbacks(flushPause)
        if (toks.size > committed) ui.postDelayed(flushPause, PAUSE_MS)
        if (toks.size - committed >= chunk + tail) {
            val end = toks.size - tail
            submit(join(toks.subList(committed, end), side), side)
            committed = end
        }
        pendingTail = if (toks.size > committed) join(toks.subList(committed, toks.size), side) else ""
        showLive()
    }

    private fun onFinal(text: String) {
        ui.removeCallbacks(flushPause)
        val side = sideOf(text)
        val toks = tokens(text, side)
        if (toks.size > committed) submit(join(toks.subList(committed, toks.size), side), side)
        committed = 0
        pendingTail = ""
        langHint = null
        closeCurrentCard()
        showLive()
    }

    private fun showLive() {
        tvLive.text = "🎤 $pendingTail"
        tvLive.visibility = if (listening && pendingTail.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun closeCurrentCard() {
        currentCard?.let { it.closed = true; it.render(); maybeRefineFast(it) }
        currentCard = null
        speakReady()
    }

    private fun newCard(speaker: Int, srcTag: String, tgtTag: String, at: Int = cards.size): Card {
        val c = Card(speaker, srcTag, tgtTag)
        c.hs = liveSession
        liveSession?.cards?.add(c)
        cards.add(at, c)
        cards.dropLast(30).forEach { it.wav = null }   // keep audio only for recent bubbles
        llConversation.addView(c.view, at)
        c.render()
        scrollDown()
        return c
    }

    private fun submit(fragment: String, from: Lang) {
        val tr = translator ?: return
        if (fragment.isBlank()) return
        val to = if (from.tag == source.tag) target else source
        val ctx = cards.flatMap { it.segs }.takeLast(3).map { it.src to (if (it.done) it.text.toString() else null) }
        // The other side started talking: close the bubble and open one for them.
        if (currentCard?.srcTag?.let { it != from.tag } == true) closeCurrentCard()
        val card = currentCard ?: newCard(if (from.tag == source.tag) 1 else 2, from.tag, to.tag)
            .also { it.showName = false; it.render(); currentCard = it }
        val seg = Seg(fragment)
        card.segs += seg
        card.render()

        val finish = { err: String? ->
            if (!seg.done) {
                seg.done = true
                seg.error = err
                if (err != null) tvTrStatus.text = "✗ Lỗi dịch: $err"
                card.render(); speakReady()
                maybeRefineFast(card)
            }
        }
        // Watchdog: never leave a piece stuck on "…".
        llConversation.postDelayed({
            if (!seg.done && seg.text.isEmpty()) finish("Gemini không trả lời sau 25 giây")
        }, 25_000)
        tr.translate(fragment, ctx, from, to, activeProfile,
            onDelta = { d -> runOnUiThread { if (!seg.done) { seg.text.append(d); card.render(); scrollDown() } } },
            onDone = { runOnUiThread { finish(null) } },
            onError = { msg -> runOnUiThread { finish(msg) } },
        )
    }

    // ---------- audio mode: Gemini listens, separates speakers, translates both ways ----------

    private fun submitAudio(wav: ByteArray) {
        val tr = translator ?: return
        val history = cards.filter { it.complete && it.error == null }.takeLast(8).map {
            "${speakerName(it.speaker)} (${it.srcTag.take(2)}): ${it.srcText()} → ${it.trText()}"
        }
        val group = mutableListOf(newCard(0, source.tag, target.tag).apply { pending = true; render() })
        tr.translateAudio(wav, history, source, target, activeProfile,
            onUpdate = { items, final -> runOnUiThread {
                fill(group, items, final)
                if (final) {
                    group.forEach { it.wav = wav; it.group = group }
                    group.forEach { fixDirection(it) }
                    maybeRefineAudio(group)
                }
            } },
            onError = { msg -> runOnUiThread {
                val card = group.firstOrNull() ?: return@runOnUiThread
                group.drop(1).forEach { removeCard(it) }
                card.pending = false; card.closed = true; card.error = msg; card.render()
                tvTrStatus.text = "✗ Lỗi: $msg"
                speakReady()
            } },
        )
    }

    private fun norm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }

    private fun removeCard(c: Card) {
        cards.remove(c); llConversation.removeView(c.view)
        c.hs?.let { it.cards.remove(c); markDirty(it) }
    }

    /**
     * Shows the turns Gemini has heard so far in this utterance's bubbles (one per turn),
     * growing as the reply streams in; [final] marks them complete for read-aloud.
     */
    private fun fill(group: MutableList<Card>, heard: List<HeardItem>, final: Boolean) {
        if (group.isEmpty() || cards.indexOf(group[0]) < 0) return  // cleared meanwhile
        // A turn identical to one already shown is almost always made up: drop it.
        val shown = cards.filter { it !in group }.takeLast(10).map { norm(it.srcText()) }.toSet()
        val items = heard.filter { norm(it.source) !in shown }
        if (items.isEmpty()) {
            if (final) { group.forEach { removeCard(it) }; group.clear(); speakReady() }
            return
        }
        while (group.size < items.size) {
            group += newCard(0, "", "", cards.indexOf(group.last()) + 1)
        }
        items.forEachIndexed { i, item ->
            val c = group[i]
            val srcTag = tagOf(item.lang.ifBlank { source.tag })
            c.speaker = item.speaker.coerceAtLeast(1)
            c.srcTag = srcTag
            c.tgtTag = if (srcTag.take(2) == target.tag.take(2)) source.tag else target.tag
            c.segs.clear()
            c.segs += Seg(item.source).apply { text.append(item.translation); done = final }
            c.refinedTr = null
            c.sure = item.sure
            c.pending = false
            c.closed = final
            c.render()
        }
        if (final) {
            while (group.size > items.size) removeCard(group.removeAt(group.size - 1))
            speakReady()
        }
        scrollDown()
    }

    // ---------- 🧪 Live: Gemini Live Translate, two sessions side by side ----------

    private fun startLive() {
        val tr = translator ?: return
        val a = source; val b = target
        tvStatus.text = "🧪 Đang kết nối Gemini Live…"
        pbLevel.visibility = View.VISIBLE
        liveSpeakers.clear()
        val lt = LiveTranslator(LiveTranslator.MODEL, a, b,
            keyProvider = { tr.liveKey() },
            onKeyFailed = { k, permanent -> tr.liveKeyFailed(k, permanent) },
            listener = object : LiveTranslator.Listener {
                override fun onTurn(side: Int, source: String, translation: String, speaker: String?, final: Boolean) {
                    runOnUiThread { liveTurn(side, if (side == 0) a else b, if (side == 0) b else a, source, translation, speaker, final) }
                }
                override fun onStatus(text: String) { runOnUiThread { tvStatus.text = text } }
                override fun onError(text: String) { runOnUiThread { stopListening(); tvStatus.text = "✗ $text" } }
            })
        lt.playAudio = swSpeak.isChecked
        live = lt
        capture.stream = { pcm -> lt.send(pcm) }
        lt.start()
        capture.start()
    }

    private fun liveTurn(side: Int, from: Lang, to: Lang, src: String, tr: String, speaker: String?, final: Boolean) {
        if (!listening) return
        val who = speaker?.let { liveSpeakers.getOrPut(it) { liveSpeakers.size + 1 } } ?: (side + 1)
        val c = liveCards[side]?.takeIf { cards.contains(it) }
            ?: newCard(who, from.tag, to.tag).also { it.showName = speaker != null; it.noTts = true; liveCards[side] = it }
        c.segs.clear()
        c.segs += Seg(src).apply { text.append(tr); done = final }
        c.closed = final
        c.render()
        scrollDown()
        if (final) {
            liveCards[side] = null; speakReady()
            // Live ignores the context profile: re-translate each finished sentence with it.
            if (prefs.getBoolean("refineLive", true) && src.isNotBlank()) refineCard(c)
        }
    }

    // ---------- second pass: "chuốt lại" ----------

    /**
     * Both languages are always translated: a turn whose "translation" came back in the
     * language it was spoken in (left as is) is translated again into the other language.
     */
    private fun fixDirection(c: Card) {
        val tr = translator ?: return
        val src = c.srcText(); val out = c.trText()
        if (src.isBlank() || out.isBlank() || c.error != null) return
        val from = pickSide(src, source, target, null)
        val outSide = pickSide(out, source, target, null)
        val same = norm(src) == norm(out)
        if (outSide != from && !same) return
        val to = if (from == source) target else source
        c.srcTag = from.tag; c.tgtTag = to.tag
        c.refining = true; c.render()
        tr.refineText(src, "", contextBefore(c).takeLast(3).map { it.srcText() to it.trText() }, from, to, activeProfile,
            onResult = { t -> runOnUiThread { c.refining = false; if (t.isNotBlank()) c.refinedTr = t; c.render() } },
            onError = { _ -> runOnUiThread { c.refining = false; c.render() } },
        )
    }

    /** Fast mode: a sentence translated in several pieces is re-translated as a whole. */
    private fun maybeRefineFast(c: Card) {
        if (!prefs.getBoolean("refineFast", true) || c.wav != null) return
        if (!c.closed || c.refined || c.refining || c.error != null || c.segs.size < 2) return
        if (c.segs.any { !it.done || it.error != null }) return
        refineCard(c)
    }

    /** Audio mode: 0 = off, 1 = when Gemini was not sure (default), 2 = every clip. */
    private fun maybeRefineAudio(group: MutableList<Card>) {
        val mode = prefs.getInt("refineAudio", 1)
        if (mode == 0 || group.isEmpty()) return
        if (mode == 1 && group.none { it.sure <= 3 }) return
        refineCard(group[0])
    }

    private fun contextBefore(c: Card): List<Card> {
        val i = cards.indexOf(c).let { if (it < 0) cards.size else it }
        return cards.subList(0, i).filter { it.complete && it.error == null && it.group?.contains(c) != true }
    }

    private fun refineCard(c: Card) {
        val tr = translator ?: run { tvTrStatus.text = "Nhập Gemini API key trong ⚙"; return }
        val wav = c.wav
        if (wav != null) {
            val group = c.group ?: mutableListOf(c)
            if (group.any { it.refining }) return
            val history = contextBefore(group[0]).takeLast(8).map {
                "${speakerName(it.speaker)} (${it.srcTag.take(2)}): ${it.srcText()} → ${it.trText()}"
            }
            val draft = group.map { HeardItem(it.speaker, it.srcTag.take(2), it.srcText(), it.trText(), it.sure) }
            group.forEach { it.refining = true; it.render() }
            tr.refineAudio(wav, history, draft, source, target, activeProfile,
                onResult = { items -> runOnUiThread { applyAudioRefine(group, wav, items) } },
                onError = { msg -> runOnUiThread {
                    group.forEach { it.refining = false; it.render() }
                    tvTrStatus.text = "✗ Chuốt lại lỗi: $msg"
                } },
            )
            return
        }
        val sentence = c.srcText()
        if (sentence.isBlank() || c.refining) return
        val ctx = contextBefore(c).takeLast(3).map { it.srcText() to it.trText() }
        c.refining = true; c.render()
        tr.refineText(sentence, c.trText(), ctx, langOf(c.srcTag, source), langOf(c.tgtTag, target), activeProfile,
            onResult = { t -> runOnUiThread {
                c.refining = false
                if (t.isNotBlank()) { c.refinedTr = t; c.refined = true }
                c.render()
            } },
            onError = { msg -> runOnUiThread {
                c.refining = false; c.render()
                tvTrStatus.text = "✗ Chuốt lại lỗi: $msg"
            } },
        )
    }

    private fun applyAudioRefine(group: MutableList<Card>, wav: ByteArray, items: List<HeardItem>) {
        if (group.isEmpty() || cards.indexOf(group[0]) < 0) return
        if (items.isEmpty()) {   // the careful listen heard nothing clear: keep the draft, flagged
            group.forEach { it.refining = false; it.doubt = true; it.render() }
            return
        }
        fill(group, items, true)
        val hs = group.firstNotNullOfOrNull { it.hs }
        group.forEach {
            if (it.hs == null && hs != null) { it.hs = hs; hs.cards += it }
            it.wav = wav; it.group = group
            it.refining = false; it.refined = true; it.doubt = false
            it.render()
        }
    }

    /** Tap on a bubble. */
    private fun cardMenu(c: Card) {
        if (c.pending) return
        val canRefine = c.wav != null || c.srcText().isNotBlank()
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (canRefine) items += "✨ Chuốt lại câu này" to { c.refined = false; c.doubt = false; refineCard(c) }
        items += "✎ Sửa và dạy app" to { correct(c) }
        items += "📋 Sao chép" to {
            val clip = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clip.setPrimaryClip(android.content.ClipData.newPlainText("cabin", c.srcText() + "\n→ " + c.trText()))
            tvTrStatus.text = "Đã sao chép"
        }
        AlertDialog.Builder(this).setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    // ---------- history ----------

    private val historyStore by lazy { HistoryStore(this) }
    private var liveSession: LiveSession? = null
    private val dirtySessions = mutableSetOf<LiveSession>()
    private val flushHistory = Runnable {
        for (ls in dirtySessions) writeSession(ls)
        dirtySessions.clear()
    }

    private fun touchHistory(c: Card) { c.hs?.let { markDirty(it) } }

    private fun markDirty(ls: LiveSession) {
        dirtySessions += ls
        ui.removeCallbacks(flushHistory)
        ui.postDelayed(flushHistory, 1000)
    }

    private fun writeSession(ls: LiveSession) {
        val ordered = ls.cards.sortedBy { c -> cards.indexOf(c).let { i -> if (i < 0) Int.MAX_VALUE else i } }
        val items = ordered.filter { it.complete && it.error == null && it.trText().isNotBlank() }.map {
            HistoryItem(it.created, it.speaker, it.srcTag, it.tgtTag,
                it.srcText(), it.trText(), it.refined)
        }
        // Keep a title the user gave the session in the history screen meanwhile.
        historyStore.load(ls.meta.id)?.let { if (it.title.isNotBlank()) ls.meta.title = it.title }
        if (items.isEmpty()) { historyStore.delete(ls.meta.id); return }
        ls.meta.items = items
        ls.meta.end = items.maxOf { it.time }.coerceAtLeast(ls.meta.end)
        if (ls === liveSession) ls.meta.end = System.currentTimeMillis()
        runCatching { historyStore.save(ls.meta) }
    }

    // ---------- conversation ----------

    private fun scrollDown() = svConversation.post { svConversation.fullScroll(View.FOCUS_DOWN) }

    private fun clearAll() {
        cards.clear()
        currentCard = null
        llConversation.removeAllViews()
        nextToSpeak = 0
        pendingTail = ""
        tts?.stop()
        showLive()
    }

    // ---------- text to speech (in order) ----------

    private fun ensureTts() {
        if (tts != null) return
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            applyTtsLanguage(target.tag)
        }
    }

    private fun applyTtsLanguage(tag: String) {
        if (ttsReady) tts?.language = Locale.forLanguageTag(tag)
    }

    private fun speakReady() {
        while (nextToSpeak < cards.size && cards[nextToSpeak].complete) {
            val c = cards[nextToSpeak++]
            if (swSpeak.isChecked && ttsReady && !c.noTts && c.error == null && c.segs.none { it.error != null }) {
                val text = c.trText()
                if (text.isNotBlank()) {
                    applyTtsLanguage(c.tgtTag)
                    tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "card$nextToSpeak")
                }
            }
        }
    }

    // ---------- settings ----------

    private fun savedKeys() = vn.tiendu.cabin.savedKeys(prefs)

    private fun rebuildTranslator() {
        translator?.shutdown()
        val keys = savedKeys()
        val lite = prefs.getBoolean("lite", true)
        translator = if (keys.isEmpty()) null else GeminiTranslator(keys, lite, onInfo = { msg ->
            runOnUiThread { tvTrStatus.text = msg }
        }).also { it.refineWithFlash = prefs.getBoolean("refineFlash", false) }
        tvTrStatus.text = if (keys.isEmpty()) "Nhập Gemini API key trong ⚙"
        else "Đang kiểm tra key và tìm model Gemini mới nhất…"
    }

    private fun showSettings() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val keysButton = Button(this).apply {
            text = "🔑 Quản lý key Gemini (${savedKeys().size} key) — thêm, đặt tên, xoá"
            isAllCaps = false
            setOnClickListener { showKeys() }
        }
        val lite = RadioButton(this).apply { text = "Flash-Lite mới nhất — nhanh, nhiều lượt free"; id = View.generateViewId() }
        val flash = RadioButton(this).apply { text = "Flash mới nhất — dịch hay hơn, ít lượt free"; id = View.generateViewId() }
        val group = RadioGroup(this).apply { addView(lite); addView(flash) }
        group.check(if (prefs.getBoolean("lite", true)) lite.id else flash.id)
        val sensNames = arrayOf("Thường", "Cao", "Rất cao (nghe cả giọng nhỏ, xa)")
        val sens = android.widget.Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, sensNames)
            setSelection(prefs.getInt("sens", 1))
        }
        val refineFast = android.widget.CheckBox(this).apply {
            text = "✨ Chế độ Nhanh: dịch lại cả câu cho liền mạch sau khi người nói ngừng"
            isChecked = prefs.getBoolean("refineFast", true)
        }
        val refineAudio = android.widget.Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("Tắt", "Tự động khi Gemini không chắc", "Luôn chuốt lại mọi câu"))
            setSelection(prefs.getInt("refineAudio", 1))
        }
        val refineLive = android.widget.CheckBox(this).apply {
            text = "✨ 🧪 Live: tự chuốt lại từng câu theo bối cảnh/thuật ngữ (Flash-Lite, mỗi câu tốn 1 lượt)"
            isChecked = prefs.getBoolean("refineLive", true)
        }
        val refineFlash = android.widget.CheckBox(this).apply {
            text = "Chuốt lại bằng Flash (hay hơn, nhưng free chỉ ~5 lượt/phút, ~20 lượt/ngày). Tắt = Flash-Lite"
            isChecked = prefs.getBoolean("refineFlash", false)
        }
        val bilingual = android.widget.CheckBox(this).apply {
            text = "⚡ Nhanh: nghe song song 2 ngôn ngữ (Android 13+; máy không hỗ trợ sẽ tự lùi về nghe 1 ngôn ngữ — tắt nếu chế độ Nhanh không nghe)"
            isChecked = prefs.getBoolean("bilingualRec", true)
            setPadding(0, pad / 2, 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(TextView(context).apply {
                text = "Gemini API key — hết lượt key này app tự chuyển sang key sau"; alpha = 0.7f
            })
            addView(keysButton)
            addView(TextView(context).apply { text = "\nModel (tự chọn bản mới nhất)"; alpha = 0.7f })
            addView(group)
            addView(bilingual)
            addView(TextView(context).apply { text = "\nĐộ nhạy micro khi 🎧 Gemini nghe"; alpha = 0.7f })
            addView(sens)
            addView(TextView(context).apply { text = "\nChuốt lại bản dịch"; alpha = 0.7f })
            addView(refineFast)
            addView(TextView(context).apply {
                text = "🎧 Gemini nghe — nghe lại đoạn ghi âm (tốn thêm lượt):"; textSize = 13f
            })
            addView(refineAudio)
            addView(refineLive)
            addView(refineFlash)
        }
        AlertDialog.Builder(this)
            .setTitle("Cài đặt · phiên bản ${BuildConfig.VERSION_NAME}")
            .setNeutralButton("Kiểm tra cập nhật") { _, _ -> updater.check(manual = true) }
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putBoolean("lite", group.checkedRadioButtonId == lite.id)
                    .putBoolean("bilingualRec", bilingual.isChecked)
                    .putInt("sens", sens.selectedItemPosition)
                    .putBoolean("refineFast", refineFast.isChecked)
                    .putInt("refineAudio", refineAudio.selectedItemPosition)
                    .putBoolean("refineFlash", refineFlash.isChecked)
                    .putBoolean("refineLive", refineLive.isChecked)
                    .apply()
                if (bilingual.isChecked) prefs.edit().putInt("recLevel3", 0).apply()  // try again from the top
                capture.sensitivity = sens.selectedItemPosition
                updateModeHint()
                rebuildTranslator()
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    // ---------- Gemini keys ----------

    private fun storeKeys(keys: List<Pair<String, String>>) {
        prefs.edit().putString("gkeys", keys.joinToString("\n") { "${it.first}: ${it.second}" }).apply()
        rebuildTranslator()
    }

    private fun maskKey(k: String) = if (k.length > 12) k.take(6) + "…" + k.takeLast(4) else "…"

    /** List of keys: tap one to rename, test or delete it; add new ones. */
    private fun showKeys() {
        val keys = savedKeys()
        val rows = keys.map { (name, k) ->
            "🔑 $name\n     ${maskKey(k)}   ${translator?.statusOf(k) ?: ""}"
        }.toTypedArray()
        val b = AlertDialog.Builder(this)
            .setTitle("Key Gemini (${keys.size})")
            .setPositiveButton("＋ Thêm key") { _, _ -> addKey() }
            .setNeutralButton("Tạo key mới…") { _, _ ->
                runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://aistudio.google.com/apikey"))) }
            }
            .setNegativeButton("Đóng", null)
        if (rows.isEmpty()) b.setMessage("Chưa có key nào.\n\nBấm \"Tạo key mới…\" để mở Google AI Studio, tạo key miễn phí, copy rồi quay lại bấm \"＋ Thêm key\".\n\nMỗi key nên tạo ở một Google account khác thì mới cộng thêm lượt free.")
        else b.setItems(rows) { _, i -> keyMenu(i) }
        b.show()
    }

    private fun keyMenu(i: Int) {
        val keys = savedKeys().toMutableList()
        val (name, k) = keys.getOrNull(i) ?: return
        val items = arrayOf("✏ Đổi tên", "🧪 Kiểm tra key", "⬆ Dùng key này trước", "🗑 Xoá key")
        AlertDialog.Builder(this).setTitle("$name · ${maskKey(k)}").setItems(items) { _, w ->
            when (w) {
                0 -> {
                    val et = EditText(this).apply { setText(name); setSingleLine() }
                    AlertDialog.Builder(this).setTitle("Tên key")
                        .setView(LinearLayout(this).apply { setPadding(dp(16), dp(8), dp(16), 0); addView(et, LinearLayout.LayoutParams(-1, -2)) })
                        .setPositiveButton("Lưu") { _, _ ->
                            keys[i] = et.text.toString().trim().ifBlank { name } to k
                            storeKeys(keys); showKeys()
                        }
                        .setNegativeButton("Huỷ") { _, _ -> showKeys() }.show()
                }
                1 -> testKey(name, k) { showKeys() }
                2 -> { keys.removeAt(i); keys.add(0, name to k); storeKeys(keys); showKeys() }
                3 -> AlertDialog.Builder(this).setMessage("Xoá key \"$name\"?")
                    .setPositiveButton("Xoá") { _, _ -> keys.removeAt(i); storeKeys(keys); showKeys() }
                    .setNegativeButton("Huỷ") { _, _ -> showKeys() }.show()
            }
        }.show()
    }

    private fun testKey(name: String, k: String, then: () -> Unit = {}) {
        tvTrStatus.text = "Đang kiểm tra key «$name»…"
        Thread {
            val err = GeminiTranslator.checkKey(k)
            runOnUiThread {
                tvTrStatus.text = if (err == null) "✓ Key «$name» hoạt động" else "✗ Key «$name»: $err"
                android.widget.Toast.makeText(this, tvTrStatus.text, android.widget.Toast.LENGTH_LONG).show()
                then()
            }
        }.start()
    }

    private fun addKey() {
        val keys = savedKeys()
        val name = EditText(this).apply { hint = "Tên để nhận biết, vd: Key Lan, Key cty"; setSingleLine() }
        val key = EditText(this).apply {
            hint = "Dán API key (AIza…)"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val paste = Button(this).apply {
            text = "📋 Dán từ bộ nhớ tạm"; isAllCaps = false
            setOnClickListener {
                val clip = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val t = clip.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                key.setText(Regex("AIza[0-9A-Za-z_\\-]{20,}").find(t)?.value ?: t.trim())
            }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(label("Tên key")); addView(name)
            addView(label("API key")); addView(key); addView(paste)
            addView(label("Có thể dán nhiều key cùng lúc (mỗi dòng một key) — app tự đặt tên Key 1, Key 2…"))
        }
        AlertDialog.Builder(this).setTitle("＋ Thêm key Gemini").setView(box)
            .setPositiveButton("Lưu và kiểm tra") { _, _ ->
                val raw = key.text.toString().trim()
                val found = Regex("AIza[0-9A-Za-z_\\-]{20,}").findAll(raw).map { it.value }.toList()
                    .ifEmpty { listOf(raw).filter { it.length >= 20 && !it.contains(' ') } }
                if (found.isEmpty()) { tvTrStatus.text = "Key không đúng dạng (key Gemini bắt đầu bằng AIza…)"; showKeys(); return@setPositiveButton }
                val out = keys.toMutableList()
                val added = mutableListOf<Pair<String, String>>()
                for ((j, k) in found.withIndex()) {
                    if (out.any { it.second == k }) continue
                    var n = name.text.toString().trim().let { if (it.isNotBlank() && j == 0) it else "" }
                    if (n.isBlank()) { var c = out.size + 1; while (out.any { it.first == "Key $c" }) c++; n = "Key $c" }
                    out += n to k; added += n to k
                }
                if (added.isEmpty()) { tvTrStatus.text = "Key này đã có trong danh sách"; showKeys(); return@setPositiveButton }
                storeKeys(out)
                testKey(added[0].first, added[0].second) { showKeys() }
            }
            .setNegativeButton("Huỷ") { _, _ -> showKeys() }
            .show()
    }

    // ---------- context profiles ----------

    private fun refreshProfileSpinner(select: Int) {
        spProfile.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            profiles.map { if (it.examples.isEmpty()) it.name else "${it.name} (${it.examples.size} câu mẫu)" })
        spProfile.setSelection(select.coerceIn(0, profiles.size - 1))
    }

    private fun saveProfiles(select: Int = spProfile.selectedItemPosition) {
        profileStore.save(profiles)
        refreshProfileSpinner(select)
    }

    private fun multiline(hintText: String, value: String, lines: Int) = EditText(this).apply {
        hint = hintText
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = lines; maxLines = lines * 2
        textSize = 13f
        gravity = android.view.Gravity.TOP
        setText(value)
    }

    private fun label(t: String) = TextView(this).apply { text = t; alpha = 0.7f; setPadding(0, 16, 0, 0) }

    private fun editProfile(p: Profile) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val name = EditText(this).apply { setText(p.name); hint = "Tên bối cảnh" }
        val ctx = multiline("Mô tả bối cảnh: ngành, chủ đề, cách xưng hô…", p.context, 4)
        val glo = multiline("Mỗi dòng: thuật ngữ Việt = 한국어 = English", p.glossary, 6)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(name)
            addView(label("Bối cảnh")); addView(ctx)
            addView(label("Thuật ngữ")); addView(glo)
            addView(label("Câu mẫu đã học: ${p.examples.size} (nhấn giữ một thẻ hội thoại để thêm)"))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Sửa bối cảnh")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                p.name = name.text.toString().ifBlank { "Bối cảnh" }
                p.context = ctx.text.toString()
                p.glossary = glo.text.toString()
                saveProfiles()
            }
            .setNeutralButton("Thêm…") { _, _ -> profileMenu(p) }
            .setNegativeButton("Huỷ", null)
            .create()
        dlg.show()
    }

    private fun profileMenu(p: Profile) {
        val items = arrayOf("Tạo bối cảnh mới", "Nhân bản bối cảnh này", "Xuất (copy) bối cảnh này",
            "Nhập bối cảnh từ clipboard", "Xem / xoá câu mẫu", "Xoá bối cảnh này", "Khôi phục bối cảnh XNK mẫu")
        AlertDialog.Builder(this).setItems(items) { _, which ->
            val clip = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            when (which) {
                0 -> { profiles += Profile("Bối cảnh mới", "", ""); saveProfiles(profiles.size - 1); editProfile(profiles.last()) }
                1 -> { profiles += Profile.fromJson(p.toJson()).also { it.name = p.name + " (bản sao)" }; saveProfiles(profiles.size - 1) }
                2 -> {
                    clip.setPrimaryClip(android.content.ClipData.newPlainText("profile", p.toJson().toString(2)))
                    tvTrStatus.text = "Đã copy bối cảnh \"${p.name}\" — gửi cho người khác để họ nhập"
                }
                3 -> try {
                    val text = clip.primaryClip?.getItemAt(0)?.coerceToText(this).toString()
                    profiles += Profile.fromJson(org.json.JSONObject(text))
                    saveProfiles(profiles.size - 1)
                    tvTrStatus.text = "Đã nhập bối cảnh \"${profiles.last().name}\""
                } catch (e: Exception) { tvTrStatus.text = "Clipboard không chứa bối cảnh hợp lệ" }
                4 -> showExamples(p)
                5 -> if (profiles.size > 1) {
                    AlertDialog.Builder(this).setMessage("Xoá bối cảnh \"${p.name}\"?")
                        .setPositiveButton("Xoá") { _, _ -> profiles.remove(p); saveProfiles(0) }
                        .setNegativeButton("Huỷ", null).show()
                }
                6 -> { profiles.add(0, ProfileStore.XNK); saveProfiles(0) }
            }
        }.show()
    }

    private fun showExamples(p: Profile) {
        if (p.examples.isEmpty()) { tvTrStatus.text = "Chưa có câu mẫu nào"; return }
        val items = p.examples.map { "${it.src}\n→ ${it.tgt}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Chạm để xoá câu mẫu")
            .setItems(items) { _, i ->
                p.examples.removeAt(i); saveProfiles(); showExamples(p)
            }
            .setNegativeButton("Đóng", null).show()
    }

    /** Long-press on a bubble: correct it and teach the active context profile. */
    private fun correct(card: Card) {
        if (card.pending) return
        val p = activeProfile ?: return
        val src = multiline("Câu gốc (sửa nếu nghe sai)", card.srcText(), 2)
        val tgt = multiline("Bản dịch đúng", card.trText(), 3)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(label("Câu gốc ${flagOf(card.srcTag)}")); addView(src)
            addView(label("Bản dịch đúng ${flagOf(card.tgtTag)}")); addView(tgt)
            addView(label("Lưu vào bối cảnh: ${p.name}"))
        }
        AlertDialog.Builder(this).setTitle("✎ Sửa và dạy app")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val s = src.text.toString().trim(); val t = tgt.text.toString().trim()
                if (s.isEmpty() || t.isEmpty()) return@setPositiveButton
                p.examples.removeAll { it.src.equals(s, ignoreCase = true) && it.srcTag == card.srcTag && it.tgtTag == card.tgtTag }
                p.examples += Example(card.srcTag, card.tgtTag, s, t)
                card.segs.clear()
                card.segs += Seg(s).apply { text.append(t); done = true }
                card.refinedTr = null; card.refined = true; card.doubt = false
                card.error = null
                card.render()
                saveProfiles()
                tvTrStatus.text = "✓ Đã lưu câu mẫu vào \"${p.name}\" (${p.examples.size} câu)"
            }
            .setNegativeButton("Huỷ", null).show()
    }

    override fun onPause() {
        super.onPause()
        flushHistory.run()
    }

    override fun onDestroy() {
        flushHistory.run()
        recognizer.destroy()
        capture.stop()
        translator?.shutdown()
        tts?.shutdown()
        super.onDestroy()
    }

    companion object {
        const val CHUNK_WORDS = 6
        const val CHUNK_CHARS = 14
        const val PAUSE_MS = 650L
    }
}
