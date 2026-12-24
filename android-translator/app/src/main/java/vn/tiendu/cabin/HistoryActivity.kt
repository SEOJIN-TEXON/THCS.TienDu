package vn.tiendu.cabin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.util.Date

/** "📜 Lịch sử": saved sessions, search, read back, share, rename, delete, revise. */
class HistoryActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("cabin", MODE_PRIVATE) }
    private val store by lazy { HistoryStore(this) }
    private var translator: GeminiTranslator? = null

    private lateinit var tvTitle: TextView
    private lateinit var etSearch: EditText
    private lateinit var actions: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private var open: HistorySession? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bg = ContextCompat.getColor(this, R.color.background)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(12), dp(12), dp(12), 0)
            fitsSystemWindows = true
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(flatButton("←") { onBackPressedDispatcher.onBackPressed() })
        tvTitle = TextView(this).apply {
            textSize = 19f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(context, R.color.text_main))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        top.addView(tvTitle)
        actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(actions)
        root.addView(top)

        etSearch = EditText(this).apply {
            hint = "🔎 Tìm trong lịch sử (vd: BOM, tờ khai…)"
            setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { open?.let { showDetail(it) } ?: showList() }
            })
        }
        root.addView(etSearch)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(24)) }
        scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            addView(list)
        }
        root.addView(scroll)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (open != null) { open = null; showList() } else finish()
            }
        })
        store.purge(prefs.getInt("histDays", 0))
        showList()
    }

    override fun onDestroy() {
        translator?.shutdown()
        super.onDestroy()
    }

    private val query get() = etSearch.text.toString().trim()

    private fun flatButton(t: String, onClick: () -> Unit) = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
        text = t; textSize = 16f; minWidth = 0; minimumWidth = 0
        setPadding(dp(10), 0, dp(10), 0)
        setTextColor(ContextCompat.getColor(context, R.color.primary))
        setOnClickListener { onClick() }
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(5), 0, dp(5)) }
        background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(16).toFloat() }
    }

    private fun text(t: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    // ---------- list of sessions ----------

    private fun showList() {
        open = null
        tvTitle.text = "📜 Lịch sử"
        actions.removeAllViews()
        actions.addView(flatButton("⚙") { retentionDialog() })
        list.removeAllViews()
        val soft = ContextCompat.getColor(this, R.color.text_soft)
        val sessions = store.list().filter { it.matches(query) }
        if (sessions.isEmpty()) {
            list.addView(text(if (query.isEmpty()) "Chưa có buổi nào.\nMỗi lần bấm 🎤 Bắt đầu → ⏹ Dừng, app tự lưu một buổi."
                else "Không tìm thấy \"$query\"", 15f, soft).apply { setPadding(0, dp(24), 0, 0) })
            return
        }
        for (s in sessions) {
            val c = card()
            c.addView(text(s.displayTitle(), 16f, ContextCompat.getColor(this, R.color.text_main), bold = true))
            val mins = ((s.end - s.id) / 60_000).coerceAtLeast(1)
            val mode = if (s.mode == "audio") "🎧" else "⚡"
            c.addView(text("${HistorySession.DAY_TIME.format(Date(s.id))} · $mins phút · ${s.items.size} câu · $mode " +
                "${flagOf(s.srcTag)}⇄${flagOf(s.tgtTag)}" + (if (s.profile.isNotBlank()) " · ${s.profile}" else ""), 12f, soft))
            val hit = if (query.isEmpty()) s.items.firstOrNull()
                else s.items.firstOrNull { it.source.contains(query, true) || it.translation.contains(query, true) }
            hit?.let { c.addView(text("${it.source}\n→ ${it.translation}", 13f, soft).apply { maxLines = 3; setPadding(0, dp(4), 0, 0) }) }
            c.setOnClickListener { showDetail(s) }
            c.setOnLongClickListener { sessionMenu(s); true }
            list.addView(c)
        }
        scroll.post { scroll.scrollTo(0, 0) }
    }

    private fun retentionDialog() {
        val names = arrayOf("Giữ mãi", "Tự xoá sau 30 ngày", "Tự xoá sau 90 ngày", "Tự xoá sau 1 năm")
        val days = intArrayOf(0, 30, 90, 365)
        val cur = days.indexOf(prefs.getInt("histDays", 0)).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("Lưu lịch sử")
            .setSingleChoiceItems(names, cur) { d, i ->
                prefs.edit().putInt("histDays", days[i]).apply()
                store.purge(days[i]); d.dismiss(); showList()
            }
            .setNeutralButton("Xoá tất cả") { _, _ ->
                AlertDialog.Builder(this).setMessage("Xoá toàn bộ lịch sử? Không khôi phục được.")
                    .setPositiveButton("Xoá") { _, _ -> store.list().forEach { store.delete(it.id) }; showList() }
                    .setNegativeButton("Huỷ", null).show()
            }
            .setNegativeButton("Đóng", null).show()
    }

    private fun sessionMenu(s: HistorySession) {
        val items = arrayOf("✏ Đổi tên", "📤 Chia sẻ file .txt", "📋 Sao chép", "✨ Chuốt lại cả buổi", "🗑 Xoá buổi này")
        AlertDialog.Builder(this).setTitle(s.displayTitle()).setItems(items) { _, i ->
            when (i) {
                0 -> rename(s)
                1 -> share(s)
                2 -> copy(s)
                3 -> refineAll(s)
                4 -> delete(s)
            }
        }.show()
    }

    // ---------- one session ----------

    private fun showDetail(s: HistorySession) {
        open = s
        tvTitle.text = s.displayTitle()
        actions.removeAllViews()
        actions.addView(flatButton("✨") { refineAll(s) })
        actions.addView(flatButton("📤") { share(s) })
        actions.addView(flatButton("⋮") { sessionMenu(s) })
        list.removeAllViews()
        val soft = ContextCompat.getColor(this, R.color.text_soft)
        list.addView(text("${HistorySession.DAY_TIME.format(Date(s.id))} – ${HistorySession.TIME.format(Date(s.end))}" +
            (if (s.profile.isNotBlank()) " · ${s.profile}" else "") + " · chạm để sao chép, giữ để sửa", 12f, soft))
        var firstHit: View? = null
        for (it in s.items) {
            val color = speakerColorOf(it.speaker)
            val c = card()
            val match = query.isNotEmpty() && (it.source.contains(query, true) || it.translation.contains(query, true))
            c.background = GradientDrawable().apply {
                setColor(if (match) 0xFFFFF7D6.toInt() else Color.WHITE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), (color and 0x00FFFFFF) or 0x55000000)
            }
            c.addView(text("● ${speakerNameOf(it.speaker)}   ${flagOf(it.srcTag)} → ${flagOf(it.tgtTag)}   " +
                HistorySession.TIME.format(Date(it.time)) + if (it.refined) "   ✓" else "", 12f, color, bold = true))
            if (it.source.isNotBlank()) c.addView(text(it.source, 15f, soft).apply { setPadding(0, dp(4), 0, 0) })
            c.addView(text(it.translation, 19f, color).apply { setPadding(0, dp(4), 0, 0); setLineSpacing(0f, 1.1f) })
            val item = it
            c.setOnClickListener {
                clipboard().setPrimaryClip(ClipData.newPlainText("cabin", item.source + "\n→ " + item.translation))
                toast("Đã sao chép câu")
            }
            c.setOnLongClickListener { editItem(s, item); true }
            list.addView(c)
            if (match && firstHit == null) firstHit = c
        }
        val target = firstHit
        scroll.post { scroll.scrollTo(0, target?.top ?: 0) }
    }

    private fun editItem(s: HistorySession, item: HistoryItem) {
        val src = EditText(this).apply { setText(item.source) }
        val tr = EditText(this).apply { setText(item.translation) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(text("Câu gốc ${flagOf(item.srcTag)}", 13f, Color.GRAY)); addView(src)
            addView(text("Bản dịch ${flagOf(item.tgtTag)}", 13f, Color.GRAY)); addView(tr)
        }
        AlertDialog.Builder(this).setTitle("✎ Sửa câu").setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                item.source = src.text.toString().trim(); item.translation = tr.text.toString().trim()
                store.save(s); showDetail(s)
            }
            .setNeutralButton("Xoá câu") { _, _ ->
                s.items = s.items - item
                if (s.items.isEmpty()) { store.delete(s.id); showList() } else { store.save(s); showDetail(s) }
            }
            .setNegativeButton("Huỷ", null).show()
    }

    // ---------- actions ----------

    private fun clipboard() = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_SHORT).show()

    private fun rename(s: HistorySession) {
        val et = EditText(this).apply { setText(s.title); hint = "vd: Họp đối tác Hàn – kiểm hoá lô 12" }
        AlertDialog.Builder(this).setTitle("Đặt tên buổi")
            .setView(LinearLayout(this).apply { setPadding(dp(16), dp(8), dp(16), 0); addView(et, LinearLayout.LayoutParams(-1, -2)) })
            .setPositiveButton("Lưu") { _, _ ->
                s.title = et.text.toString().trim(); store.save(s)
                if (open != null) showDetail(s) else showList()
            }
            .setNegativeButton("Huỷ", null).show()
    }

    private fun copy(s: HistorySession) {
        clipboard().setPrimaryClip(ClipData.newPlainText("cabin", s.toText()))
        toast("Đã sao chép cả buổi")
    }

    private fun share(s: HistorySession) {
        val dir = File(cacheDir, "share").apply { mkdirs() }
        val safe = s.displayTitle().replace(Regex("[^\\p{L}\\p{N} _-]"), "_").take(60)
        val f = File(dir, "$safe.txt").apply { writeText(s.toText()) }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, s.displayTitle())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Chia sẻ buổi dịch"))
    }

    private fun delete(s: HistorySession) {
        AlertDialog.Builder(this).setMessage("Xoá buổi \"${s.displayTitle()}\"?")
            .setPositiveButton("Xoá") { _, _ -> store.delete(s.id); showList() }
            .setNegativeButton("Huỷ", null).show()
    }

    /** Re-translates the whole session with the full conversation in view. */
    private fun refineAll(s: HistorySession) {
        if (s.items.isEmpty()) return
        val keys = savedKeys(prefs)
        if (keys.isEmpty()) { toast("Nhập Gemini API key trong ⚙ ở màn hình chính"); return }
        val tr = translator ?: GeminiTranslator(keys, prefs.getBoolean("lite", true), { }, test = false)
            .also { translator = it }
        val profile = ProfileStore(prefs).load().firstOrNull { it.name == s.profile }
        val progress = TextView(this).apply { setPadding(dp(24), dp(16), dp(24), 0); text = "Đang chuốt lại 0/${s.items.size} câu…" }
        val dlg = AlertDialog.Builder(this).setTitle("✨ Chuốt lại cả buổi").setView(progress)
            .setCancelable(false).show()
        tr.refineSession(s.items, profile,
            onProgress = { done, total -> runOnUiThread { progress.text = "Đang chuốt lại $done/$total câu…" } },
            onResult = { out -> runOnUiThread {
                var changed = 0
                out.forEachIndexed { i, t ->
                    if (t != null) { val it = s.items[i]; if (it.translation != t) changed++; it.translation = t; it.refined = true }
                }
                store.save(s)
                dlg.dismiss()
                toast("Xong: sửa $changed/${s.items.size} câu")
                if (!isFinishing) showDetail(s)
            } },
            onError = { msg -> runOnUiThread { toast("Lỗi: $msg") } },
        )
    }
}
