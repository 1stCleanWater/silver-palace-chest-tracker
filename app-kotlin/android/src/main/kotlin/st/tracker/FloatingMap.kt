package st.tracker

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import st.core.GameData
import st.core.Marker
import st.core.Position
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** 게임 위에 떠 있는 작은 지도 창. 위쪽 막대를 끌어서 옮기고, 지도를 두 손가락으로 확대/축소 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class FloatingMap(private val svc: TrackerService) {
    private val ctx: Context = svc
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val prefs = ctx.getSharedPreferences("overlay", Context.MODE_PRIVATE)
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    private val sizes = floatArrayOf(150f, 200f, 260f)
    private var sizeIdx = prefs.getInt("size", 1)
    private var collapsed = false

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = prefs.getInt("x", -1).takeIf { it >= 0 } ?: (ctx.resources.displayMetrics.widthPixels - dp(220f).toInt())
        y = prefs.getInt("y", dp(8f).toInt())
    }

    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { setColor(Color.argb(225, 22, 24, 30)); cornerRadius = dp(10f) }
        setPadding(dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt())
    }
    private val count = TextView(ctx).apply { setTextColor(Color.rgb(232, 181, 74)); textSize = 12f; setPadding(dp(4f).toInt(), 0, dp(6f).toInt(), 0) }
    private val statusDot = TextView(ctx).apply { text = "●"; textSize = 11f; setTextColor(Color.GRAY) }
    private val statusText = TextView(ctx).apply { setTextColor(Color.LTGRAY); textSize = 10f; setPadding(dp(4f).toInt(), 0, 0, dp(2f).toInt()); maxLines = 2 }
    private val runBtn = btn("■") { toggleRunning() }
    private val map = MapView(ctx)
    private val mapBox = FrameLayout(ctx)

    private fun btn(t: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = t; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        val p = dp(6f).toInt(); setPadding(p, dp(2f).toInt(), p, dp(2f).toInt())
        background = GradientDrawable().apply { setColor(Color.argb(255, 48, 52, 64)); cornerRadius = dp(6f) }
        setOnClickListener { onClick() }
    }

    init {
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(statusDot); addView(count)
            val sp = View(ctx); addView(sp, LinearLayout.LayoutParams(0, 1, 1f))
            val gap = { v: View -> addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(3f).toInt() }) }
            gap(btn("✓") { val m = Repo.core?.checkNearest(); if (m != null) map.flash(m) })
            gap(btn("↶") { Repo.core?.undo() })
            gap(runBtn)
            gap(btn("⤢") { sizeIdx = (sizeIdx + 1) % sizes.size; prefs.edit().putInt("size", sizeIdx).apply(); applySize() })
            gap(btn("–") { setCollapsed(true) })
        }
        // 위쪽 막대를 끌어서 창 옮기기, 접힌 상태에서는 눌러서 펼치기
        var sx = 0f; var sy = 0f; var px = 0; var py = 0; var moved = false
        val drag = View.OnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; px = params.x; py = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(e.rawX - sx, e.rawY - sy) > dp(6f)) moved = true
                    if (moved) { params.x = (px + e.rawX - sx).toInt(); params.y = (py + e.rawY - sy).toInt(); wm.updateViewLayout(root, params) }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
                    else if (collapsed) setCollapsed(false)
                }
            }
            false
        }
        bar.setOnTouchListener(drag); count.setOnTouchListener(drag); statusDot.setOnTouchListener(drag)
        root.addView(bar)
        root.addView(statusText)
        mapBox.addView(map, FrameLayout.LayoutParams(-1, -1))
        root.addView(mapBox)
        applySize()
        refreshCount()
    }

    private fun applySize() {
        val s = dp(sizes[sizeIdx]).toInt()
        mapBox.layoutParams = LinearLayout.LayoutParams(s, s)
        root.requestLayout()
    }

    private fun setCollapsed(c: Boolean) {
        collapsed = c
        val vis = if (c) View.GONE else View.VISIBLE
        mapBox.visibility = vis; statusText.visibility = vis
        for (i in 0 until (root.getChildAt(0) as LinearLayout).childCount) {
            val v = (root.getChildAt(0) as LinearLayout).getChildAt(i)
            if (v !== statusDot && v !== count) v.visibility = vis
        }
    }

    private fun toggleRunning() {
        val core = Repo.core ?: return
        core.settings.running = !core.settings.running
        core.save()
        runBtn.text = if (core.settings.running) "■" else "▶"
        toast(if (core.settings.running) "자동 체크 켬" else "자동 체크 끔 (위치 표시는 계속)")
    }

    private var lastVersion = -1
    private fun refreshCount() {
        val core = Repo.core ?: run { count.text = "준비 중"; return }
        count.text = "${core.chestFound}/${core.chestTotal}"
        runBtn.text = if (core.settings.running) "■" else "▶"
    }

    fun onStatus(s: String) {
        statusText.text = s
        statusDot.setTextColor(if (s.startsWith("위치 인식")) Color.rgb(90, 210, 120) else Color.rgb(200, 160, 60))
    }

    fun onPosition(p: Position?) {
        val v = Repo.version.value
        if (v != lastVersion) { lastVersion = v; refreshCount() }
        if (p != null) map.me = p
        map.invalidate()
    }

    private fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    fun show() {
        Repo.core?.onToast = { s -> root.post { toast(s) } }
        wm.addView(root, params)
    }

    fun hide() { runCatching { wm.removeView(root) } }

    /** 지도 그리기: 내 위치를 가운데에, 게임 미니맵과 같은 방향으로 */
    inner class MapView(c: Context) : View(c) {
        var me: Position? = null
        private val tiles = object : LruCache<Int, Bitmap>(24) {}
        private val loading = HashSet<Int>()
        private val io = Executors.newSingleThreadExecutor()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = Color.argb(220, 16, 16, 16) }
        private var flashId = -1L; private var flashUntil = 0L
        private val colors = mapOf(
            "chest" to Color.rgb(232, 181, 74), "lost-package" to Color.rgb(201, 138, 90),
            "collectible" to Color.rgb(182, 126, 232), "document" to Color.rgb(92, 198, 216),
            "teleporter" to Color.rgb(47, 120, 255), "crate" to Color.rgb(143, 148, 158),
        )

        private val scaleDet = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val s = Repo.core?.settings ?: return true
                s.miniMul = (s.miniMul * d.scaleFactor).coerceIn(0.35, 4.0); invalidate(); return true
            }
            override fun onScaleEnd(d: ScaleGestureDetector) { Repo.core?.save() }
        })
        private val tapDet = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { tap(e.x, e.y); return true }
        })

        override fun onTouchEvent(e: MotionEvent): Boolean {
            scaleDet.onTouchEvent(e); tapDet.onTouchEvent(e); return true
        }

        fun flash(m: Marker) { flashId = m.id; flashUntil = System.currentTimeMillis() + 1200; invalidate() }

        /** 화면 1px = 지도 몇 px 인지: 게임 미니맵이 보여 주는 범위가 이 창에 꽉 차게 (두 손가락으로 조절) */
        private fun zoom(p: Position): Float {
            val core = Repo.core ?: return 0.5f
            val worldR = svc.miniHalf * p.loc.scale   // 게임 미니맵 반지름(지도 px)
            return (min(width, height) / 2f / (worldR * 1.1).toFloat()) * core.settings.miniMul.toFloat()
        }

        private fun toScreen(p: Position, z: Float, x: Double, y: Double): FloatArray {
            val a = Math.toRadians(-p.loc.angle)
            val dx = (x - p.x) * z; val dy = (y - p.y) * z
            return floatArrayOf((width / 2f + dx * cos(a) - dy * sin(a)).toFloat(), (height / 2f + dx * sin(a) + dy * cos(a)).toFloat())
        }

        private fun tile(k: Int): Bitmap? {
            tiles.get(k)?.let { return it }
            if (loading.add(k)) io.execute {
                val f = File(Repo.tilesDir, "${k % 100}_${k / 100}.webp")
                BitmapFactory.decodeFile(f.path)?.let { tiles.put(k, it) }
                post { loading.remove(k); invalidate() }
            }
            return null
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.rgb(30, 33, 40))
            val core = Repo.core
            val p = me
            if (core == null || p == null) {
                paint.color = Color.GRAY; paint.textSize = dp(12f); paint.textAlign = Paint.Align.CENTER
                canvas.drawText(if (core == null) "지도 준비 중" else "위치 찾는 중", width / 2f, height / 2f, paint)
                return
            }
            val z = zoom(p)
            // 지도 타일
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.rotate((-p.loc.angle).toFloat())
            canvas.scale(z, z)
            canvas.translate(-p.x.toFloat(), -p.y.toFloat())
            val r = hypot(width.toDouble(), height.toDouble()) / 2 / z
            val T = GameData.TILE
            val x0 = ((p.x - r) / T).toInt().coerceAtLeast(0); val x1 = ((p.x + r) / T).toInt().coerceAtMost(GameData.COLS - 1)
            val y0 = ((p.y - r) / T).toInt().coerceAtLeast(0); val y1 = ((p.y + r) / T).toInt().coerceAtMost(GameData.ROWS - 1)
            for (ty in y0..y1) for (tx in x0..x1) {
                tile(ty * 100 + tx)?.let { canvas.drawBitmap(it, (tx * T).toFloat(), (ty * T).toFloat(), paint) }
            }
            canvas.restore()
            // 표시들 (크기는 확대와 상관없이 같게)
            val found = core.found
            val now = System.currentTimeMillis()
            val rad = dp(4.5f)
            for (m in core.markers) {
                if (m.key !in core.settings.showKinds) continue
                val kd = GameData.kindOf(m)
                val isFound = m.id in found
                val flashing = m.id == flashId && now < flashUntil
                if (isFound && core.settings.hideFound && !flashing) continue
                if (kotlin.math.abs(m.x - p.x) > r || kotlin.math.abs(m.y - p.y) > r) continue
                val s = toScreen(p, z, m.x, m.y)
                paint.color = when {
                    flashing -> Color.rgb(90, 220, 120)
                    m.s == "safe" -> Color.rgb(224, 112, 63)
                    else -> (kd?.color ?: 0xFFFFFFFF).toInt()
                }
                paint.alpha = if (isFound && !flashing) 90 else 255
                if (m.s == "safe" || kd?.square == true) {
                    canvas.drawRect(s[0] - rad, s[1] - rad, s[0] + rad, s[1] + rad, paint)
                    canvas.drawRect(s[0] - rad, s[1] - rad, s[0] + rad, s[1] + rad, stroke)
                } else {
                    canvas.drawCircle(s[0], s[1], rad, paint); canvas.drawCircle(s[0], s[1], rad, stroke)
                }
            }
            paint.alpha = 255
            if (now < flashUntil) postInvalidateDelayed(100)
            // 나
            paint.color = Color.WHITE; canvas.drawCircle(width / 2f, height / 2f, dp(5f), paint)
            paint.color = Color.rgb(47, 140, 255); canvas.drawCircle(width / 2f, height / 2f, dp(3.5f), paint)
        }

        /** 지도에서 누른 곳 근처의 표시 체크/해제 */
        private fun tap(x: Float, y: Float) {
            val core = Repo.core ?: return
            val p = me ?: return
            val z = zoom(p)
            val hit = core.markers.filter { it.key in core.settings.showKinds && GameData.kindOf(it)?.checkable == true }
                .filter { !(it.id in core.found && core.settings.hideFound) }
                .map { it to toScreen(p, z, it.x, it.y) }
                .minByOrNull { (_, s) -> hypot(s[0] - x, s[1] - y) }
                ?.takeIf { (_, s) -> hypot(s[0] - x, s[1] - y) < dp(16f) } ?: return
            core.toggle(hit.first.id)
            if (hit.first.id in core.found) flash(hit.first)
            toast("${GameData.nameOf(hit.first)} ${if (hit.first.id in core.found) "체크" else "체크 해제"}")
            invalidate()
        }
    }
}
