package st.core

import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgcodecs.Imgcodecs
import java.io.File
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** PC판이 받아 둔 실제 지도와 실제 게임 스크린샷으로 확인 (파일이 없으면 건너뜀) */
class RealDataTest {
    companion object {
        init { nu.pattern.OpenCV.loadLocally() }
        val pc = File(System.getProperty("st.pcdata") ?: ".")
        val shots = File(System.getProperty("user.home"), ".claude/uploads/fa8bafb0-cb2b-406b-87eb-7c0b39348a24")
        val world: WorldMap? by lazy {
            val cache = File(pc, "app-kotlin/build/test-features.bin")
            WorldMap.load(cache) ?: run {
                val map = File(pc, "web/cache/map.png")
                if (!map.exists()) return@lazy null
                val t0 = System.currentTimeMillis()
                val w = WorldMap.build(Imgcodecs.imread(map.path, Imgcodecs.IMREAD_GRAYSCALE))
                println("특징점 ${w.size}개 만드는 데 ${(System.currentTimeMillis() - t0) / 1000}초")
                w.save(cache); w
            }
        }
        // 스크린샷 파일, PC판에서 맞춘 미니맵 영역(195x182)의 왼쪽 위, 그때 찾은 위치
        val cases = listOf(
            Triple("484f8994-image.png", intArrayOf(56, 29), doubleArrayOf(4928.0, 1536.0)),
            Triple("2e50be1d-image.png", intArrayOf(70, 37), doubleArrayOf(5342.0, 1778.0)),
        )
    }

    @Test fun locateRealMinimaps() {
        val w = world ?: return
        for ((f, xy, want) in cases) {
            val img = Imgcodecs.imread(File(shots, f).path).takeIf { !it.empty() } ?: continue
            w.lastScale = null
            val loc = assertNotNull(w.locate(img.submat(Rect(xy[0], xy[1], 195, 182))), f)
            val a = MiniVision.findArrow(img.submat(Rect(xy[0], xy[1], 195, 182)))
            val p = loc.toWorld(a!![0], a[1])
            println("$f inliers=${loc.inliers} scale=${"%.2f".format(loc.scale)} pos=(${p[0].toInt()},${p[1].toInt()})")
            assertTrue(hypot(p[0] - want[0], p[1] - want[1]) < 6, "$f 위치가 PC판과 달라요")
        }
    }

    @Test fun findMinimapAutomatically() {
        val w = world ?: return
        for ((f, xy, _) in cases + listOf(Triple("b4d0e40a-image.png", intArrayOf(89, 48), doubleArrayOf()),
                                           Triple("6c481ad7-image.png", intArrayOf(59, 47), doubleArrayOf()))) {
            val img = Imgcodecs.imread(File(shots, f).path).takeIf { !it.empty() } ?: continue
            val t0 = System.currentTimeMillis()
            val r = assertNotNull(MiniVision.findMinimap(img, w), "$f 미니맵을 못 찾음")
            val cx = r.x + r.width / 2.0; val cy = r.y + r.height / 2.0
            println("$f 찾은 영역=$r 가운데=(${cx.toInt()},${cy.toInt()}) PC판 가운데=(${xy[0] + 97},${xy[1] + 91}) ${System.currentTimeMillis() - t0}ms")
            assertTrue(r.height in 160..215, "$f 미니맵 크기가 이상함: ${r.height}")
            // 중요한 건 찾은 영역으로 계산한 내 위치가 PC판(사람이 지정한 영역)과 같은지
            val mini = img.submat(r)
            w.lastScale = null
            val loc = assertNotNull(w.locate(mini), "$f 찾은 영역에서 위치 인식 실패")
            val a = assertNotNull(MiniVision.findArrow(mini), "$f 찾은 영역에서 화살표 못 찾음")
            val auto = loc.toWorld(a[0], a[1])
            w.lastScale = null
            val ref = img.submat(Rect(xy[0], xy[1], 195, 182))
            val loc0 = w.locate(ref)!!; val a0 = MiniVision.findArrow(ref)!!
            val pcPos = loc0.toWorld(a0[0], a0[1])
            println("   자동 영역 위치=(${auto[0].toInt()},${auto[1].toInt()}) PC판 영역 위치=(${pcPos[0].toInt()},${pcPos[1].toInt()})")
            assertTrue(hypot(auto[0] - pcPos[0], auto[1] - pcPos[1]) < 6, "$f 자동으로 찾은 미니맵으로 계산한 위치가 달라요")
        }
    }

    @Test fun iconsAndScan() {
        val w = world ?: return
        val icons = MinimapIcons()
        for (n in GameData.CHEST_ICONS) {
            val pin = Imgcodecs.imread(File(pc, "web/cache/icons/$n.png").path)
            if (!pin.empty()) icons.addBuiltin("chest", pin)
        }
        icons.addRaw("lost-package", Imgcodecs.imread(File(pc, "icons/lost_package_minimap.png").path), 182.0)
        val img = Imgcodecs.imread(File(shots, "484f8994-image.png").path).takeIf { !it.empty() } ?: return
        val mini = img.submat(Rect(56, 29, 195, 182)).clone()
        w.lastScale = null
        val loc = w.locate(mini)!!
        // PC판 결과: 800106005 상자 자리(83,99)는 아이콘 없음 0.50 → 먹은 것
        val uv = loc.toMini(4890.0, 1567.0)
        val sc = icons.present(mini, uv[0], uv[1], 9, "chest")!!
        println("800106005 자리 점수 ${"%.2f".format(sc)} (PC판 0.50)")
        assertTrue(sc < 0.72)
        // 다른 스크린샷의 안 먹은 상자 800106036/37 (PC판 0.90, 0.91)
        val img2 = Imgcodecs.imread(File(shots, "b4d0e40a-image.png").path).takeIf { !it.empty() } ?: return
        val mini2 = img2.submat(Rect(89, 48, 195, 182)).clone()
        w.lastScale = null
        val loc2 = w.locate(mini2)!!
        for ((x, y) in listOf(5219.0 to 1878.0, 5257.0 to 1858.0)) {
            val q = loc2.toMini(x, y)
            val s2 = icons.present(mini2, q[0], q[1], 9, "chest")!!
            println("안 먹은 상자 ($x,$y) 점수 ${"%.2f".format(s2)}")
            assertTrue(s2 >= 0.72)
        }
    }

    @Test fun trackerLogic() {
        val w = world ?: return
        val loot = File(pc, "web/cache/loot.json").takeIf { it.exists() } ?: return
        val markers = GameData.parseMarkers(loot.readText(), File(pc, "web/cache/move.json").readText())
        val icons = MinimapIcons()
        for (n in GameData.CHEST_ICONS) icons.addBuiltin("chest", Imgcodecs.imread(File(pc, "web/cache/icons/$n.png").path))
        var saved = 0
        val t = TrackerCore(markers, w, icons, SavedState(), { saved++ })
        val img = Imgcodecs.imread(File(shots, "b4d0e40a-image.png").path).takeIf { !it.empty() } ?: return
        val mini = img.submat(Rect(89, 48, 195, 182)).clone()
        repeat(4) { t.step(mini) }
        println("체크된 것: ${t.found}  본 종류: ${t.settings.iconKindsOk}")
        // 이 화면에서 아이콘이 보이는 안 먹은 상자 2개는 체크되면 안 됨
        assertTrue(800106036L !in t.found && 800106037L !in t.found)
        assertTrue("chest" in t.settings.iconKindsOk)
    }
}

class BigMapTest {
    @Test fun bigMapScreenshot() {
        val w = RealDataTest.world ?: return
        val img = Imgcodecs.imread(File(RealDataTest.shots, "11d883b4-image.png").path).takeIf { !it.empty() } ?: return
        // 트래커 창 자리(오른쪽 위)는 실제로는 캡처에 안 찍히니 가림
        org.opencv.imgproc.Imgproc.rectangle(img, org.opencv.core.Point(1515.0, 0.0), org.opencv.core.Point(1919.0, 450.0), org.opencv.core.Scalar(0.0, 0.0, 0.0), -1)
        val t0 = System.currentTimeMillis()
        val loc = w.locateScreen(img)
        println("큰 지도: ${loc?.inliers} scale=${loc?.scale} ${System.currentTimeMillis() - t0}ms")
        assertNotNull(loc)
        // 포 크라운즈 거리 광장 가운데 (화면 735,705 근처)
        val p = loc.toWorld(735.0, 705.0)
        println("광장 = (${p[0].toInt()},${p[1].toInt()})")
    }
}

class GoldAreaTest {
    init { nu.pattern.OpenCV.loadLocally() }
    @Test fun findsAreaOnUsersMinimap() {
        val f = File(System.getProperty("java.io.tmpdir"), "claude/a7fdd9a27c81c123/fa8bafb0-cb2b-406b-87eb-7c0b39348a24/images/6.png")
        val img = Imgcodecs.imread(f.path).takeIf { !it.empty() } ?: return
        val a = assertNotNull(MiniVision.findGoldArea(img.submat(Rect(104, 29, 172, 172))))
        println("범위 원 ${a.map { it.toInt() }}")
        // 금색 범위는 미니맵 가운데(내 위치)에서 약간 아래쪽, 반지름 35~45 정도
        assertTrue(hypot(a[0] - 86, a[1] - 105) < 15 && a[2] in 28.0..50.0)
    }
}

class PuzzleIconTest {
    init { nu.pattern.OpenCV.loadLocally() }
    private fun mini(f: File): Mat? {
        val img = Imgcodecs.imread(f.path).takeIf { !it.empty() } ?: return null
        val sx = img.cols() / 1920.0
        val cx = (180 * sx).toInt(); val cy = (135 * sx).toInt(); val r = (88 * sx).toInt()
        return img.submat(Rect(cx - r, cy - r, 2 * r, 2 * r))
    }
    @Test fun blueDiamondPresentVsSolved() {
        val dir = File(System.getProperty("java.io.tmpdir"), "claude/a7fdd9a27c81c123/fa8bafb0-cb2b-406b-87eb-7c0b39348a24/images")
        val icons = MinimapIcons()
        // 7.webp: 안 푼 퀴즈 두 개(미니맵 px), 8.webp: 푼 자리
        val m7 = mini(File(dir, "7.webp")) ?: return
        val m8 = mini(File(dir, "8.webp")) ?: return
        val a = icons.present(m7, 69.0, 94.0, 10, "puzzle")!!
        val b = icons.present(m7, 93.0, 156.0, 10, "puzzle")!!
        val c = icons.present(m8, 64.0, 93.0, 10, "puzzle")!!
        println("퀴즈 점수 있음 $a $b, 푼 자리 $c")
        assertTrue(a > 0.85 && b > 0.85 && c < 0.2)
    }
}
