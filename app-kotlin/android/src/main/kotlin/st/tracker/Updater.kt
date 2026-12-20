package st.tracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import st.core.GameData
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * GitHub 릴리스에서 새 버전을 찾아 받고 설치 화면을 연다.
 * 릴리스 태그는 apk-<버전> (예: apk-0.3), 첨부 파일은 .apk 하나.
 */
object Updater {
    const val REPO = "1stCleanWater/silver-palace-chest-tracker"

    data class Update(val name: String, val message: String, val url: String?, val busy: Boolean = false)

    val state = MutableStateFlow<Update?>(null)
    private var checked = false

    fun currentName(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"

    /** "0.10" > "0.9" 처럼 숫자 단위로 비교 */
    private fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    private fun get(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("User-Agent", GameData.UA)
        setRequestProperty("Accept", "application/vnd.github+json")
        connectTimeout = 15_000; readTimeout = 30_000
    }

    fun check(ctx: Context) {
        if (checked) return
        checked = true
        val cur = currentName(ctx)
        thread(name = "update-check", isDaemon = true) {
            runCatching {
                val c = get("https://api.github.com/repos/$REPO/releases?per_page=10")
                val text = try { c.inputStream.use { it.readBytes().decodeToString() } } finally { c.disconnect() }
                val list = GameData.json.parseToJsonElement(text) as JsonArray
                // 목록 순서는 믿지 않고, 버전 번호가 가장 높은 앱 릴리스를 고름
                var best: Pair<String, String?>? = null
                for (r in list) {
                    val o = r.jsonObject
                    val tag = o["tag_name"]?.jsonPrimitive?.content ?: continue
                    if (!tag.startsWith("apk-")) continue
                    val ver = tag.removePrefix("apk-")
                    if (best != null && !newer(ver, best.first)) continue
                    val apk = o["assets"]?.jsonArray?.map { it.jsonObject }
                        ?.firstOrNull { it["name"]?.jsonPrimitive?.content?.endsWith(".apk") == true }
                        ?.get("browser_download_url")?.jsonPrimitive?.content
                    best = ver to apk
                }
                val b = best ?: return@runCatching
                if (newer(b.first, cur))
                    state.value = Update(b.first, "지금 버전은 $cur 이에요. 업데이트를 누르면 받아서 설치 화면을 열어요. 체크 기록은 그대로 남아요.", b.second)
            }
        }
    }

    fun install(act: Activity, u: Update) {
        val url = u.url ?: return
        if (!act.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(act, "이 앱이 업데이트를 설치할 수 있게 허용해 주세요. 허용하고 돌아와서 다시 누르세요", Toast.LENGTH_LONG).show()
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")))
            return
        }
        state.value = u.copy(busy = true)
        thread(name = "update-download", isDaemon = true) {
            val dir = File(act.cacheDir, "update").apply { mkdirs() }
            val f = File(dir, "silver-tracker.apk")
            val ok = runCatching {
                val c = get(url).apply { instanceFollowRedirects = true; setRequestProperty("Accept", "application/octet-stream") }
                try {
                    if (c.responseCode != 200) error("HTTP ${c.responseCode}")
                    c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                } finally { c.disconnect() }
            }.isSuccess
            act.runOnUiThread {
                state.value = u.copy(busy = false)
                if (!ok) { Toast.makeText(act, "받지 못했어요. 인터넷 연결을 확인하고 다시 눌러 주세요", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                val uri = FileProvider.getUriForFile(act, "st.tracker.files", f)
                act.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
