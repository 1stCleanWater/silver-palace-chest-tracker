package st.tracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.flow.MutableStateFlow
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import st.core.GameData
import st.core.MinimapIcons
import st.core.SavedState
import st.core.TrackerCore
import st.core.WorldMap
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** 앱 전체가 같이 쓰는 것: 지도 데이터 받기, 특징점 준비, 트래커 두뇌, 저장 */
object Repo {
    lateinit var dir: File
    val status = MutableStateFlow("준비 중")
    val progress = MutableStateFlow<Float?>(null)
    val ready = MutableStateFlow(false)
    /** 체크 수가 바뀔 때마다 올라가는 번호 (화면 새로 그리기용) */
    val version = MutableStateFlow(0)
    @Volatile var core: TrackerCore? = null
    /** 화면 읽기로 찾은 내 위치 (꺼져 있으면 null) */
    val pos = MutableStateFlow<st.core.Position?>(null)
    /** 지도에 보여 줄 층: 0 = 지상, 1~ = 지하. 위치 인식이 층을 바꾸면 따라가고, 층 버튼으로 직접 고를 수도 있음 */
    val level = MutableStateFlow(0)
    @Volatile private var lastAutoLevel = 0
    fun onAutoLevel(l: Int) { if (l != lastAutoLevel) { lastAutoLevel = l; level.value = l } }
    fun nextLevel() {
        level.value = (level.value + 1) % (st.core.Sewers.TOP + 1)
        // 지하에 있을 때 층을 직접 고르면 그 층으로 고정 (지하 미니맵만으로는 층을 못 가름)
        if (level.value > 0 && (core?.pos?.level ?: 0) > 0) { core?.setUnderFloor(level.value); lastAutoLevel = level.value }
    }
    fun levelLabel(l: Int = level.value) = if (l == 0) "지상" else "B$l"
    /** 지하 층 그림 (파일 이름 → 그림) */
    @Volatile var sewerBitmaps: Map<String, Bitmap> = emptyMap()
    /** 하수도 그림 px → 지상 지도 좌표 */
    fun sewerMatrix(a: st.core.SewerArea) = android.graphics.Matrix().apply {
        val k = a.toCity
        setValues(floatArrayOf(k[0].toFloat(), k[2].toFloat(), k[4].toFloat(), k[1].toFloat(), k[3].toFloat(), k[5].toFloat(), 0f, 0f, 1f))
    }

    /** 앱 설정: 화면 읽기(자동 체크), 게임 위에 지도 띄우기 */
    private fun appPrefs(ctx: Context) = ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
    /** 떠 있는 지도의 버튼을 오른쪽에 모을지 (false 면 왼쪽) */
    fun buttonsRight(ctx: Context) = appPrefs(ctx).getBoolean("buttonsRight", true)
    fun setButtonsRight(ctx: Context, on: Boolean) = appPrefs(ctx).edit().putBoolean("buttonsRight", on).apply()
    fun readScreen(ctx: Context) = appPrefs(ctx).getBoolean("readScreen", true)
    fun setReadScreen(ctx: Context, on: Boolean) = appPrefs(ctx).edit().putBoolean("readScreen", on).apply()
    fun floating(ctx: Context) = appPrefs(ctx).getBoolean("floating", true)
    fun setFloating(ctx: Context, on: Boolean) = appPrefs(ctx).edit().putBoolean("floating", on).apply()
    private var started = false

    val tilesDir get() = File(dir, "tiles")
    val stateFile get() = File(dir, "state.json")

    /** 준비가 실패해서 '다시 시도' 버튼을 보여 줄 때 true */
    val failed = MutableStateFlow(false)

    @Synchronized
    fun init(ctx: Context) {
        if (started) return
        started = true
        failed.value = false
        dir = ctx.filesDir
        val app = ctx.applicationContext
        thread(name = "prepare") {
            try { prepare(app) } catch (e: Throwable) {
                status.value = "준비 실패: ${e.message}. 인터넷 연결을 확인하고 '다시 시도'를 눌러 주세요 (받은 부분은 남아 있어요)"
                log("준비 실패: $e")
                synchronized(this) { started = false }
                failed.value = true
            }
        }
    }

    /** '다시 시도' 버튼: 이미 받은 조각은 건너뛰고 남은 것만 받음 */
    fun retry(ctx: Context) {
        status.value = "다시 시도하는 중"
        init(ctx)
    }

    private fun fetchOnce(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", GameData.UA)
        c.connectTimeout = 20_000; c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    /** 연결이 중간에 끊겨도(Software caused connection abort 등) 몇 번 더 받아 봄 */
    private fun fetch(url: String): ByteArray {
        var last: Throwable? = null
        for (attempt in 0 until 4) {
            if (attempt > 0) Thread.sleep(1500L * attempt)
            try { return fetchOnce(url) } catch (e: java.io.IOException) { last = e } catch (e: IllegalStateException) { last = e }
        }
        throw last ?: IllegalStateException("받기 실패")
    }

    private fun prepare(ctx: Context) {
        check(OpenCVLoader.initLocal()) { "OpenCV 를 불러오지 못했어요" }
        // 1) 지도 타일·표시 데이터·아이콘 받기 (처음 한 번)
        tilesDir.mkdirs()
        val need = ArrayList<Pair<String, File>>()
        for (y in 0 until GameData.ROWS) for (x in 0 until GameData.COLS)
            need += GameData.tileUrl(x, y) to File(tilesDir, "${x}_$y.webp")
        GameData.DATA_FILES.forEach { need += GameData.dataUrl(it) to File(dir, "$it.json") }
        GameData.CHEST_ICONS.forEach { need += GameData.iconUrl(it) to File(dir, "icons/$it.png") }
        val todo = need.filter { !it.second.exists() || it.second.length() == 0L }
        todo.forEachIndexed { i, (url, f) ->
            status.value = "지도 받는 중 ${i + 1}/${todo.size}"
            progress.value = (i + 1f) / todo.size
            f.parentFile?.mkdirs()
            // 다 받은 다음에 이름을 바꿔서, 쓰다 만 파일이 남지 않게
            val tmp = File(f.path + ".part")
            tmp.writeBytes(fetch(url))
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
        // 2) 위치 인식용 특징점 (처음 한 번 1~3분)
        val featFile = File(dir, "features.bin")
        val world = WorldMap.load(featFile) ?: run {
            status.value = "지도 합치는 중"
            val T = GameData.TILE
            val gray = Mat.zeros(GameData.ROWS * T, GameData.COLS * T, CvType.CV_8U)
            for (y in 0 until GameData.ROWS) for (x in 0 until GameData.COLS) {
                val bmp = BitmapFactory.decodeFile(File(tilesDir, "${x}_$y.webp").path) ?: continue
                val rgba = Mat(); Utils.bitmapToMat(bmp, rgba); bmp.recycle()
                val g = Mat(); Imgproc.cvtColor(rgba, g, Imgproc.COLOR_RGBA2GRAY)
                val w = minOf(T, g.cols()); val h = minOf(T, g.rows())
                g.submat(0, h, 0, w).copyTo(gray.submat(Rect(x * T, y * T, w, h)))
                rgba.release(); g.release()
            }
            WorldMap.build(gray) { d, t ->
                status.value = "위치 인식 준비 중 $d/$t (처음 한 번만)"
                progress.value = d.toFloat() / t
            }.also { gray.release(); it.save(featFile) }
        }
        status.value = "위치 인식 준비 마무리 중"
        progress.value = null
        world.warmUp()
        // 3) 아이콘
        val icons = MinimapIcons()
        GameData.CHEST_ICONS.forEach { n -> loadBgr(File(dir, "icons/$n.png"))?.let { icons.addBuiltin("chest", it) } }
        ctx.assets.open("lost_package_minimap.png").use { BitmapFactory.decodeStream(it) }?.let {
            icons.addRaw("lost-package", bitmapToBgr(it), 182.0)
        }
        // 4) 표시 데이터와 저장된 체크 기록
        val files = GameData.DATA_FILES.associateWith { File(dir, "$it.json").readText() } +
            listOfNotNull(runCatching { GameData.SEWER_FILE to ctx.assets.open("sewer.json").use { it.readBytes().decodeToString() } }.getOrNull())
        val markers = GameData.parseMarkers(files)
        val saved = runCatching { GameData.json.decodeFromString<SavedState>(stateFile.readText()) }.getOrDefault(SavedState())
        val core = TrackerCore(markers, world, icons, saved, ::saveState, ::log)
        core.onMark = { _, _, _ -> version.value++ }
        this.core = core
        sewerBitmaps = st.core.Sewers.AREAS.flatMap { a -> (1..a.floors).map { a.img(it) } }.mapNotNull { n ->
            runCatching { n to ctx.assets.open(n).use { BitmapFactory.decodeStream(it) } }.getOrNull()?.takeIf { it.second != null }?.let { it.first to it.second!! }
        }.toMap()
        // 지하 위치 인식 준비 (층마다 특징점, 처음 한 번만 만들고 저장)
        Thread {
            runCatching {
                val fl = st.core.Sewers.AREAS.flatMap { a ->
                    (1..a.floors).mapNotNull { f ->
                        val bmp = sewerBitmaps[a.img(f)] ?: return@mapNotNull null
                        val rgba = Mat(); Utils.bitmapToMat(bmp.copy(Bitmap.Config.ARGB_8888, false), rgba)
                        val bgra = Mat().also { Imgproc.cvtColor(rgba, it, Imgproc.COLOR_RGBA2BGRA) }
                        st.core.SewerMatcher.prepare(a, f, bgra)
                    }
                }
                core.sewer = st.core.SewerMatcher(fl)
                log("지하 위치 인식 준비 끝 (${fl.size}층)")
            }.onFailure { log("지하 준비 실패: $it") }
        }.apply { isDaemon = true }.start()
        ready.value = true
        version.value++
        status.value = "준비 완료"
    }

    private fun loadBgr(f: File): Mat? = BitmapFactory.decodeFile(f.path)?.let { bitmapToBgr(it) }

    fun bitmapToBgr(b: Bitmap): Mat {
        val rgba = Mat()
        Utils.bitmapToMat(b.copy(Bitmap.Config.ARGB_8888, false), rgba)
        return Mat().also { Imgproc.cvtColor(rgba, it, Imgproc.COLOR_RGBA2BGR) }
    }

    @Synchronized
    fun saveState(s: SavedState) {
        val tmp = File(dir, "state.json.tmp")
        tmp.writeText(GameData.json.encodeToString(SavedState.serializer(), s))
        if (!tmp.renameTo(stateFile)) { stateFile.delete(); tmp.renameTo(stateFile) }
    }

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)

    @Synchronized
    fun log(text: String) {
        runCatching {
            val f = File(dir, "log.txt")
            if (f.length() > 512_000) f.writeText("")
            f.appendText("${fmt.format(Date())}  $text\n")
        }
    }
}
