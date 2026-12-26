package st.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.github.kwhat.jnativehook.GlobalScreen
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent
import com.github.kwhat.jnativehook.keyboard.NativeKeyListener
import kotlinx.serialization.Serializable
import org.jetbrains.skia.Image
import org.opencv.core.Rect
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import st.core.GameData
import st.core.MiniVision
import st.core.MinimapIcons
import st.core.Position
import st.core.SavedState
import st.core.SewerMatcher
import st.core.Sewers
import st.core.TrackerCore
import st.core.WorldMap
import java.awt.Window
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.thread

/** PC판 전용 설정 (창 위치, 미니맵 영역) */
@Serializable
data class DesktopPrefs(
    var minimap: List<Int>? = null,      // x, y, w, h (화면 픽셀)
    var listRight: Boolean = true,       // 버튼·층·설정 목록을 오른쪽에 모으기 (false 면 왼쪽)
    var goodSide: Int? = null,           // 위치 인식이 잘 되던 미니맵 크기
    var win: List<Int>? = null,          // 창 x, y (dp)
    var sizeIdx: Int = 1,
    var opacity: Float = 0.95f,
    var bigmapOverlay: Boolean = true,
)

/** 큰 지도 위에 그릴 점 하나 (모니터 기준 픽셀) */
data class Dot(val id: Long, val x: Float, val y: Float, val color: Long, val shape: st.core.Shape, val glyph: String, val dark: Boolean)

object AppState {
    val dir = File(System.getProperty("user.home"), "SilverTracker")
    private val tilesDir = File(dir, "tiles")
    private val prefsFile = File(dir, "desktop.json")
    private val stateFile = File(dir, "state.json")

    var status by mutableStateOf("준비 중")
    var statusOk by mutableStateOf(false)
    var ready by mutableStateOf(false)
    var version by mutableIntStateOf(0)        // 체크가 바뀔 때마다 +1
    var pos by mutableStateOf<Position?>(null)
    var toast by mutableStateOf<Pair<String, Long>?>(null)
    /** 트래커 위에 띄울 위치 사진 */
    var photos by mutableStateOf<List<java.io.File>>(emptyList())
    var photoIdx by mutableStateOf(0)
    var dots by mutableStateOf<List<Dot>>(emptyList())
    var dotsMon by mutableStateOf<PxRect?>(null)
    var bigmapOn by mutableStateOf(false)
    var bigWin by mutableStateOf(false)   // F7: 트래커 창을 화면 가득 (미니맵 자리는 비워 둠)
    var tiles by mutableStateOf<Map<Int, Image>>(emptyMap())
    /** 지하 층 그림 (파일 이름 → 그림) */
    var sewerImages by mutableStateOf<Map<String, Image>>(emptyMap())
    /** 지도에 보여 줄 층: 0 = 지상, 1~ = 지하. 위치 인식이 층을 바꾸면 따라가고, 층 버튼으로 직접 고를 수도 있음 */
    var level by mutableIntStateOf(0)
    private var lastAutoLevel = 0
    @Volatile var core: TrackerCore? = null
    val prefs: DesktopPrefs = runCatching { GameData.json.decodeFromString<DesktopPrefs>(prefsFile.readText()) }.getOrDefault(DesktopPrefs())
    @Volatile var mainWindow: Window? = null
    @Volatile private var failStreak = 0
    @Volatile private var lastFind = 0L
    @Volatile var miniHalf = 84.0   // 미니맵 지도 원 반지름 (미니맵 px)

    fun toast(s: String) { toast = s to System.currentTimeMillis() }

    fun savePrefs() = runCatching { prefsFile.writeText(GameData.json.encodeToString(DesktopPrefs.serializer(), prefs)) }

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)
    @Synchronized fun log(text: String) {
        runCatching {
            val f = File(dir, "log.txt")
            if (f.length() > 1_000_000) f.writeText("")
            f.appendText("${fmt.format(Date())}  $text\n")
        }
    }

    fun start() {
        dir.mkdirs()
        thread(name = "prepare", isDaemon = true) {
            try { prepare(); startHotkeys(); thread(name = "minimap", isDaemon = true) { minimapLoop() } }
            catch (e: Throwable) { status = "준비 실패: ${e.message}"; log("준비 실패: $e") }
        }
    }

    private fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", GameData.UA)
        c.connectTimeout = 20_000; c.readTimeout = 30_000
        try { if (c.responseCode != 200) error("HTTP ${c.responseCode}"); return c.inputStream.use { it.readBytes() } }
        finally { c.disconnect() }
    }

    private fun prepare() {
        nu.pattern.OpenCV.loadLocally()
        tilesDir.mkdirs()
        val need = ArrayList<Pair<String, File>>()
        for (y in 0 until GameData.ROWS) for (x in 0 until GameData.COLS) need += GameData.tileUrl(x, y) to File(tilesDir, "${x}_$y.webp")
        GameData.DATA_FILES.forEach { need += GameData.dataUrl(it) to File(dir, "$it.json") }
        GameData.CHEST_ICONS.forEach { need += GameData.iconUrl(it) to File(dir, "icons/$it.png") }
        val todo = need.filter { !it.second.exists() || it.second.length() == 0L }
        todo.forEachIndexed { i, (u, f) -> status = "지도 받는 중 ${i + 1}/${todo.size}"; f.parentFile.mkdirs(); f.writeBytes(fetch(u)) }
        // 지도 타일 (화면 표시용)
        val tm = HashMap<Int, Image>()
        for (y in 0 until GameData.ROWS) for (x in 0 until GameData.COLS)
            runCatching { tm[y * 100 + x] = Image.makeFromEncoded(File(tilesDir, "${x}_$y.webp").readBytes()) }
        tiles = tm
        // 위치 인식용 특징점
        val featFile = File(dir, "features.bin")
        val world = WorldMap.load(featFile) ?: run {
            status = "위치 인식 준비 중 (처음 한 번만)"
            val T = GameData.TILE
            val gray = org.opencv.core.Mat.zeros(GameData.ROWS * T, GameData.COLS * T, org.opencv.core.CvType.CV_8U)
            for (y in 0 until GameData.ROWS) for (x in 0 until GameData.COLS) {
                val t = Imgcodecs.imread(File(tilesDir, "${x}_$y.webp").path, Imgcodecs.IMREAD_GRAYSCALE)
                if (t.empty()) continue
                t.submat(0, minOf(T, t.rows()), 0, minOf(T, t.cols())).copyTo(gray.submat(Rect(x * T, y * T, minOf(T, t.cols()), minOf(T, t.rows()))))
            }
            WorldMap.build(gray) { d, n -> status = "위치 인식 준비 중 $d/$n" }.also { it.save(featFile) }
        }
        status = "위치 인식 준비 마무리 중"
        world.warmUp()
        val icons = MinimapIcons()
        GameData.CHEST_ICONS.forEach { n ->
            val m = Imgcodecs.imread(File(dir, "icons/$n.png").path)
            if (!m.empty()) icons.addBuiltin("chest", m)
        }
        javaClass.getResourceAsStream("/lost_package_minimap.png")?.use { s ->
            val m = Imgcodecs.imdecode(org.opencv.core.MatOfByte(*s.readBytes()), Imgcodecs.IMREAD_COLOR)
            if (!m.empty()) icons.addRaw("lost-package", m, 182.0)
        }
        val files = GameData.DATA_FILES.associateWith { File(dir, "$it.json").readText() } +
            listOfNotNull(javaClass.getResourceAsStream("/sewer.json")?.use { GameData.SEWER_FILE to it.readBytes().decodeToString() })
        val markers = GameData.parseMarkers(files)
        val saved = runCatching { GameData.json.decodeFromString<SavedState>(stateFile.readText()) }.getOrDefault(SavedState())
        val c = TrackerCore(markers, world, icons, saved, ::saveState, ::log)
        c.onMark = { _, _, _ -> version++; if (bigmapOn) refreshDots() }
        c.onToast = { toast(it) }
        core = c
        sewerImages = Sewers.AREAS.flatMap { a -> (1..a.floors).map { a.img(it) } }.mapNotNull { n ->
            javaClass.getResourceAsStream("/$n")?.use { s -> runCatching { n to Image.makeFromEncoded(s.readBytes()) }.getOrNull() }
        }.toMap()
        // 지하 위치 인식 준비 (층 그림을 미니맵과 맞춰 보는 방식)
        Thread {
            runCatching {
                val fl = Sewers.AREAS.flatMap { a ->
                    (1..a.floors).mapNotNull { f ->
                        val bytes = javaClass.getResourceAsStream("/${a.img(f)}")?.use { it.readBytes() } ?: return@mapNotNull null
                        val img = Imgcodecs.imdecode(org.opencv.core.MatOfByte(*bytes), Imgcodecs.IMREAD_UNCHANGED)
                        SewerMatcher.prepare(a, f, img)
                    }
                }
                c.sewer = SewerMatcher(fl)
                dir.listFiles { f -> f.name.startsWith("sewer-") && f.name.endsWith(".bin") }?.forEach { it.delete() }
                log("지하 위치 인식 준비 끝 (${fl.size}층)")
            }.onFailure { log("지하 준비 실패: $it") }
        }.apply { isDaemon = true }.start()
        ready = true
        version++
        status = "미니맵 찾는 중"
    }

    @Synchronized private fun saveState(s: SavedState) {
        val tmp = File(dir, "state.json.tmp")
        tmp.writeText(GameData.json.encodeToString(SavedState.serializer(), s))
        if (!tmp.renameTo(stateFile)) { stateFile.delete(); tmp.renameTo(stateFile) }
    }

    // ---------- 미니맵 → 위치, 먹은 것 판단 ----------
    private fun minimapLoop() {
        while (true) {
            val t0 = System.currentTimeMillis()
            try { minimapTick() } catch (e: Throwable) { log("오류: $e") }
            Thread.sleep(maxOf(30L, 250L - (System.currentTimeMillis() - t0)))
        }
    }

    private fun minimapTick() {
        val c = core ?: return
        if (bigmapOn) return   // 큰 지도가 열려 있으면 미니맵이 가려짐
        var r = prefs.minimap?.let { PxRect(it[0], it[1], it[2], it[3]) }
        val now = System.currentTimeMillis()
        if (r == null || (failStreak > 24 && now - lastFind > 4000)) {
            lastFind = now
            val mon = Win.gameMonitor()
            val shot = Win.grab(mon) ?: return
            hideSelf(shot, mon)
            val found = MiniVision.findMinimap(shot, c.world)
            if (found == null) {
                if (r == null) { status = "미니맵을 못 찾았어요. 게임 화면(미니맵 보이는 곳)을 띄워 주세요"; statusOk = false }
                return
            }
            // 큰 지도·메뉴의 다른 동그라미를 미니맵으로 착각하지 않게: 전에 잘 되던 미니맵과 크기가 비슷해야 함
            val good = prefs.goodSide ?: (mon.h * 0.18).toInt()
            val ratio = found.width.toDouble() / good
            if (ratio < 0.8 || ratio > 1.25) {
                log("미니맵 후보 무시 (크기 ${found.width}, 기대 ${good})")
                return
            }
            r = PxRect(mon.x + found.x, mon.y + found.y, found.width, found.height)
            prefs.minimap = listOf(r.x, r.y, r.w, r.h); savePrefs()
            failStreak = 0
            log("미니맵 찾음 $r")
        }
        miniHalf = minOf(r.w, r.h) / 2.0 * 0.92
        val mini = Win.grab(r) ?: return
        val p = c.step(mini)
        if (p != null) recordSample(c, p, mini)
        mini.release()
        if (p == null) {
            failStreak++
            if (failStreak > 8) { status = "위치 찾는 중…"; statusOk = false }
        } else {
            failStreak = 0
            pos = p
            if (p.level != lastAutoLevel) {
                lastAutoLevel = p.level; level = p.level
                log("층 바뀜: ${Sewers.levelName(p.level)}${p.area?.let { " (" + Sewers.BY_ID[it]?.name + ")" } ?: ""} 위치=(${p.x.toInt()},${p.y.toInt()}) 점수=${p.loc.inliers}${if (p.levelSure) "" else " 층 불확실"}")
            }
            if (prefs.goodSide != r.w) { prefs.goodSide = r.w; savePrefs() }
            status = if (c.settings.running) "위치 인식 중 (신뢰도 ${p.loc.inliers})" else "위치 인식 중 · 자동 체크 꺼짐"
            statusOk = true
        }
    }

    // ---------- 미니맵 기록 (전투·의뢰 아이콘 모양 모으기용) ----------
    private val sampleDir = File(dir, "samples")
    private val sampleLast = HashMap<Long, Long>()
    private var sampleCount = -1
    private val SAMPLE_KINDS = setOf("fight", "quest", "task")

    /** 전투·의뢰가 미니맵 안에 있으면 그 미니맵 화면을 samples 폴더에 저장. 점 하나당 3초에 한 장, 최대 1500장 */
    private fun recordSample(c: TrackerCore, p: Position, mini: Mat) {
        if (p.loc.inliers < 20 || !p.arrow) return
        if (sampleCount < 0) { sampleDir.mkdirs(); sampleCount = sampleDir.list()?.size ?: 0 }
        if (sampleCount >= 1500) return
        val R = minOf(mini.cols(), mini.rows()) / 2.0 * 0.85
        val worldR = R * p.loc.scale
        val now = System.currentTimeMillis()
        val fnd = c.found
        val hits = ArrayList<String>()
        for (m in c.markers) {
            if (m.k !in SAMPLE_KINDS) continue
            if (kotlin.math.abs(m.x - p.x) > worldR || kotlin.math.abs(m.y - p.y) > worldR) continue
            val uv = p.loc.toMini(m.x, m.y)
            if (kotlin.math.hypot(uv[0] - p.cu, uv[1] - p.cv) > R) continue
            if (now - (sampleLast[m.id] ?: 0L) < 3000) continue
            sampleLast[m.id] = now
            hits.add("${m.k}-${m.s ?: "x"}-${m.id}-${uv[0].toInt()}-${uv[1].toInt()}${if (m.id in fnd) "-done" else ""}")
        }
        if (hits.isEmpty()) return
        val name = SimpleDateFormat("MMdd-HHmmss", Locale.ROOT).format(Date(now)) + "_" + hits.take(4).joinToString("_") + ".png"
        if (Imgcodecs.imwrite(File(sampleDir, name).path, mini)) sampleCount++
    }

    /** 게임 UI 크기를 바꿨거나 미니맵이 어긋나면 다시 찾기 */
    fun refindMinimap() { prefs.minimap = null; savePrefs(); failStreak = 0; toast("미니맵을 다시 찾을게요") }

    // ---------- 큰 지도(M) ----------
    @Volatile private var bmMon: PxRect? = null
    @Volatile private var bmLoc: st.core.Located? = null

    fun bigmapKey() {
        if (!prefs.bigmapOverlay || core == null) return
        if (bigmapOn) { closeBigmap(); return }
        bigmapOn = true
        thread(name = "bigmap", isDaemon = true) { bigmapLoop() }
    }

    fun closeBigmap() { bigmapOn = false }

    /** 캡처에서 트래커 창을 검게 지움. 트래커 지도가 게임 큰 지도·미니맵으로 오인식되지 않게 */
    fun hideSelf(img: Mat, mon: PxRect) {
        val w = mainWindow ?: return
        val r = Win.windowRect(w) ?: return
        Imgproc.rectangle(img, org.opencv.core.Point((r.x - mon.x).toDouble(), (r.y - mon.y).toDouble()),
            org.opencv.core.Point((r.x - mon.x + r.w).toDouble(), (r.y - mon.y + r.h).toDouble()), Scalar(0.0, 0.0, 0.0), -1)
    }

    private fun bigmapLoop() {
        val c = core ?: return
        val mon = Win.gameMonitor()
        bmMon = mon; dotsMon = mon
        log("큰 지도 열림 $mon")
        // 지하에 있으면 큰 지도 왼쪽 아래 층 목록에서 지금 층을 읽음
        if (core?.pos?.level != 0) Thread {   // 지하이거나 아직 위치를 모를 때
            repeat(6) { i ->
                Thread.sleep(400)
                val img = Win.grab(mon) ?: return@repeat
                val (f, s, all) = Sewers.readFloor(img)
                if (i == 0 || f != null) log("  큰 지도 층 읽기: ${f ?: "모름"} (${all.joinToString { "%.2f".format(it) }})")
                if (i == 1) runCatching {   // 층 목록 맞추기용 견본 (한 번 열 때 한 장)
                    File(dir, "samples").mkdirs()
                    Imgcodecs.imwrite(File(dir, "samples/bigmap-${System.currentTimeMillis()}.png").path, img)
                }
                if (f != null) {
                    core?.setUnderFloor(f)
                    if (level != f) { level = f; lastAutoLevel = f }
                    toast("지하 ${f}층으로 맞췄어요")
                    runCatching { Imgcodecs.imwrite(File(dir, "samples/floor-$f-${System.currentTimeMillis()}.png").path,
                        img.submat(Rect(0, (img.rows() * 0.6).toInt(), (img.cols() * 0.25).toInt(), (img.rows() * 0.4).toInt()))) }
                    return@Thread
                }
            }
        }.apply { isDaemon = true }.start()
        var fails = 0; var shown = false; var n = 0
        val t0 = System.currentTimeMillis()
        while (bigmapOn) {
            val img = Win.grab(mon)
            if (img != null) {
                hideSelf(img, mon)
                // 미니맵 자리는 가림 (작은 지도 그림이라 헷갈림)
                prefs.minimap?.let { m ->
                    Imgproc.rectangle(img, org.opencv.core.Point((m[0] - mon.x).toDouble(), (m[1] - mon.y).toDouble()),
                        org.opencv.core.Point((m[0] - mon.x + m[2]).toDouble(), (m[1] - mon.y + m[3]).toDouble()), Scalar(0.0, 0.0, 0.0), -1)
                }
            }
            val loc = img?.let { runCatching { c.world.locateScreen(it) }.getOrNull() }
            img?.release()
            n++
            if (loc != null) {
                if (!shown || n % 20 == 1) log("  큰 지도 인식 성공 신뢰도=${loc.inliers} 축척=${"%.2f".format(loc.scale)}")
                fails = 0; shown = true; bmLoc = loc
                refreshDots()
            } else {
                fails++
                if (fails == 1) log("  큰 지도 인식 실패")
                if ((shown && fails >= 3) || (!shown && System.currentTimeMillis() - t0 > 4000)) break
            }
            Thread.sleep(80)
        }
        log("큰 지도 닫힘 (${n}번)")
        core?.relocateNow()   // 위치를 놓쳤으면 닫자마자 다시 찾음
        bigmapOn = false
        dots = emptyList(); bmLoc = null
        c.pausedUntil = System.currentTimeMillis() + 2000   // 닫힌 직후 미니맵 판단 잠깐 멈춤
    }

    fun refreshDots() {
        val c = core ?: return
        val loc = bmLoc ?: return
        val mon = bmMon ?: return
        val kinds = c.areaKinds()   // 이동 장소는 게임 큰 지도에 이미 나오니 뺌
        val fnd = c.found
        dots = c.markers.filter { it.key in kinds && it.id !in fnd && !it.underground }.mapNotNull { m ->
            val uv = loc.toMini(m.x, m.y)
            if (uv[0] < 0 || uv[1] < 0 || uv[0] >= mon.w || uv[1] >= mon.h) null
            else {
                val kd = GameData.kindOf(m)
                Dot(m.id, uv[0].toFloat(), uv[1].toFloat(), (GameData.colorOf(m) ?: kd?.color ?: 0xFFFFFFFF), kd?.shape ?: st.core.Shape.CIRCLE,
                    GameData.glyphOf(m), m.s != "safe" && kd?.glyphDark == true)
            }
        }
    }

    // ---------- 단축키 ----------
    private fun startHotkeys() {
        Logger.getLogger(GlobalScreen::class.java.`package`.name).apply { level = Level.OFF; useParentHandlers = false }
        try { GlobalScreen.registerNativeHook() } catch (e: Throwable) { toast("단축키 등록 실패: ${e.message}"); return }
        GlobalScreen.addNativeKeyListener(object : NativeKeyListener {
            override fun nativeKeyPressed(e: NativeKeyEvent) {
                val c = core ?: return
                when (e.keyCode) {
                    NativeKeyEvent.VC_F8 -> c.checkNearest()
                    NativeKeyEvent.VC_F7 -> bigWin = !bigWin
                    // F9: 직접 한 체크 되돌리기, Shift+F9: 자동 체크 되돌리기
                    NativeKeyEvent.VC_F9 -> c.undo(auto = e.modifiers and NativeKeyEvent.SHIFT_MASK != 0)
                    NativeKeyEvent.VC_F10 -> setRunning(!c.settings.running)
                    // NumLock·CapsLock 은 무시하고 Shift/Ctrl/Alt/Win 만 확인
                    NativeKeyEvent.VC_M -> if (e.modifiers and (NativeKeyEvent.SHIFT_MASK or NativeKeyEvent.CTRL_MASK or
                            NativeKeyEvent.ALT_MASK or NativeKeyEvent.META_MASK) == 0) bigmapKey()
                    NativeKeyEvent.VC_ESCAPE -> if (bigmapOn) closeBigmap()
                }
            }
        })
    }

    fun setRunning(on: Boolean) {
        val c = core ?: return
        c.settings.running = on; c.save(); version++
        toast(if (on) "자동 체크 켬" else "자동 체크 끔")
    }

    /** 파이썬 PC판의 체크 기록 가져오기 (처음 한 번) */
    fun importPython(f: File): Int {
        val c = core ?: return 0
        val txt = runCatching { f.readText() }.getOrNull() ?: return 0
        val ids = Regex("\"found\"\\s*:\\s*\\[([^]]*)]").find(txt)?.groupValues?.get(1)
            ?.split(",")?.mapNotNull { it.trim().toLongOrNull() } ?: return 0
        return c.markMany(ids.filter { it in c.byId }, "import").size
    }
}
