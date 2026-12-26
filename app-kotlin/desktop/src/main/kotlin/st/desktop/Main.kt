package st.desktop

import st.core.Sewers
import androidx.compose.ui.graphics.toComposeImageBitmap

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.delay
import st.core.GameData
import java.io.File

private val SIZES = listOf(DpSize(300.dp, 340.dp), DpSize(400.dp, 450.dp), DpSize(520.dp, 580.dp))
val GOLD = Color(0xFFE8B54A)
val PANEL = Color(0xFF16181E)

fun main() {
    AppState.start()
    application {
        val p = AppState.prefs
        val state = rememberWindowState(
            size = SIZES[p.sizeIdx.coerceIn(0, 2)],
            position = p.win?.let { WindowPosition(it[0].dp, it[1].dp) } ?: WindowPosition(Alignment.TopEnd),
        )
        Window(
            onCloseRequest = { AppState.core?.save(); AppState.savePrefs(); exitApplication() },
            state = state, title = "실버팰리스 상자 트래커", undecorated = true, resizable = false,
            alwaysOnTop = true, focusable = false,   // 눌러도 게임 포커스를 안 뺏음
        ) {
            LaunchedEffect(Unit) {
                AppState.mainWindow = window
                Win.makeNoActivate(window)
                window.opacity = p.opacity
            }
            LaunchedEffect(AppState.bigWin) {
                if (AppState.bigWin) {
                    // 트래커 창이 있는 모니터를 가득 채움.
                    // 그 모니터가 게임 화면이면 왼쪽 위 미니맵은 가리지 않게 그 오른쪽부터 (미니맵 인식이 계속 되도록)
                    val sc = window.graphicsConfiguration.defaultTransform.scaleX.toFloat()
                    val wr = Win.windowRect(window)
                    val game = Win.gameMonitor()
                    val mon = wr?.let { Win.monitorOf(it.x + it.w / 2, it.y + it.h / 2) } ?: game
                    val left = if (mon != game) mon.x
                        else (AppState.prefs.minimap?.let { it[0] + it[2] + 24 } ?: (mon.x + mon.w / 5)).coerceAtLeast(mon.x)
                    // AWT 좌표는 창이 있는 모니터 배율 기준: 같은 모니터 안에서 위치 차이만큼 옮김
                    val cur = state.position
                    if (wr != null && cur is WindowPosition.Absolute)
                        state.position = WindowPosition(cur.x + ((left - wr.x) / sc).dp, cur.y + ((mon.y - wr.y) / sc).dp)
                    else state.position = WindowPosition((left / sc).dp, (mon.y / sc).dp)
                    state.size = DpSize(((mon.x + mon.w - left) / sc).dp, (mon.h / sc).dp)
                    AppState.log("창 크게  창=$wr 모니터=$mon 게임=$game 배율=$sc → ${state.position} ${state.size}")
                } else {
                    state.size = SIZES[p.sizeIdx.coerceIn(0, 2)]
                    state.position = p.win?.let { WindowPosition(it[0].dp, it[1].dp) } ?: WindowPosition(Alignment.TopEnd)
                    AppState.log("창 원래대로 → ${state.position} ${state.size}")
                }
            }
            LaunchedEffect(state.position) {
                val pos = state.position
                if (pos is WindowPosition.Absolute && !AppState.bigWin) { p.win = listOf(pos.x.value.toInt(), pos.y.value.toInt()); AppState.savePrefs() }
            }
            MaterialTheme(colorScheme = darkColorScheme(primary = GOLD)) {
                MainUi(onSize = { i ->
                           p.sizeIdx = i; state.size = SIZES[i]; AppState.savePrefs()
                           // 화면 끝에서 키우면 버튼이 화면 밖으로 나가므로 모니터 안으로 당김
                           val sc = window.graphicsConfiguration.defaultTransform.scaleX.toFloat()
                           val wr = Win.windowRect(window); val cur = state.position
                           val mon = wr?.let { Win.monitorOf(it.x + it.w / 2, it.y + it.h / 2) }
                           if (wr != null && mon != null && cur is WindowPosition.Absolute) {
                               val nx = wr.x.coerceAtMost(mon.x + mon.w - (SIZES[i].width.value * sc).toInt()).coerceAtLeast(mon.x)
                               val ny = wr.y.coerceAtMost(mon.y + mon.h - (SIZES[i].height.value * sc).toInt()).coerceAtLeast(mon.y)
                               if (nx != wr.x || ny != wr.y)
                                   state.position = WindowPosition(cur.x + ((nx - wr.x) / sc).dp, cur.y + ((ny - wr.y) / sc).dp)
                           }
                       },
                       onClose = { AppState.core?.save(); AppState.savePrefs(); exitApplication() },
                       onOpacity = { o -> p.opacity = o; window.opacity = o; AppState.savePrefs() })
            }
        }
        BigMapOverlay()
    }
}

@Composable
private fun androidx.compose.ui.window.FrameWindowScope.MainUi(onSize: (Int) -> Unit, onClose: () -> Unit, onOpacity: (Float) -> Unit) {
    val v = AppState.version
    val core = AppState.core
    var showSettings by remember { mutableStateOf(false) }
    val view = remember { MapViewState() }
    val right = AppState.prefs.listRight.also { v }
    Column(Modifier.fillMaxSize().background(PANEL)) {
        // 위쪽 막대: 끌어서 창 옮기기
        WindowDraggableArea {
            // 두 줄: 크기·설정·닫기는 첫 줄에 따로 둬서 창이 가장 작아도 잘리지 않음
            Column(Modifier.fillMaxWidth().background(Color(0xFF0F1115)).padding(horizontal = 6.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val winBtns: @Composable () -> Unit = {
                    Btn("⤢ 크기", false) {
                        if (AppState.bigWin) AppState.bigWin = false else onSize((AppState.prefs.sizeIdx + 1) % SIZES.size)
                    }
                    Btn("⛶", AppState.bigWin) { AppState.bigWin = !AppState.bigWin }
                    Btn("⚙", showSettings) { showSettings = !showSettings }
                    Btn("✕", false) { onClose() }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!right) winBtns()
                    Text("●", color = if (AppState.statusOk) Color(0xFF5AD278) else Color(0xFFC8A03C), fontSize = 11.sp)
                    Text(AppState.status, color = Color.LightGray, fontSize = 11.sp, maxLines = 1, modifier = Modifier.weight(1f))
                    Text(if (core == null) "" else "${core.chestFound}/${core.chestTotal}".also { v }, color = GOLD, fontSize = 12.sp, maxLines = 1)
                    if (right) winBtns()
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp, if (right) Alignment.End else Alignment.Start)) {
                    Btn(if (core?.settings?.running == true) "■ 감지" else "▶ 감지", core?.settings?.running == true) {
                        core?.let { AppState.setRunning(!it.settings.running) }
                    }
                    Btn("↶", false) { core?.undo() }
                    Btn("↶자동", false) { core?.undo(auto = true) }
                    Btn("◎", view.follow) { view.follow = !view.follow; if (view.follow) view.mini = false }
                    Btn("미니맵", view.mini) { view.mini = !view.mini; if (view.mini) view.follow = false }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            MapView(view)
            // 층 고르기 (게임 큰 지도 왼쪽 아래 층 목록처럼): 위에서부터 지상, 지하 1~4층
            Column(Modifier.align(if (right) Alignment.BottomEnd else Alignment.BottomStart).padding(6.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
                horizontalAlignment = if (right) Alignment.End else Alignment.Start) {
                for (lv in 0..Sewers.TOP) {
                    Btn(if (lv == 0) "지상" else "지하 ${lv}층", AppState.level == lv) {
                        AppState.level = lv
                        // 지하에 있을 때 층을 직접 고르면 그 층으로 고정
                        if (lv > 0 && (AppState.core?.pos?.level ?: 0) > 0) AppState.core?.setUnderFloor(lv)
                    }
                }
            }
            if (showSettings) Settings(onSize, onOpacity)
            PhotoView()
            Toast()
        }
    }
}

@Composable
fun Btn(text: String, on: Boolean, onClick: () -> Unit) {
    Box(Modifier.background(if (on) Color(0xFF3B5B32) else Color(0xFF2A2E38), RoundedCornerShape(5.dp))
        .clickable { onClick() }.padding(horizontal = 6.dp, vertical = 2.dp)) {
        Text(text, color = Color.White, fontSize = 11.sp)
    }
}

@Composable
private fun Toast() {
    val t = AppState.toast ?: return
    LaunchedEffect(t) { delay(2500); if (AppState.toast == t) AppState.toast = null }
    Box(Modifier.fillMaxSize().padding(10.dp), contentAlignment = Alignment.BottomCenter) {
        Text(t.first, color = Color.White, fontSize = 12.sp,
            modifier = Modifier.background(Color(0xDD000000), RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 6.dp))
    }
}

@Composable
private fun Settings(onSize: (Int) -> Unit, onOpacity: (Float) -> Unit) {
    val core = AppState.core ?: return
    val swatch = MarkerPainter(androidx.compose.ui.text.rememberTextMeasurer(cacheSize = 64))
    val v = AppState.version
    val s = core.settings
    val right = AppState.prefs.listRight.also { v }
    Column(Modifier.fillMaxSize().background(Color(0xF016181E)).verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = if (right) Alignment.End else Alignment.Start) {
        Text("설정", fontSize = 15.sp, color = Color.White)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("버튼·목록 위치", color = Color.LightGray, fontSize = 12.sp)
            Btn("왼쪽", !right) { AppState.prefs.listRight = false; AppState.savePrefs(); AppState.version++ }
            Btn("오른쪽", right) { AppState.prefs.listRight = true; AppState.savePrefs(); AppState.version++ }
        }
        Text("지도에 표시할 것", color = GOLD, fontSize = 12.sp)
        Text("켜 둔 것만 트래커 지도와 게임 큰 지도(M)에 나와요. 이동 장소는 체크하지 않는 표시예요.", color = Color.Gray, fontSize = 11.sp)
        for ((group, kinds) in GameData.KINDS.groupBy { it.group }) {
            val on = kinds.count { it.key in s.showKinds.also { v } }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 4.dp)) {
                Text(group, color = Color.White, fontSize = 12.sp)
                Text("$on/${kinds.size}", color = Color.Gray, fontSize = 11.sp)
                Btn("모두 켜기", false) { s.showKinds = (s.showKinds + kinds.map { it.key }).distinct(); core.save(); AppState.version++ }
                Btn("모두 끄기", false) { s.showKinds = s.showKinds - kinds.map { it.key }.toSet(); core.save(); AppState.version++ }
            }
            for (kd in kinds) {
                val cnt = core.markers.count { it.key == kd.key }
                if (cnt == 0) continue
                val done = if (kd.checkable) core.markers.count { it.key == kd.key && it.id in core.found } else -1
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(28.dp)) {
                    Checkbox(checked = kd.key in s.showKinds, onCheckedChange = { on ->
                        s.showKinds = if (on) (s.showKinds + kd.key).distinct() else s.showKinds - kd.key
                        core.save(); AppState.version++
                    })
                    Canvas(Modifier.width(20.dp).height(20.dp)) {
                        drawKind(swatch, center, Color(kd.color), kd.shape, 8f, kd.glyph, kd.glyphDark)
                    }
                    Text("  ${kd.name}", color = Color.LightGray, fontSize = 12.sp)
                    Text(if (done >= 0) "  $done/$cnt" else "  $cnt", color = Color.Gray, fontSize = 11.sp)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = s.hideFound, onCheckedChange = { s.hideFound = it; core.save(); AppState.version++ })
            Text("체크한 곳 숨기기", color = Color.LightGray, fontSize = 12.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = AppState.prefs.bigmapOverlay.also { v }, onCheckedChange = { AppState.prefs.bigmapOverlay = it; AppState.savePrefs(); AppState.version++ })
            Text("게임 큰 지도(M) 위에 안 먹은 곳 점 표시 (점을 누르면 체크)", color = Color.LightGray, fontSize = 12.sp)
        }
        Text("창 크기", color = GOLD, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("작게", "보통", "크게").forEachIndexed { i, n -> Btn(n, AppState.prefs.sizeIdx == i) { onSize(i) } }
        }
        Text("창 투명도", color = GOLD, fontSize = 12.sp)
        var op by remember { mutableStateOf(AppState.prefs.opacity) }
        Slider(value = op, onValueChange = { op = it; onOpacity(it) }, valueRange = 0.3f..1f)
        Text("미니맵", color = GOLD, fontSize = 12.sp)
        Text("게임 미니맵 위치는 자동으로 찾아요. 위치가 이상하면 다시 찾게 하세요.", color = Color.Gray, fontSize = 11.sp)
        Btn("미니맵 다시 찾기", false) { AppState.refindMinimap() }
        Text("단축키 (게임 중에도 작동)", color = GOLD, fontSize = 12.sp)
        Text("F8 근처 체크 · F9 되돌리기(직접 체크) · Shift+F9 자동 체크 되돌리기 · F7 창 크게/원래대로 · F10 자동 체크 켜기/끄기 · M 큰 지도 점 표시 · Esc 큰 지도 점 끄기\n" +
            "Shift+끌기: 범위 체크 · 지도 점 클릭: 체크/해제 · 휠: 확대",
            color = Color.LightGray, fontSize = 11.sp)
        Text("기록", color = GOLD, fontSize = 12.sp)
        Text("저장 위치: ${AppState.dir}", color = Color.Gray, fontSize = 11.sp)
        Spacer(Modifier.height(4.dp))
        Btn("파이썬 PC판 기록 가져오기", false) {
            val f = listOf(File(AppState.dir, "python_state.json")).firstOrNull { it.exists() }
            val n = f?.let { AppState.importPython(it) } ?: 0
            AppState.toast(if (f == null) "가져올 기록 파일(python_state.json)이 없어요" else "기록 ${n}개를 가져왔어요")
        }
        Spacer(Modifier.width(1.dp))
    }
}


/** 우클릭한 표시의 위치 사진을 트래커 위에 띄움. 사진을 누르면 다음 장, 마지막 장이나 ✕에서 닫힘 */
@Composable
private fun PhotoView() {
    val list = AppState.photos
    if (list.isEmpty()) return
    val i = AppState.photoIdx.coerceIn(0, list.size - 1)
    val img = remember(list[i]) {
        runCatching { org.jetbrains.skia.Image.makeFromEncoded(list[i].readBytes()).toComposeImageBitmap() }.getOrNull()
    }
    Box(Modifier.fillMaxSize().background(Color(0xEE000000)).clickable {
        if (i + 1 < list.size) AppState.photoIdx = i + 1 else AppState.photos = emptyList()
    }) {
        if (img != null) androidx.compose.foundation.Image(img, null, Modifier.fillMaxSize().padding(4.dp),
            contentScale = androidx.compose.ui.layout.ContentScale.Fit)
        else Text("사진을 열 수 없어요", color = Color.White, modifier = Modifier.align(Alignment.Center))
        Row(Modifier.align(Alignment.TopEnd).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (list.size > 1) Text("${i + 1}/${list.size} · 누르면 다음", color = Color.White, fontSize = 11.sp,
                modifier = Modifier.background(Color(0xAA000000), RoundedCornerShape(5.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
            Btn("✕", false) { AppState.photos = emptyList() }
        }
    }
}
