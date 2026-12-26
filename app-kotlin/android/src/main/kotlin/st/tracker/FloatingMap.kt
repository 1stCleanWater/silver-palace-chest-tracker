package st.tracker

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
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
import st.core.Sewers
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** 게임 위에 떠 있는 작은 지도 창. 위쪽 막대나 지도를 한 손가락으로 끌어서 옮기고, 지도를 두 손가락으로 확대/축소 */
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
        // 처음 위치는 show() 에서 지금 화면(가로/세로) 크기를 보고 정함
        x = prefs.getInt("x", -1)
        y = prefs.getInt("y", dp(8f).toInt())
    }

    /** 지금 화면 크기 (돌린 방향 그대로). 서비스의 displayMetrics 는 세로 기준으로 남을 때가 있어 쓰지 않음 */
    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        val pt = Point()
        val d = root.display ?: wm.defaultDisplay
        d.getRealSize(pt)
        return pt.x to pt.y
    }

    private var lastScreen = 0 to 0
    /** 화면에서 이 창이 차지하는 자리 (왼, 위, 오른, 아래). 캡처한 화면에서 이 창을 빼려고 씀 */
    @Volatile var bounds: IntArray? = null; private set
    private fun updateBounds() {
        val at = IntArray(2); root.getLocationOnScreen(at)
        bounds = if (root.width > 0) intArrayOf(at[0], at[1], at[0] + root.width, at[1] + root.height) else null
    }

    /** 창이 화면 밖으로 나가지 않게. 화면이 돌아가 크기가 바뀌어도 맞춰 줌 */
    private fun clampToScreen(update: Boolean) {
        val (sw, sh) = screenSize()
        lastScreen = sw to sh
        val w = root.width.takeIf { it > 0 } ?: (dp(sizes[sizeIdx]) + dp(8f)).toInt()
        val h = root.height.takeIf { it > 0 } ?: (dp(sizes[sizeIdx]) + dp(48f)).toInt()
        val nx = params.x.coerceIn(0, (sw - w).coerceAtLeast(0))
        val ny = params.y.coerceIn(0, (sh - h).coerceAtLeast(0))
        if (nx != params.x || ny != params.y) {
            params.x = nx; params.y = ny
            if (update) runCatching { wm.updateViewLayout(root, params) }
        }
    }

    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { setColor(Color.argb(225, 22, 24, 30)); cornerRadius = dp(10f) }
        setPadding(dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt())
    }
    private val count = TextView(ctx).apply { setTextColor(Color.rgb(232, 181, 74)); setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f); maxLines = 1; setPadding(dp(4f).toInt(), 0, dp(6f).toInt(), 0) }
    private val statusDot = TextView(ctx).apply { text = "●"; textSize = 11f; setTextColor(Color.GRAY) }
    private val statusText = TextView(ctx).apply { setTextColor(Color.LTGRAY); textSize = 10f; setPadding(dp(4f).toInt(), 0, 0, dp(2f).toInt()); maxLines = 2 }
    private val runBtn = btn("■") { toggleRunning() }
    private val map = MapView(ctx)
    private val mapBox = FrameLayout(ctx)

    /** 손가락 따라 창 옮기기 (막대와 지도가 같이 씀) */
    private inner class Mover {
        private var sx = 0f; private var sy = 0f; private var px = 0; private var py = 0
        var moved = false; private set
        fun down(e: MotionEvent) { sx = e.rawX; sy = e.rawY; px = params.x; py = params.y; moved = false }
        fun move(e: MotionEvent) {
            if (!moved && hypot(e.rawX - sx, e.rawY - sy) > dp(6f)) moved = true
            if (moved) {
                params.x = (px + e.rawX - sx).toInt(); params.y = (py + e.rawY - sy).toInt()
                clampToScreen(false)
                wm.updateViewLayout(root, params)
                root.post { updateBounds() }
            }
        }
        /** 옮겼으면 true (위치 저장) */
        fun up(): Boolean {
            if (moved) prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
            return moved.also { moved = false }
        }
    }
    private val mover = Mover()

    private fun btn(t: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = t; setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f); setTextColor(Color.WHITE); gravity = Gravity.CENTER
        val p = dp(6f).toInt(); setPadding(p, dp(2f).toInt(), p, dp(2f).toInt())
        background = GradientDrawable().apply { setColor(Color.argb(255, 48, 52, 64)); cornerRadius = dp(6f) }
        setOnClickListener { onClick() }
    }

    /** 층 버튼: 지상 → B1 → … → 지상 */
    private val levelBtn: TextView = btn(Repo.levelLabel()) { Repo.nextLevel(); refreshLevel(); map.invalidate() }
    private fun refreshLevel() { levelBtn.text = Repo.levelLabel() }

    // 버튼 두 줄: 크기(⤢)·접기(–)는 첫 줄에 따로 둬서 창이 가장 작아도 잘리지 않음
    private val sizeBtn = btn("⤢") { sizeIdx = (sizeIdx + 1) % sizes.size; prefs.edit().putInt("size", sizeIdx).apply(); applySize() }
    private val foldBtn = btn("–") { setCollapsed(true) }
    private val toolBtns = listOf(
        btn("✓") { val m = Repo.core?.checkNearest(); if (m != null) map.flash(m) },
        btn("↶") { Repo.core?.undo() },
        btn("↶A") { Repo.core?.undo(auto = true) },
        levelBtn, runBtn,
    )
    private val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val tools = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(3f).toInt(), 0, dp(2f).toInt()) }

    /** 버튼을 오른쪽이나 왼쪽에 모아 다시 놓기 (앱 설정에서 고름) */
    fun layoutBars() {
        val right = Repo.buttonsRight(ctx)
        val gap = { box: LinearLayout, v: View -> box.addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(3f).toInt() }) }
        bar.removeAllViews(); tools.removeAllViews()
        if (!right) { gap(bar, sizeBtn); gap(bar, foldBtn) }
        bar.addView(statusDot); bar.addView(count)
        if (right) {
            bar.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
            gap(bar, sizeBtn); gap(bar, foldBtn)
        }
        tools.gravity = (if (right) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
        toolBtns.forEach { gap(tools, it) }
    }

    init {
        layoutBars()
        // 위쪽 막대를 끌어서 창 옮기기, 접힌 상태에서는 눌러서 펼치기.
        // 누르는 순간(ACTION_DOWN)에 true 를 돌려줘야 끄는 동작(MOVE)이 계속 들어옴 (false 면 창이 안 움직였음)
        val drag = View.OnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> mover.down(e)
                MotionEvent.ACTION_MOVE -> mover.move(e)
                MotionEvent.ACTION_UP -> { if (!mover.up() && collapsed) setCollapsed(false) }
                MotionEvent.ACTION_CANCEL -> mover.up()
            }
            true
        }
        bar.setOnTouchListener(drag); count.setOnTouchListener(drag); statusDot.setOnTouchListener(drag)
        root.addView(bar)
        root.addView(tools)
        root.addView(statusText)
        mapBox.addView(map, FrameLayout.LayoutParams(-1, -1))
        root.addView(mapBox)
        applySize()
        refreshCount()
        // 화면 끝에서 창이 커지면 버튼이 화면 밖으로 나가므로 화면 안으로 당김
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) root.post { clampToScreen(true); updateBounds() }
        }
    }

    private fun applySize() {
        val s = dp(sizes[sizeIdx]).toInt()
        mapBox.layoutParams = LinearLayout.LayoutParams(s, s)
        val px = dp(if (sizeIdx == 0) 3f else 6f).toInt(); val py = dp(2f).toInt()
        toolBtns.forEach { it.setPadding(px, py, px, py) }
        root.requestLayout()
    }

    private fun setCollapsed(c: Boolean) {
        collapsed = c
        val vis = if (c) View.GONE else View.VISIBLE
        mapBox.visibility = vis; statusText.visibility = vis
        tools.visibility = vis; sizeBtn.visibility = vis; foldBtn.visibility = vis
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
        updateBounds()
        statusText.text = s
        statusDot.setTextColor(if (s.startsWith("위치 인식")) Color.rgb(90, 210, 120) else Color.rgb(200, 160, 60))
    }

    fun onPosition(p: Position?) {
        updateBounds()
        if (screenSize() != lastScreen) clampToScreen(true)   // 화면이 돌아갔으면 창을 화면 안으로
        val v = Repo.version.value
        if (v != lastVersion) { lastVersion = v; refreshCount() }
        if (p != null) map.me = p
        refreshLevel()
        map.invalidate()
    }

    private fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    fun show() {
        Repo.core?.onToast = { s -> root.post { toast(s) } }
        if (params.x < 0) params.x = screenSize().first - dp(sizes[sizeIdx] + 16f).toInt()   // 처음엔 오른쪽 위
        clampToScreen(false)
        wm.addView(root, params)
        root.post { clampToScreen(true) }
    }

    fun hide() { runCatching { wm.removeView(root) } }

    /** 지도 그리기: 내 위치를 가운데에, 게임 미니맵과 같은 방향으로 */
    inner class MapView(c: Context) : View(c) {
        private val dimPaint = Paint().apply { color = Color.argb(216, 16, 19, 24) }
        private val sewerPaint = Paint(Paint.FILTER_BITMAP_FLAG)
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

        private var scaling = false

        override fun onTouchEvent(e: MotionEvent): Boolean {
            scaleDet.onTouchEvent(e)
            if (e.pointerCount > 1 || scaleDet.isInProgress) scaling = true
            // 한 손가락으로 끌면 창이 따라 움직임, 두 손가락은 확대/축소
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { scaling = false; mover.down(e) }
                MotionEvent.ACTION_MOVE -> if (!scaling) mover.move(e)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val moved = mover.up()
                    if (moved || scaling) return true   // 옮기거나 확대한 뒤 손을 뗀 건 '누르기'가 아님
                }
            }
            tapDet.onTouchEvent(e); return true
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
            val lv = Repo.level.value
            if (lv > 0) {
                // 지하: 지상 지도는 어둡게 깔고 그 층 하수도 그림을 지상 좌표에 맞춰 그림
                canvas.drawRect(0f, 0f, (GameData.COLS * T).toFloat(), (GameData.ROWS * T).toFloat(), dimPaint)
                for (a in Sewers.AREAS) {
                    if (a.floors < lv) continue
                    val bmp = Repo.sewerBitmaps[a.img(lv)] ?: continue
                    canvas.drawBitmap(bmp, Repo.sewerMatrix(a), sewerPaint)
                }
            }
            canvas.restore()
            // 표시들 (크기는 확대와 상관없이 같게)
            val found = core.found
            val now = System.currentTimeMillis()
            val rad = dp(6.5f)
            for (m in core.markers) {
                if (m.key !in core.settings.showKinds) continue
                if (!Sewers.onLevel(m, lv)) continue
                val isFound = m.id in found
                val flashing = m.id == flashId && now < flashUntil
                if (isFound && core.settings.hideFound && !flashing) continue
                if (kotlin.math.abs(m.x - p.x) > r || kotlin.math.abs(m.y - p.y) > r) continue
                val s = toScreen(p, z, m.x, m.y)
                MarkerDraw.draw(canvas, s[0], s[1], m, if (isFound && !flashing) 90 else 255, rad,
                    resources.displayMetrics.density, flashing)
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
            val hit = core.markers.filter { it.key in core.settings.showKinds && GameData.kindOf(it)?.checkable == true && Sewers.onLevel(it, Repo.level.value) }
                .filter { !(it.id in core.found && core.settings.hideFound) }
                .map { it to toScreen(p, z, it.x, it.y) }
                .minByOrNull { (_, s) -> hypot(s[0] - x, s[1] - y) }
                ?.takeIf { (_, s) -> hypot(s[0] - x, s[1] - y) < dp(16f) } ?: return
            core.toggle(hit.first.id)
            if (hit.first.id in core.found) flash(hit.first)
            toast("${GameData.labelOf(hit.first)} ${if (hit.first.id in core.found) "체크" else "체크 해제"}")
            invalidate()
        }
    }
}
