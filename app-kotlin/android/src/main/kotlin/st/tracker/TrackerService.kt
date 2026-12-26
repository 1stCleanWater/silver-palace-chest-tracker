package st.tracker

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import st.core.MiniVision

/**
 * 화면을 계속 캡처해서 미니맵으로 위치를 찾고, 먹은 상자를 체크한다.
 * 게임 위에 떠 있는 지도(FloatingMap)도 이 서비스가 띄운다.
 */
class TrackerService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private lateinit var worker: HandlerThread
    private lateinit var wh: Handler
    private val main = Handler(Looper.getMainLooper())
    private var overlay: FloatingMap? = null
    private var sw = 0; private var sh = 0; private var dpi = 0
    @Volatile private var mmRect: Rect? = null
    /** 게임 미니맵 지도 원의 반지름 (미니맵 px) */
    @Volatile var miniHalf = 91.0
    private var failStreak = 0
    private var noArrow = 0
    private var blackStreak = 0
    private var lastFind = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        worker = HandlerThread("capture").apply { start() }
        wh = Handler(worker.looper)
        Repo.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startAsForeground()
        val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (projection == null && code == Activity.RESULT_OK && data != null) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            projection = mpm.getMediaProjection(code, data)?.also { p ->
                p.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() { main.post { stopSelf() } }
                }, main)
            }
            startCapture()
        }
        applyFloating()
        return START_NOT_STICKY
    }

    /** 설정에 따라 게임 위 지도를 띄우거나 내림 (작동 중에 바꿔도 바로 적용) */
    fun applyFloating() {
        val want = Repo.floating(this) && android.provider.Settings.canDrawOverlays(this)
        if (want && overlay == null) overlay = FloatingMap(this).also { it.show(); it.onStatus(status) }
        else if (!want && overlay != null) { overlay?.hide(); overlay = null }
    }

    /** 떠 있는 지도의 버튼 위치(왼쪽/오른쪽)를 바로 반영 */
    fun refreshButtons() { overlay?.layoutBars() }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "상자 트래커", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TrackerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle("상자 트래커 작동 중")
            .setContentText("미니맵을 보고 먹은 상자를 체크하고 있어요")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "끄기", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun screenSize() {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            sw = b.width(); sh = b.height()
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            sw = dm.widthPixels; sh = dm.heightPixels
        }
        dpi = resources.displayMetrics.densityDpi
    }

    private fun startCapture() {
        val p = projection ?: return
        screenSize()
        reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        display = p.createVirtualDisplay("st-capture", sw, sh, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, wh)
        wh.post(loop)
    }

    /** 화면이 돌아가면(세로↔가로) 캡처 크기도 바꾼다 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val d = display ?: return
        wh.post {
            val ow = sw; val oh = sh
            screenSize()
            if (ow == sw && oh == sh) return@post
            val old = reader
            reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
            d.resize(sw, sh, dpi)
            d.surface = reader!!.surface
            old?.close()
            mmRect = null   // 미니맵 다시 찾기
        }
    }

    private val loop = object : Runnable {
        override fun run() {
            try { tick() } catch (e: Throwable) { Repo.log("오류: ${e.message}") }
            if (running) wh.postDelayed(this, INTERVAL_MS)
        }
    }

    private fun tick() {
        val core = Repo.core ?: run { setStatus(Repo.status.value); return }
        val img = reader?.acquireLatestImage() ?: return
        img.use { im ->
            val plane = im.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val w = im.width; val h = im.height
            var rect = mmRect
            val now = System.currentTimeMillis()
            if (rect == null || (failStreak > 24 && now - lastFind > 3000)) {
                // 미니맵 자동 찾기 (화면 왼쪽 위만 쓰니까 그 부분만 복사)
                lastFind = now
                val rw = (w * 0.45).toInt(); val rh = (h * 0.6).toInt()
                val bgr = copyRegion(buf, rowStride, 0, 0, rw, rh)
                if (Core.mean(bgr).`val`.take(3).sum() < 6) {
                    if (++blackStreak > 4) setStatus("화면이 검게만 캡처돼요. 게임이 화면 캡처를 막는 것 같아요")
                    return
                }
                blackStreak = 0
                setStatus("미니맵 찾는 중…")
                // 떠 있는 지도도 화면에 같이 찍히므로 지우고 찾음 (우리 지도를 게임 미니맵으로 착각하지 않게)
                val full = padTo(bgr, w, h)
                overlay?.bounds?.let { o -> Imgproc.rectangle(full, org.opencv.core.Point(o[0].toDouble(), o[1].toDouble()),
                    org.opencv.core.Point(o[2].toDouble(), o[3].toDouble()), org.opencv.core.Scalar(0.0, 0.0, 0.0), -1) }
                val found = MiniVision.findMinimapEx(full, core.world)
                full.release(); bgr.release()
                if (found == null) {
                    setStatus("미니맵을 못 찾았어요. 게임 화면(미니맵이 보이는 곳)을 띄워 주세요"); return
                }
                rect = found.rect; core.minimapFound(found.scale)
                mmRect = rect; failStreak = 0; noArrow = 0; miniHalf = rect.width / 2.0 * 0.92
                Repo.log("미니맵 찾음 $rect (화면 ${w}x$h)")
            }
            if (rect.x + rect.width > w || rect.y + rect.height > h) { mmRect = null; return }
            // 떠 있는 지도가 미니맵을 가리면 우리 지도를 보고 판단하게 되므로 멈추고 알려 줌
            val o = overlay?.bounds
            if (o != null && o[0] < rect.x + rect.width * 0.85 && o[2] > rect.x + rect.width * 0.15 &&
                o[1] < rect.y + rect.height * 0.85 && o[3] > rect.y + rect.height * 0.15) {
                setStatus("이 창이 게임 미니맵을 가려요. 옆으로 옮겨 주세요")
                Repo.pos.value = null
                return
            }
            val mini = copyRegion(buf, rowStride, rect.x, rect.y, rect.width, rect.height)
            val p = core.step(mini)
            if (p == null) {
                failStreak++
                if (failStreak > 8) setStatus("위치 찾는 중…")
                main.post { overlay?.onPosition(null) }
                if (failStreak > 8) Repo.pos.value = null
            } else {
                failStreak = 0
                // 위치는 맞는데 가운데에 화살표가 계속 없으면 미니맵 영역이 어긋난 것 → 다시 찾기
                noArrow = if (p.arrow) 0 else noArrow + 1
                if (noArrow > 240) { noArrow = 0; mmRect = null }
                setStatus(if (core.settings.running) "위치 인식 중 (신뢰도 ${p.loc.inliers})" else "위치 인식 중 · 자동 체크 꺼짐")
                Repo.onAutoLevel(p.level)
                main.post { overlay?.onPosition(p) }
                Repo.pos.value = p
            }
            mini.release()
        }
    }

    /** 왼쪽 위 일부만 복사한 화면을 전체 화면 크기 Mat 처럼 다룰 수 있게 (나머지는 검정) */
    private fun padTo(part: Mat, w: Int, h: Int): Mat {
        val full = Mat.zeros(h, w, CvType.CV_8UC3)
        part.copyTo(full.submat(Rect(0, 0, part.cols(), part.rows())))
        return full
    }

    /** 캡처 버퍼(RGBA)에서 사각형 부분만 BGR Mat 으로 */
    private fun copyRegion(buf: java.nio.ByteBuffer, rowStride: Int, x: Int, y: Int, w: Int, h: Int): Mat {
        val row = ByteArray(w * 4)
        val all = ByteArray(w * h * 4)
        for (r in 0 until h) {
            buf.position((y + r) * rowStride + x * 4)
            buf.get(row)
            System.arraycopy(row, 0, all, r * w * 4, w * 4)
        }
        val rgba = Mat(h, w, CvType.CV_8UC4).apply { put(0, 0, all) }
        return Mat().also { Imgproc.cvtColor(rgba, it, Imgproc.COLOR_RGBA2BGR); rgba.release() }
    }

    private fun setStatus(s: String) {
        if (status != s) { status = s; main.post { overlay?.onStatus(s) } }
    }

    /** 미니맵 위치를 다시 찾게 (게임 UI 크기를 바꿨을 때 등) */
    fun refindMinimap() { mmRect = null }

    override fun onDestroy() {
        running = false
        Repo.pos.value = null
        instance = null
        wh.removeCallbacksAndMessages(null)
        overlay?.hide(); overlay = null
        display?.release(); reader?.close(); projection?.stop()
        worker.quitSafely()
        Repo.core?.save()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "st.tracker.STOP"
        private const val CH = "tracker"
        private const val INTERVAL_MS = 250L
        @Volatile var running = false; private set
        @Volatile var status = ""; private set
        @Volatile var instance: TrackerService? = null

        fun start(ctx: Context, code: Int, data: Intent) {
            ctx.startForegroundService(Intent(ctx, TrackerService::class.java)
                .putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        fun stop(ctx: Context) { ctx.startService(Intent(ctx, TrackerService::class.java).setAction(ACTION_STOP)) }
    }

    init { instance = this }
}
