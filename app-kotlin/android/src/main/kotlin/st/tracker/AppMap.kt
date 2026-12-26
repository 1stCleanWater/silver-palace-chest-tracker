package st.tracker

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import st.core.Sewers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import st.core.GameData
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/** 앱 안에서 보는 큰 지도. 끌어서 옮기고 두 손가락으로 확대, 점을 눌러 체크/해제 */
@Composable
fun AppMap() {
    val ctx = LocalContext.current
    val ver by Repo.version.collectAsState()
    val pos by Repo.pos.collectAsState()
    val lv by Repo.level.collectAsState()
    val core = Repo.core
    var z by remember { mutableFloatStateOf(0.35f) }
    var cx by remember { mutableFloatStateOf(3660f) }
    var cy by remember { mutableFloatStateOf(1950f) }
    var follow by remember { mutableStateOf(true) }
    var flashId by remember { mutableStateOf(-1L) }
    val tiles = remember { mutableStateMapOf<Int, ImageBitmap>() }
    val density = LocalDensity.current.density

    // 지도 타일 (메모리를 아끼려고 절반 크기로 읽음)
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val opt = BitmapFactory.Options().apply { inSampleSize = 2 }
            for (y in 0 until GameData.ROWS) for (x in 0 until GameData.COLS) {
                val f = File(Repo.tilesDir, "${x}_$y.webp")
                BitmapFactory.decodeFile(f.path, opt)?.let { tiles[y * 100 + x] = it.asImageBitmap() }
            }
        }
    }
    LaunchedEffect(flashId) { if (flashId >= 0) { kotlinx.coroutines.delay(1200); flashId = -1 } }
    val p = pos
    if (follow && p != null) { cx = p.x.toFloat(); cy = p.y.toFloat() }

    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().clipToBounds()
            .pointerInput(Unit) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val nz = (z * zoom).coerceIn(0.08f, 4f)
                    // 따라가는 중: 두 손가락 확대는 내 위치 기준 그대로, 한 손가락으로 끌면 따라가기를 끄고 옮김.
                    // (전에는 한 번에 2px 넘게 움직일 때만 따라가기가 꺼져서, 천천히 끌면 지도가 계속 내 위치로 돌아왔음)
                    if (follow && Repo.pos.value != null) {
                        if (zoom != 1f) { z = nz; return@detectTransformGestures }
                        if (pan == Offset.Zero) return@detectTransformGestures
                        follow = false
                    }
                    val wx = cx + (centroid.x - size.width / 2) / z
                    val wy = cy + (centroid.y - size.height / 2) / z
                    cx = wx - (centroid.x - size.width / 2) / nz - pan.x / nz
                    cy = wy - (centroid.y - size.height / 2) / nz - pan.y / nz
                    z = nz
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { o ->
                    val c = Repo.core ?: return@detectTapGestures
                    val fnd = c.found
                    val hide = c.settings.hideFound
                    val hit = c.markers.asSequence()
                        .filter { it.key in c.settings.showKinds && GameData.kindOf(it)?.checkable == true && !(hide && it.id in fnd) && Sewers.onLevel(it, Repo.level.value) }
                        .map { it to Offset(size.width / 2 + ((it.x - cx) * z).toFloat(), size.height / 2 + ((it.y - cy) * z).toFloat()) }
                        .minByOrNull { (it.second - o).getDistance() }
                        ?.takeIf { (it.second - o).getDistance() < 18 * density } ?: return@detectTapGestures
                    c.toggle(hit.first.id)
                    val on = hit.first.id in c.found
                    if (on) flashId = hit.first.id
                    Toast.makeText(ctx, "${GameData.labelOf(hit.first)} ${if (on) "체크" else "체크 해제"}", Toast.LENGTH_SHORT).show()
                }
            }
        ) {
            drawRect(Color(0xFF1E2128))
            val c = core ?: return@Canvas
            translate(size.width / 2, size.height / 2) {
                scale(z, z, Offset.Zero) {
                    translate(-cx, -cy) {
                        drawTiles(tiles, cx, cy, z, size)
                        if (lv > 0) {
                            // 지하: 지상 지도는 어둡게, 그 층 하수도 그림을 지상 좌표에 맞춰 그림
                            drawRect(Color(0xD8101318), Offset.Zero, Size((GameData.COLS * GameData.TILE).toFloat(), (GameData.ROWS * GameData.TILE).toFloat()))
                            val nc = drawContext.canvas.nativeCanvas
                            val sp = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                            for (a in Sewers.AREAS) {
                                if (a.floors < lv) continue
                                val bmp = Repo.sewerBitmaps[a.img(lv)] ?: continue
                                nc.drawBitmap(bmp, Repo.sewerMatrix(a), sp)
                            }
                        }
                    }
                }
            }
            ver.hashCode()
            val fnd = c.found
            val r = (if (z >= 0.09f) 7.5f else 4.5f) * density   // 많이 축소하면 글자 없이 작게
            val nc = drawContext.canvas.nativeCanvas
            val halfW = size.width / 2 / z; val halfH = size.height / 2 / z
            for (m in c.markers) {
                if (m.key !in c.settings.showKinds) continue
                if (!Sewers.onLevel(m, lv)) continue
                val isFound = m.id in fnd
                val flashing = m.id == flashId
                if (isFound && c.settings.hideFound && !flashing) continue
                if (abs(m.x - cx) > halfW + 20 || abs(m.y - cy) > halfH + 20) continue
                val o = Offset(size.width / 2 + ((m.x - cx) * z).toFloat(), size.height / 2 + ((m.y - cy) * z).toFloat())
                MarkerDraw.draw(nc, o.x, o.y, m, if (isFound && !flashing) 90 else 255, r, density, flashing)
            }
            if (p != null) {
                val o = Offset(size.width / 2 + ((p.x - cx) * z).toFloat(), size.height / 2 + ((p.y - cy) * z).toFloat())
                drawCircle(Color.White, 7f * density, o); drawCircle(Color(0xFF2F8CFF), 5f * density, o)
            }
        }
        // 위쪽 정보와 버튼
        Row(Modifier.align(Alignment.TopStart).padding(8.dp).background(Color(0xCC101216), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column {
                Text(if (core == null) "지도 준비 중" else "보물상자 ${core.chestFound}/${core.chestTotal}".also { ver },
                    color = Color(0xFFE8B54A), fontSize = 13.sp)
                Text(if (p == null) (if (TrackerService.running) "위치 찾는 중" else "화면 읽기 꺼짐 · 손으로 체크") else "내 위치 표시 중",
                    color = Color.LightGray, fontSize = 11.sp)
            }
            FilterChip(selected = follow, onClick = { follow = !follow }, label = { Text("내 위치 따라가기", fontSize = 11.sp) },
                enabled = p != null)
            FilterChip(selected = lv > 0, onClick = { Repo.nextLevel() }, label = { Text(Repo.levelLabel(lv), fontSize = 11.sp) })
        }
        Text("끌어서 이동 · 두 손가락 확대 · 점을 눌러 체크/해제", color = Color.Gray, fontSize = 11.sp,
            modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp)
                .background(Color(0xAA000000), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp))
    }
}

private fun DrawScope.drawTiles(tiles: Map<Int, ImageBitmap>, cx: Float, cy: Float, z: Float, viewSize: Size) {
    val half = hypot(viewSize.width, viewSize.height)   // 넉넉하게 (scale 안에서는 size 가 달라 보여서 직접 계산)
    val T = GameData.TILE
    val hw = half / z
    val x0 = ((cx - hw) / T).toInt().coerceAtLeast(0); val x1 = ((cx + hw) / T).toInt().coerceAtMost(GameData.COLS - 1)
    val y0 = ((cy - hw) / T).toInt().coerceAtLeast(0); val y1 = ((cy + hw) / T).toInt().coerceAtMost(GameData.ROWS - 1)
    for (ty in y0..y1) for (tx in x0..x1) {
        val img = tiles[ty * 100 + tx] ?: continue
        drawImage(img, srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height),
            dstOffset = IntOffset(tx * T, ty * T), dstSize = IntSize(T, T))
    }
}

/** 표시 종류 켜기/끄기 (PC판 설정과 같은 목록) */
@Composable
fun KindSettings() {
    val ver by Repo.version.collectAsState()
    val core = Repo.core ?: run { Text("지도 데이터를 준비하는 중이에요", Modifier.padding(20.dp)); return }
    val s = core.settings
    var tick by remember { mutableStateOf(0) }
    fun changed() { core.save(); tick++; Repo.version.value++ }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("켜 둔 것만 지도에 나와요. 이동 장소(텔레포터 등)는 표시만 하고 체크하지 않아요.", color = Color.LightGray, fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Switch(checked = s.hideFound.also { tick; ver }, onCheckedChange = { s.hideFound = it; changed() })
            Text("  체크한 곳 숨기기", fontSize = 14.sp)
        }
        for ((group, kinds) in GameData.KINDS.groupBy { it.group }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                Text(group, color = Color(0xFFE8B54A), fontSize = 15.sp)
                androidx.compose.material3.TextButton(onClick = { s.showKinds = (s.showKinds + kinds.map { it.key }).distinct(); changed() }) { Text("모두 켜기") }
                androidx.compose.material3.TextButton(onClick = { s.showKinds = s.showKinds - kinds.map { it.key }.toSet(); changed() }) { Text("모두 끄기") }
            }
            for (kd in kinds) {
                val cnt = core.markers.count { it.key == kd.key }
                if (cnt == 0) continue
                val done = if (kd.checkable) core.markers.count { it.key == kd.key && it.id in core.found } else -1
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(checked = kd.key in s.showKinds.also { tick; ver }, onCheckedChange = { on ->
                        s.showKinds = if (on) (s.showKinds + kd.key).distinct() else s.showKinds - kd.key
                        changed()
                    })
                    Canvas(Modifier.width(24.dp).height(24.dp)) {
                        MarkerDraw.draw(drawContext.canvas.nativeCanvas, size.width / 2, size.height / 2, kd.color.toInt(), 255,
                            kd.shape, 8f * density, kd.glyph, kd.glyphDark, density)
                    }
                    Text("  ${kd.name}", fontSize = 14.sp)
                    Text(if (done >= 0) "  $done/$cnt" else "  $cnt", color = Color.Gray, fontSize = 12.sp)
                }
            }
        }
    }
}
