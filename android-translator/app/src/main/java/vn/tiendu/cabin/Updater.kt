package vn.tiendu.cabin

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the repository's latest GitHub Release and installs a newer APK.
 * Releases are tagged "v<versionCode>" by the build workflow.
 */
class Updater(private val activity: Activity, private val onStatus: (String) -> Unit) {

    private data class Release(val code: Int, val name: String, val notes: String, val apkUrl: String)

    /** [manual]: also report "up to date" and errors, not only new versions. */
    fun check(manual: Boolean) = Thread {
        val r = try { latest() } catch (e: Exception) {
            if (manual) ui { onStatus("Không kiểm tra được cập nhật: ${e.message}") }
            return@Thread
        }
        ui {
            when {
                r == null -> if (manual) onStatus("Chưa có bản phát hành nào trên GitHub")
                r.code > BuildConfig.VERSION_CODE -> offer(r)
                manual -> onStatus("✓ Đang dùng bản mới nhất (${BuildConfig.VERSION_NAME})")
            }
        }
    }.start()

    private fun latest(): Release? {
        val conn = (URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            if (conn.responseCode == 404) return null
            if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}")
            val o = JSONObject(conn.inputStream.bufferedReader().readText())
            val assets = o.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
            return Release(
                code = o.getString("tag_name").removePrefix("v").toIntOrNull() ?: return null,
                name = o.optString("name"),
                notes = o.optString("body").take(1200),
                apkUrl = apk.getString("browser_download_url"),
            )
        } finally { conn.disconnect() }
    }

    private fun offer(r: Release) {
        AlertDialog.Builder(activity)
            .setTitle("🎉 Có bản mới: ${r.name}")
            .setMessage("Bạn đang dùng ${BuildConfig.VERSION_NAME}.\n\n${r.notes}")
            .setPositiveButton("Cập nhật") { _, _ -> download(r) }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun download(r: Release) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            onStatus("Hãy cho phép \"Cài ứng dụng không rõ nguồn gốc\" cho app này, rồi bấm Cập nhật lại")
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")))
            return
        }
        onStatus("Đang tải bản ${r.name}…")
        Thread {
            try {
                val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val file = File(dir, "update.apk")
                var url = URL(r.apkUrl)
                var conn: HttpURLConnection
                var hops = 0
                while (true) { // follow GitHub's redirect to its download host
                    conn = (url.openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 60_000
                    }
                    if (conn.responseCode in 301..308 && hops++ < 5) {
                        url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue
                    }
                    break
                }
                if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024); var done = 0L; var lastPct = -1
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != lastPct && pct % 10 == 0) { lastPct = pct; ui { onStatus("Đang tải bản mới… $pct%") } }
                        }
                    }
                }
                conn.disconnect()
                ui { install(file) }
            } catch (e: Exception) {
                ui { onStatus("Tải bản mới thất bại: ${e.message}") }
            }
        }.start()
    }

    private fun install(file: File) {
        onStatus("Đang mở trình cài đặt…")
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    private fun ui(block: () -> Unit) = activity.runOnUiThread(block)
}
