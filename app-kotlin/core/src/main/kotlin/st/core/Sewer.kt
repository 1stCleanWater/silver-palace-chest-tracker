package st.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min

/** 지하(하수도) 한 곳. toCity: 하수도 그림 px → 지상 지도 좌표 (CSS matrix 순서 a b c d e f) */
class SewerArea(val id: Int, val name: String, val floors: Int, val w: Int, val h: Int, val toCity: DoubleArray) {
    /** 층 그림 파일 이름 (앱 안 sewer/ 폴더) */
    fun img(floor: Int) = "sewer/$id-$floor.webp"
    fun cityX(x: Double, y: Double) = toCity[0] * x + toCity[2] * y + toCity[4]
    fun cityY(x: Double, y: Double) = toCity[1] * x + toCity[3] * y + toCity[5]
    /** 지상 좌표 (x, y) 가 이 하수도 범위(+여유) 안인가 */
    fun near(x: Double, y: Double, margin: Double): Boolean {
        val xs = listOf(cityX(0.0, 0.0), cityX(w.toDouble(), h.toDouble()))
        val ys = listOf(cityY(0.0, 0.0), cityY(w.toDouble(), h.toDouble()))
        return x >= xs.min() - margin && x <= xs.max() + margin && y >= ys.min() - margin && y <= ys.max() + margin
    }
}

object Sewers {
    /** loreden 지도 설정의 sewers.areas (2026-12-22 받음) */
    val AREAS = listOf(
        SewerArea(1, "센터 원탑 하수도", 4, 2874, 2090, doubleArrayOf(0.5093, 0.00154, 0.00153, 0.51128, 2006.24, 2228.03)),
        SewerArea(2, "교회 남쪽 구역 하수도", 1, 981, 755, doubleArrayOf(0.51029, 0.0, 0.0, 0.51029, 3887.64, 2245.17)),
        SewerArea(3, "교회 북쪽 구역 하수도", 1, 695, 1629, doubleArrayOf(0.51029, 0.0, 0.0, 0.51029, 4574.69, 547.54)),
        SewerArea(4, "메도우구 하수도", 1, 2385, 840, doubleArrayOf(0.51029, 0.0, 0.0, 0.51029, 2274.75, 584.21)),
    )
    val BY_ID = AREAS.associateBy { it.id }
    val TOP = AREAS.maxOf { it.floors }

    /** 이 층(0 = 지상)에서 보여 줄 표시인가. 지상에서는 다 보여 줌(지하 것은 테두리로 구분) */
    fun onLevel(m: Marker, level: Int): Boolean {
        if (level == 0) return true
        val a = m.a ?: return false
        // 게임 지도·미니맵엔 상자 등이 층 상관없이 다 뜸 → 그 하수도 것은 층 상관없이 보여 줌
        if ((BY_ID[a]?.floors ?: 0) < level) return false
        // 계단은 그 층 그림에 그려진 자리라 그 층에서만
        return m.k != "stairs" || m.f == null || m.f == level
    }

    /**
     * 게임 큰 지도(M) 왼쪽 아래 층 목록에서 지금 층 읽기.
     * 지금 있는 층 줄 왼쪽에 밝은 ▶ 가 붙는다 (1080p 기준 x 32~62, 지하1~4층 줄 y 785/843/903/962).
     * @return (층, 그 줄 금색 비율, 줄마다 비율) — 확실하지 않으면 층 null
     */
    fun readFloor(screen: Mat): Triple<Int?, Double, DoubleArray> {
        val k = screen.rows() / 1080.0
        val rows = intArrayOf(785, 843, 903, 962)
        val hsv = Mat(); Imgproc.cvtColor(screen, hsv, Imgproc.COLOR_BGR2HSV)
        val sc = DoubleArray(rows.size)
        for ((i, y) in rows.withIndex()) {
            val x0 = (32 * k).toInt(); val x1 = (62 * k).toInt()
            val y0 = ((y - 12) * k).toInt(); val y1 = ((y + 12) * k).toInt()
            if (y1 > hsv.rows() || x1 > hsv.cols()) continue
            val r = hsv.submat(y0, y1, x0, x1)
            val m = Mat(); Core.inRange(r, Scalar(0.0, 0.0, 170.0), Scalar(180.0, 255.0, 255.0), m)   // 밝은 점
            sc[i] = Core.countNonZero(m).toDouble() / (r.rows() * r.cols())
        }
        val best = sc.indices.maxBy { sc[it] }
        val second = sc.indices.filter { it != best }.maxOf { sc[it] }
        val ok = sc[best] >= 0.12 && second < sc[best] * 0.4
        return Triple(if (ok) best + 1 else null, sc[best], sc)
    }

    fun levelName(level: Int) = if (level == 0) "지상" else "지하 ${level}층"

}

/**
 * 지하 미니맵 → 내 위치. 지하 미니맵은 하수도 평면도와 그림이 거의 같고 북쪽이 늘 위라서
 * 층 그림 위에서 미니맵을 그대로 찾는다(템플릿 매칭). 속도 때문에 층 그림은 반 크기로 둔다.
 */
class SewerMatcher(private val floors: List<Floor>) {
    class Floor(val area: SewerArea, val floor: Int, val gray: Mat)   // 반 크기, CV_32F
    class Hit(val area: SewerArea, val floor: Int, val score: Double, val sure: Boolean, val loc: Located)

    companion object {
        const val HALF = 0.5
        /** 지상 미니맵 축척 대비 지하 미니맵 축척 (지하가 훨씬 확대돼 있음, 실제 화면으로 잰 값) */
        const val UNDER_RATIO = 0.261
        /** 지상 축척을 모를 때: 지름 175px 미니맵 기준 월드 px / 미니맵 px */
        const val DEFAULT_WPM_175 = 0.357

        /** 하수도 층 그림(BGRA) → 반 크기 회색조. 투명한 곳은 어둡게 */
        fun prepare(area: SewerArea, floor: Int, bgra: Mat): Floor {
            val ch = ArrayList<Mat>(); Core.split(bgra, ch)
            val bgr = Mat(); Core.merge(ch.subList(0, 3), bgr)
            val g = Mat(); Imgproc.cvtColor(bgr, g, Imgproc.COLOR_BGR2GRAY); g.convertTo(g, CvType.CV_32F)
            val a = Mat(); (if (ch.size > 3) ch[3] else Mat(g.size(), CvType.CV_8U, Scalar(255.0))).convertTo(a, CvType.CV_32F, 1.0 / 255)
            val out = Mat(); Core.multiply(g, a, out)
            val inv = Mat(); Core.subtract(Mat(a.size(), CvType.CV_32F, Scalar(1.0)), a, inv)
            Core.scaleAdd(inv, 40.0, out, out)
            val half = Mat(); Imgproc.resize(out, half, Size(), HALF, HALF, Imgproc.INTER_AREA)
            return Floor(area, floor, half)
        }
    }

    /**
     * @param wpm 월드 px / 미니맵 px (지하 축척)
     * @param near 직전 지하 위치 (하수도 번호, 월드 x, y). 있으면 그 근처만 찾음
     */
    fun locate(mini: Mat, wpm: Double, near: Triple<Int, Double, Double>?, prevFloor: Int?, areas: Set<Int>? = null): Hit? {
        val gray = Mat().also { Imgproc.cvtColor(mini, it, Imgproc.COLOR_BGR2GRAY); it.convertTo(it, CvType.CV_32F) }
        val scales = listOf(1.0)   // 지하 축척은 지상 축척에서 바로 나옴
        class Cand(val f: Floor, val score: Double, val px: Double, val py: Double, val s: Double)
        val best = HashMap<Floor, Cand>()
        for (k in scales) for (f in floors) {
            if (near != null && f.area.id != near.first) continue
            if (areas != null && f.area.id !in areas) continue
            val areaScale = kotlin.math.hypot(f.area.toCity[0], f.area.toCity[1])
            val s = wpm * k / areaScale * HALF          // 미니맵 px → 반 크기 그림 px
            val tw = (gray.cols() * s).toInt(); val th = (gray.rows() * s).toInt()
            if (tw < 24 || th < 24) continue
            val t = Mat(); Imgproc.resize(gray, t, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            val mask = Mat.zeros(th, tw, CvType.CV_32F)
            val r = min(tw, th)
            Imgproc.circle(mask, org.opencv.core.Point(tw / 2.0, th / 2.0), (r * 0.40).toInt(), Scalar(1.0), -1)
            Imgproc.circle(mask, org.opencv.core.Point(tw / 2.0, th / 2.0), (r * 0.13).toInt(), Scalar(0.0), -1)
            // 찾을 범위
            var x0 = 0; var y0 = 0; var x1 = f.gray.cols(); var y1 = f.gray.rows()
            if (near != null) {
                val (ix, iy) = toImage(f.area, near.second, near.third)
                val rr = 70 + tw   // 반 크기 px (한 번에 많이 못 움직임)
                x0 = max(0, (ix * HALF - rr).toInt()); y0 = max(0, (iy * HALF - rr).toInt())
                x1 = min(f.gray.cols(), (ix * HALF + rr).toInt()); y1 = min(f.gray.rows(), (iy * HALF + rr).toInt())
            }
            if (x1 - x0 <= tw || y1 - y0 <= th) continue
            val roi = f.gray.submat(y0, y1, x0, x1)
            val res = Mat()
            Imgproc.matchTemplate(roi, t, res, Imgproc.TM_CCOEFF_NORMED, mask)
            Core.patchNaNs(res, -1.0)
            // 무늬 없는 곳은 값이 무한대로 나옴 → 0 으로
            Imgproc.threshold(res, res, 1.0001, 0.0, Imgproc.THRESH_TOZERO_INV)
            val mm = Core.minMaxLoc(res)
            if ((best[f]?.score ?: -2.0) < mm.maxVal)
                best[f] = Cand(f, mm.maxVal, x0 + mm.maxLoc.x + tw / 2.0, y0 + mm.maxLoc.y + th / 2.0, s)
        }
        val sorted = best.values.sortedByDescending { it.score }
        val top = sorted.firstOrNull() ?: return null
        // 아무 단서 없이 전체에서 찾을 땐, 다른 하수도에 거의 같은 점수가 있으면 믿지 않음
        if (near == null && areas == null) {
            val other = sorted.firstOrNull { it.f.area != top.f.area }
            if (other != null && top.score - other.score < 0.04) return null
        }
        // 층끼리 점수가 거의 같으면(같은 방이 여러 층에 있는 곳) 직전 층을 고름
        val ties = sorted.filter { it.f.area == top.f.area && top.score - it.score < 0.02 }
        val pick = ties.firstOrNull { it.f.floor == prevFloor } ?: top
        val sure = ties.size == 1
        // 미니맵 (u, v) → 반 크기 그림 → 그림 → 월드
        val s = pick.s; val k = pick.f.area.toCity
        val cx = gray.cols() / 2.0; val cy = gray.rows() / 2.0
        // 그림 좌표 X = (s*(u-cx) + px) / HALF
        val a = s / HALF; val bx = (pick.px - s * cx) / HALF; val by = (pick.py - s * cy) / HALF
        val m = doubleArrayOf(
            k[0] * a, k[2] * a, k[0] * bx + k[2] * by + k[4],
            k[1] * a, k[3] * a, k[1] * bx + k[3] * by + k[5])
        val inv = Mat().also { Imgproc.invertAffineTransform(Mat(2, 3, CvType.CV_64F).apply { put(0, 0, *m) }, it) }
        val minv = DoubleArray(6).also { inv.get(0, 0, it) }
        val loc = Located((pick.score * 100).toInt(), wpm, 0.0, m, minv)
        return Hit(pick.f.area, pick.f.floor, pick.score, sure, loc)
    }

    /** 월드 좌표 → 그 하수도 그림 좌표 */
    private fun toImage(a: SewerArea, x: Double, y: Double): Pair<Double, Double> {
        val k = a.toCity
        val det = k[0] * k[3] - k[2] * k[1]
        val dx = x - k[4]; val dy = y - k[5]
        return Pair((k[3] * dx - k[2] * dy) / det, (-k[1] * dx + k[0] * dy) / det)
    }
}
