package st.tracker

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val tick = mutableIntStateOf(0)   // 권한·설정 바뀐 뒤 화면 새로 그리기

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            TrackerService.start(this, r.resultCode, data)
            if (Repo.floating(this)) moveTaskToBack(true)   // 게임 위에 띄우는 경우 바로 게임으로
        }
        tick.intValue++
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { tick.intValue++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Repo.init(this)
        Updater.check(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFE8B54A))) {
                Surface(Modifier.fillMaxSize()) { Root() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        TrackerService.instance?.applyFloating()   // 권한을 막 허용하고 돌아온 경우
        tick.intValue++
    }

    private fun canOverlay() = Settings.canDrawOverlays(this)
    private fun canNotify() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @Composable
    private fun Root() {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            TabRow(selectedTabIndex = tab) {
                listOf("시작·설정", "지도", "표시 종류").forEachIndexed { i, t ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
                }
            }
            Column(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> Home()
                    1 -> AppMap()
                    else -> Column(Modifier.verticalScroll(rememberScrollState())) { KindSettings() }
                }
            }
        }
    }

    @Composable
    private fun Home() {
        @Suppress("UNUSED_VARIABLE") val t = tick.intValue
        val status by Repo.status.collectAsState()
        val progress by Repo.progress.collectAsState()
        val ready by Repo.ready.collectAsState()
        val ver by Repo.version.collectAsState()
        val update by Updater.state.collectAsState()
        val running = remember(t, ver) { TrackerService.running }
        val read = Repo.readScreen(this)
        val floating = Repo.floating(this)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("상자 트래커", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text("먹은 상자를 체크하는 실버 팰리스 지도예요. 아래 설정에서 쓰는 방식을 고르세요.",
                color = Color.LightGray, fontSize = 14.sp)

            update?.let { u ->
                Step("새 버전 ${u.name}", u.message) {
                    if (u.url != null) Button(enabled = !u.busy, onClick = { Updater.install(this@MainActivity, u) }) {
                        Text(if (u.busy) "받는 중…" else "업데이트")
                    }
                    Text("설치할 때 'Google Play 프로텍트 · 유해한 앱 차단됨' 창이 뜨면 '세부정보 더보기'를 눌러 펼친 뒤 '무시하고 설치하기'를 누르세요. ('확인'을 누르면 설치가 취소돼요)",
                        color = Color.LightGray, fontSize = 12.sp)
                }
            }

            val failed by Repo.failed.collectAsState()
            Step("지도 데이터", if (ready) "준비 완료" else status) {
                progress?.let { LinearProgressIndicator(progress = { it }, Modifier.fillMaxWidth()) }
                if (!ready && !failed && progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) Button(onClick = { Repo.retry(this@MainActivity) }) { Text("다시 시도") }
            }

            Step("설정", "") {
                Toggle("화면 읽기 (자동 체크)",
                    if (read) "게임 화면의 미니맵을 읽어서 내 위치를 찾고, 먹은 상자를 자동으로 체크해요. 시작할 때 화면 녹화 권한을 물어봐요."
                    else "화면을 읽지 않아요. '지도' 탭에서 점을 눌러 손으로 체크해요. 배터리를 덜 써요.",
                    read) { on ->
                    Repo.setReadScreen(this@MainActivity, on)
                    if (!on && running) TrackerService.stop(this@MainActivity)
                    tick.intValue++
                }
                Toggle("게임 위에 지도 띄우기",
                    when {
                        !read -> "화면 읽기를 켜야 쓸 수 있어요 (내 위치를 따라가는 지도라서요)"
                        floating -> "게임 위에 작은 지도가 떠요"
                        else -> "띄우지 않아요. 뒤에서 자동 체크만 하고, 결과는 '지도' 탭에서 봐요"
                    },
                    floating && read, enabled = read) { on ->
                    Repo.setFloating(this@MainActivity, on)
                    if (on && !canOverlay())
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    TrackerService.instance?.applyFloating()
                    tick.intValue++
                }
                val btnRight = Repo.buttonsRight(this@MainActivity)
                Toggle("떠 있는 지도 버튼을 오른쪽에", if (btnRight) "버튼이 오른쪽에 모여요" else "버튼이 왼쪽에 모여요",
                    btnRight, enabled = read && floating) { on ->
                    Repo.setButtonsRight(this@MainActivity, on)
                    TrackerService.instance?.refreshButtons()
                    tick.intValue++
                }
            }

            if (read) {
                if (floating && !canOverlay()) Step("권한: 다른 앱 위에 표시", "게임 위에 지도를 띄우려면 필요해요") {
                    Button(onClick = {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }) { Text("허용하러 가기") }
                }
                if (!canNotify()) Step("권한: 알림", "작동 중 표시와 끄기 버튼용이에요") {
                    if (Build.VERSION.SDK_INT >= 33) Button(onClick = { notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("허용") }
                }
                Step("시작", if (running) "작동 중이에요. 게임으로 돌아가세요" else
                    "시작을 누르면 화면 녹화 확인 창이 떠요. '전체 화면'을 고르고 시작하세요") {
                    if (running) OutlinedButton(onClick = { TrackerService.stop(this@MainActivity); tick.intValue++ }) { Text("끄기") }
                    else Button(enabled = ready && (!floating || canOverlay()), onClick = {
                        val mpm = getSystemService(MediaProjectionManager::class.java)
                        // 안드로이드 14부터는 '앱 하나만'이 먼저 골라져 있어 게임 화면이 안 찍힐 수 있음 → 전체 화면으로 고정
                        capture.launch(if (Build.VERSION.SDK_INT >= 34)
                            mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
                            else mpm.createScreenCaptureIntent())
                    }) { Text("시작") }
                }
            }
            Repo.core?.let { core ->
                Text("체크한 보물상자 ${core.chestFound}/${core.chestTotal}".also { ver }, color = Color(0xFFE8B54A))
            }
            Spacer(Modifier.height(4.dp))
            Text("사용법", fontWeight = FontWeight.Bold)
            Text(
                "• '지도' 탭: 끌어서 이동, 두 손가락으로 확대, 점을 눌러 체크/해제. 화면 읽기가 켜져 있으면 내 위치가 파란 점으로 나와요. 끌면 내 위치 따라가기가 꺼지고, 위쪽 '내 위치 따라가기'로 다시 켜요.\n" +
                    "• '표시 종류' 탭: 강적·전투·퀴즈·의뢰 등 지도에 보일 종류를 골라요.\n" +
                    "• 화면 읽기: 미니맵 위치는 자동으로 찾아요. 미니맵에 상자 아이콘이 안 보이면 먹은 걸로 체크해요 (보물상자·금고·분실 소포).\n" +
                    "• 게임 위 지도: 위 막대나 지도를 한 손가락으로 끌어서 옮기기, 두 손가락 확대, 점을 눌러 체크. ✓ 근처 체크, ↶ 되돌리기, ■/▶ 자동 체크 끄기/켜기, ⤢ 크기, – 접기.\n" +
                    "• 새 버전이 나오면 이 화면 맨 위에 '업데이트' 버튼이 떠요.\n" +
                    "• 앱 버전 ${Updater.currentName(this@MainActivity)}",
                color = Color.LightGray, fontSize = 13.sp,
            )
        }
    }

    @Composable
    private fun Toggle(title: String, desc: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, color = if (enabled) Color.White else Color.Gray)
                Text(desc, color = Color.LightGray, fontSize = 12.sp)
            }
            Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
        }
    }

    @Composable
    private fun Step(title: String, desc: String, content: @Composable () -> Unit) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, fontWeight = FontWeight.Bold)
                if (desc.isNotEmpty()) Text(desc, color = Color.LightGray, fontSize = 13.sp)
                content()
            }
        }
    }
}
