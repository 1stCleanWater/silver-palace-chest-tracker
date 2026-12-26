package st.desktop

import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.drawscope.withTransform
import st.core.Sewers
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import st.core.GameData
import st.core.Marker
import st.core.Shape
import st.core.idsInRect
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class MapViewState {
    var z by mutableFloatStateOf(0.15f)        // 화면 px / 지도 px (보통 보기)
    var cx by mutableFloatStateOf(3660f)        // 보통 보기에서 화면 가운데의 지도 좌표
    var cy by mutableFloatStateOf(1950f)
    var follow by mutableStateOf(true)
    var mini by mutableStateOf(false)
    var miniMul by mutableFloatStateOf(1f)
    var sel by mutableStateOf<Pair<Offset, Offset>?>(null)
    var flashId by mutableStateOf(-1L)
    var hover by mutableStateOf<Offset?>(null)   // 마우스 위치 (점 이름 보여 주기)
    var frozen by mutableStateOf<st.core.Position?>(null) // 마우스가 지도 위에 있는 동안 화면 기준 위치 고정 (점이 움직여 클릭이 빗나가지 않게)
}

/** 점 그리기: 그룹마다 모양, 안에 종류 글자 한 자 */
class MarkerPainter(private val tm: TextMeasurer) {
    private val cache = HashMap<String, TextLayoutResult>()
    fun glyph(g: String, dark: Boolean, px: Float): TextLayoutResult = cache.getOrPut("$g|$dark|${px.toInt()}") {
        tm.measure(g, TextStyle(color = if (dark) Color(0xFF111111) else Color.White, fontSize = (px * 0.75f).sp,
            fontWeight = FontWeight.Bold, lineHeight = (px * 0.75f).sp))
    }
    private val labels = HashMap<String, TextLayoutResult>()
    fun label(s: String): TextLayoutResult = labels.getOrPut(s) {
        tm.measure(s, TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold))
    }
}

fun DrawScope.drawKind(p: MarkerPainter, o: Offset, col: Color, shape: Shape, r: Float, glyph: String, dark: Boolean) {
    val edge = Color(0xEE101010)
    when (shape) {
        Shape.CIRCLE -> { drawCircle(col, r, o); drawCircle(edge, r, o, style = Stroke(1.5f)) }
        Shape.SQUARE -> {
            drawRect(col, Offset(o.x - r, o.y - r), Size(2 * r, 2 * r))
            drawRect(edge, Offset(o.x - r, o.y - r), Size(2 * r, 2 * r), style = Stroke(1.5f))
        }
        Shape.ROUND -> {
            val cr = CornerRadius(r * 0.45f)
            drawRoundRect(col, Offset(o.x - r, o.y - r), Size(2 * r, 2 * r), cr)
            drawRoundRect(edge, Offset(o.x - r, o.y - r), Size(2 * r, 2 * r), cr, style = Stroke(1.5f))
        }
        Shape.DIAMOND, Shape.TRIANGLE -> {
            val k = if (shape == Shape.DIAMOND) 1.3f else 1.35f
            val path = Path().apply {
                if (shape == Shape.DIAMOND) {
                    moveTo(o.x, o.y - r * k); lineTo(o.x + r * k, o.y); lineTo(o.x, o.y + r * k); lineTo(o.x - r * k, o.y)
                } else {
                    moveTo(o.x, o.y - r * k); lineTo(o.x + r * k, o.y + r * 0.85f); lineTo(o.x - r * k, o.y + r * 0.85f)
                }
                close()
            }
            drawPath(path, col); drawPath(path, edge, style = Stroke(1.5f))
        }
    }
    if (glyph.isNotEmpty() && r >= 6f) {
        val t = p.glyph(glyph, dark, r * 1.5f)
        val dy = if (shape == Shape.TRIANGLE) r * 0.2f else 0f
        drawText(t, alpha = col.alpha, topLeft = Offset(o.x - t.size.width / 2f, o.y + dy - t.size.height / 2f))
    }
}

/** 마우스 아래 점 이름 */
fun DrawScope.drawLabel(p: MarkerPainter, o: Offset, s: String) {
    val t = p.label(s)
    val w = t.size.width + 10f; val h = t.size.height + 4f
    var x = o.x + 10f; var y = o.y - h - 6f
    if (x + w > size.width) x = o.x - 10f - w
    if (y < 0) y = o.y + 10f
    drawRoundRect(Color(0xEE16181E), Offset(x, y), Size(w, h), CornerRadius(4f))
    drawText(t, topLeft = Offset(x + 5f, y + 2f))
}


/** 화면 ↔ 지도 좌표 변환 (미니맵 보기는 회전까지) */
private class Tf(val cx: Double, val cy: Double, val z: Double, val angleDeg: Double, val w: Float, val h: Float) {
    private val a = Math.toRadians(-angleDeg)
    fun toScreen(x: Double, y: Double): Offset {
        val dx = (x - cx) * z; val dy = (y - cy) * z
        return Offset((w / 2 + dx * cos(a) - dy * sin(a)).toFloat(), (h / 2 + dx * sin(a) + dy * cos(a)).toFloat())
    }
    fun toWorld(o: Offset): Pair<Double, Double> {
        val vx = (o.x - w / 2) / z; val vy = (o.y - h / 2) / z
        return (cx + vx * cos(-a) - vy * sin(-a)) to (cy + vx * sin(-a) + vy * cos(-a))
    }
}

@Composable
fun MapView(st: MapViewState) {
    val v = AppState.version
    val pos = AppState.pos
    val tiles = remember(AppState.tiles) { AppState.tiles.mapValues { it.value.toComposeImageBitmap() } }
    val sewerImgs = remember(AppState.sewerImages) { AppState.sewerImages.mapValues { it.value.toComposeImageBitmap() } }
    val painter = MarkerPainter(rememberTextMeasurer(cacheSize = 64))
    LaunchedEffect(st.flashId) { if (st.flashId >= 0) { kotlinx.coroutines.delay(1200); st.flashId = -1 } }

    fun tf(size: Size): Tf {
        val p = st.frozen ?: AppState.pos   // 클릭·휠 처리(pointerInput)는 처음 값만 잡고 있으니 매번 새로 읽음
        return if (st.mini && p != null) {
            val worldR = AppState.miniHalf * p.loc.scale
            val z = min(size.width, size.height) / 2 / (worldR * 1.1) * st.miniMul
            Tf(p.x, p.y, z, p.loc.angle, size.width, size.height)
        } else if (st.follow && p != null) Tf(p.x, p.y, st.z.toDouble(), 0.0, size.width, size.height)
        else Tf(st.cx.toDouble(), st.cy.toDouble(), st.z.toDouble(), 0.0, size.width, size.height)
    }

    Canvas(Modifier.fillMaxSize().clipToBounds().pointerInput(Unit) {
        awaitPointerEventScope {
            var down: Offset? = null; var moved = false; var shift = false; var right = false
            var startC = 0f to 0f
            while (true) {
                val e = awaitPointerEvent()
                val ch = e.changes.first()
                val sz = Size(size.width.toFloat(), size.height.toFloat())
                when (e.type) {
                    PointerEventType.Press -> {
                        down = ch.position; moved = false; shift = e.keyboardModifiers.isShiftPressed
                        right = e.buttons.isSecondaryPressed
                        val t = tf(sz); val (wx, wy) = t.toWorld(Offset(sz.width / 2, sz.height / 2))
                        startC = wx.toFloat() to wy.toFloat()
                    }
                    PointerEventType.Exit -> { st.hover = null; if (down == null) st.frozen = null }
                    PointerEventType.Move -> {
                        if (st.frozen == null) st.frozen = AppState.pos
                        st.hover = if (down == null) ch.position else null
                        val d = down ?: continue
                        if (!moved && (ch.position - d).getDistance() > 4) moved = true
                        if (!moved) continue
                        if (shift) st.sel = d to ch.position
                        else {
                            // 끌면 보통 보기로 바꿔서 지도를 옮김
                            if (st.mini || st.follow) { st.cx = startC.first; st.cy = startC.second; st.mini = false; st.follow = false }
                            st.cx = startC.first - (ch.position.x - d.x) / st.z
                            st.cy = startC.second - (ch.position.y - d.y) / st.z
                        }
                    }
                    PointerEventType.Release -> {
                        val d = down; down = null
                        val c = AppState.core
                        if (d != null && c != null) {
                            val t = tf(sz)
                            val sel = st.sel
                            if (sel != null) {
                                st.sel = null
                                val (x1, y1) = t.toWorld(sel.first); val (x2, y2) = t.toWorld(sel.second)
                                val ids = idsInRect(c.markers, x1, y1, x2, y2, c.areaKinds(), c.found)
                                if (ids.isEmpty()) AppState.toast("이 범위에는 체크할 게 없어요")
                                else { c.markMany(ids); AppState.toast("✓ 범위 체크 ${ids.size}개 (F9로 되돌리기)") }
                            } else if (!moved && right) {
                                // 우클릭: 그 표시의 길찾기 영상이나 위치 사진을 엶 (지도에 보이는 점만)
                                val hit = c.markers.asSequence()
                                    .filter { it.key in c.settings.showKinds && Sewers.onLevel(it, AppState.level) }
                                    .filter { !(c.settings.hideFound && it.id in c.found) }
                                    .map { it to t.toScreen(it.x, it.y) }
                                    .minByOrNull { (it.second - d).getDistance() }
                                    ?.takeIf { (it.second - d).getDistance() < 12 }
                                val vid = hit?.let { java.io.File(AppState.dir, "videos/${it.first.id}.mp4") }?.takeIf { it.isFile }
                                val pics = hit?.let { photosOf(it.first.id) }.orEmpty()
                                if (pics.isNotEmpty()) {
                                    AppState.photos = pics; AppState.photoIdx = 0
                                } else if (vid != null) {
                                    runCatching { java.awt.Desktop.getDesktop().open(vid) }
                                    AppState.toast("길찾기 영상 여는 중")
                                } else if (hit != null) {
                                    AppState.toast("이 표시는 사진·영상이 없어요")
                                }
                            } else if (!moved) {
                                val hide = c.settings.hideFound
                                val fnd = c.found
                                val hit = c.markers.asSequence()
                                    .filter { it.key in c.settings.showKinds && GameData.kindOf(it)?.checkable == true && !(hide && it.id in fnd) && Sewers.onLevel(it, AppState.level) }
                                    .map { it to t.toScreen(it.x, it.y) }
                                    .minByOrNull { (it.second - d).getDistance() }
                                    ?.takeIf { (it.second - d).getDistance() < 12 }
                                if (hit != null) {
                                    c.toggle(hit.first.id)
                                    if (hit.first.id in c.found) st.flashId = hit.first.id
                                    AppState.toast("${GameData.nameOf(hit.first)} ${if (hit.first.id in c.found) "체크" else "체크 해제"}")
                                }
                            }
                        }
                    }
                    PointerEventType.Scroll -> {
                        val dy = ch.scrollDelta.y
                        val f = if (dy < 0) 1.2f else 1 / 1.2f
                        if (st.mini) st.miniMul = (st.miniMul * f).coerceIn(0.3f, 4f)
                        else {
                            val t = tf(sz)
                            val (wx, wy) = t.toWorld(ch.position)
                            val nz = (st.z * f).coerceIn(0.05f, 3f)
                            if (!st.follow) {   // 마우스가 가리키는 곳을 기준으로 확대
                                st.cx = (wx - (ch.position.x - sz.width / 2) / nz).toFloat()
                                st.cy = (wy - (ch.position.y - sz.height / 2) / nz).toFloat()
                            }
                            st.z = nz
                        }
                    }
                    else -> {}
                }
            }
        }
    }) {
        drawRect(Color(0xFF1E2128))
        val c = AppState.core ?: run { return@Canvas }
        val lv = AppState.level
        val t = tf(size)
        // 지도 타일
        val p = pos
        val angle = (st.frozen ?: p)?.takeIf { st.mini }?.loc?.angle ?: 0.0
        rotate((-angle).toFloat(), Offset(size.width / 2, size.height / 2)) {
            translate(size.width / 2, size.height / 2) {
                scale(t.z.toFloat(), t.z.toFloat(), Offset.Zero) {
                    translate((-t.cx).toFloat(), (-t.cy).toFloat()) {
                        drawTiles(tiles, t, size)
                        if (lv > 0) {
                            // 지하: 지상 지도는 어둡게 깔고 그 층 하수도 그림을 지상 좌표에 맞춰 그림
                            drawRect(Color(0xD8101318), Offset.Zero, Size((GameData.COLS * GameData.TILE).toFloat(), (GameData.ROWS * GameData.TILE).toFloat()))
                            for (a in Sewers.AREAS) {
                                if (a.floors < lv) continue
                                val img = sewerImgs[a.img(lv)] ?: continue
                                val k = a.toCity
                                val mx = Matrix().apply {
                                    this[0, 0] = k[0].toFloat(); this[0, 1] = k[1].toFloat()
                                    this[1, 0] = k[2].toFloat(); this[1, 1] = k[3].toFloat()
                                    this[3, 0] = k[4].toFloat(); this[3, 1] = k[5].toFloat()
                                }
                                withTransform({ transform(mx) }) { drawImage(img) }
                            }
                        }
                    }
                }
            }
        }
        // 표시들
        v.hashCode()
        val fnd = c.found
        val r = if (t.z >= 0.09) 7.5f else 4.5f   // 많이 축소하면 글자 없이 작게
        var hov: Pair<Marker, Offset>? = null; var hovD = 12f
        val hp = st.hover
        val half = hypot(size.width, size.height) / 2 / t.z
        for (m in c.markers) {
            if (m.key !in c.settings.showKinds) continue
            if (!Sewers.onLevel(m, lv)) continue
            val kd = GameData.kindOf(m)
            val isFound = m.id in fnd
            val flashing = m.id == st.flashId
            if (isFound && c.settings.hideFound && !flashing) continue
            if (abs(m.x - t.cx) > half || abs(m.y - t.cy) > half) continue
            val o = t.toScreen(m.x, m.y)
            val col = when { flashing -> Color(0xFF5ADC78); else -> Color(GameData.colorOf(m) ?: kd?.color ?: 0xFFFFFFFF) }
                .copy(alpha = if (isFound && !flashing) 0.35f else 1f)
            drawKind(painter, o, col, kd?.shape ?: Shape.CIRCLE, r * if (t.z > 0.5) 1.2f else 1f,
                GameData.glyphOf(m), m.s != "safe" && kd?.glyphDark == true)
            // 지하 표시: 파란 점선 테두리
            if (m.underground && lv == 0) drawCircle(Color(0xFF60A5FA).copy(alpha = col.alpha), r * 1.75f, o,
                style = Stroke(1.6f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 2.5f))))
            if (hp != null) { val dd = (o - hp).getDistance(); if (dd < hovD) { hovD = dd; hov = m to o } }
        }
        hov?.let { (m, o) -> drawLabel(painter, o, GameData.labelOf(m) + (if (java.io.File(AppState.dir, "videos/${m.id}.mp4").isFile) " · 영상 있음(우클릭)" else if (photosOf(m.id).isNotEmpty()) " · 사진 있음(우클릭)" else "") + if (m.id in fnd) " (체크됨)" else "") }
        // 나
        if (p != null) {
            val o = t.toScreen(p.x, p.y)
            drawCircle(Color.White, 6f, o); drawCircle(Color(0xFF2F8CFF), 4.2f, o)
        }
        st.sel?.let { (a, b) ->
            drawRect(Color(0x335ADC78), Offset(min(a.x, b.x), min(a.y, b.y)), Size(abs(a.x - b.x), abs(a.y - b.y)))
            drawRect(Color(0xFF5ADC78), Offset(min(a.x, b.x), min(a.y, b.y)), Size(abs(a.x - b.x), abs(a.y - b.y)),
                style = Stroke(1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))))
        }
    }
}

private fun DrawScope.drawTiles(tiles: Map<Int, ImageBitmap>, t: Tf, size: Size) {
    val half = hypot(size.width, size.height) / 2 / t.z
    val T = GameData.TILE
    val x0 = ((t.cx - half) / T).toInt().coerceAtLeast(0); val x1 = ((t.cx + half) / T).toInt().coerceAtMost(GameData.COLS - 1)
    val y0 = ((t.cy - half) / T).toInt().coerceAtLeast(0); val y1 = ((t.cy + half) / T).toInt().coerceAtMost(GameData.ROWS - 1)
    for (ty in y0..y1) for (tx in x0..x1) {
        val img = tiles[ty * 100 + tx] ?: continue
        drawImage(img, dstOffset = IntOffset(tx * T, ty * T), dstSize = IntSize(T, T))
    }
}

private fun DrawScope.drawMarker(o: Offset, col: Color, square: Boolean, r: Float) {
    if (square) {
        drawRect(col, Offset(o.x - r, o.y - r), Size(2 * r, 2 * r))
        drawRect(Color(0xDD101010), Offset(o.x - r, o.y - r), Size(2 * r, 2 * r), style = Stroke(1.5f))
    } else {
        drawCircle(col, r, o); drawCircle(Color(0xDD101010), r, o, style = Stroke(1.5f))
    }
}

/** 게임 큰 지도(M) 위에 안 먹은 곳 점. 점이 없는 곳은 클릭이 게임으로 그대로 가고, 점을 누르면 체크 */
@Composable
fun BigMapOverlay() {
    val on = AppState.bigmapOn
    val mon = AppState.dotsMon ?: return
    val ws = rememberWindowState(position = WindowPosition(0.dp, 0.dp), size = androidx.compose.ui.unit.DpSize(400.dp, 300.dp))
    Window(onCloseRequest = {}, state = ws, visible = on, title = "st-dots", undecorated = true, transparent = true,
        resizable = false, alwaysOnTop = true, focusable = false) {
        LaunchedEffect(on, mon) {
            if (on) { Win.makeNoActivate(window); Win.place(window, mon) }
        }
        val dots = AppState.dots
        val painter = MarkerPainter(rememberTextMeasurer(cacheSize = 64))
        Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent()
                    if (e.type != PointerEventType.Release) continue
                    val pt = e.changes.first().position
                    val hit = AppState.dots.minByOrNull { hypot(it.x - pt.x, it.y - pt.y) }
                        ?.takeIf { hypot(it.x - pt.x, it.y - pt.y) < 14 } ?: continue
                    val c = AppState.core ?: continue
                    c.mark(hit.id, true, "bigmap")
                    val m = c.byId[hit.id]
                    AppState.toast("${m?.let { GameData.nameOf(it) } ?: ""} 체크 (F9로 되돌리기)")
                }
            }
        }) {
            for (d in dots) {
                val col = Color(d.color.toInt())
                drawKind(painter, Offset(d.x, d.y), col, d.shape, 9f, d.glyph, d.dark)
            }
        }
    }
}


/** photos 폴더의 그 표시 위치 사진 (id_1.webp, id_2.webp ...) */
internal fun photosOf(id: Long): List<java.io.File> =
    java.io.File(AppState.dir, "photos").listFiles { f -> f.name.startsWith("${id}_") }?.sortedBy { it.name }.orEmpty()
