package st.core

import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.FlannBasedMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 미니맵 → 월드 지도 위치를 찾은 결과. m: 미니맵 픽셀 → 월드, minv: 월드 → 미니맵 픽셀 (2x3 행 우선) */
class Located(
    val inliers: Int,
    val scale: Double,      // 월드 px / 미니맵 px
    val angle: Double,      // 미니맵이 돌아간 각도 (도)
    val m: DoubleArray,
    val minv: DoubleArray,
) {
    fun toWorld(u: Double, v: Double) = doubleArrayOf(m[0] * u + m[1] * v + m[2], m[3] * u + m[4] * v + m[5])
    fun toMini(x: Double, y: Double) =
        doubleArrayOf(minv[0] * x + minv[1] * y + minv[2], minv[3] * x + minv[4] * y + minv[5])
}

private fun Mat.toArray6(): DoubleArray = DoubleArray(6).also { get(0, 0, it) }

private fun invert(m: DoubleArray): DoubleArray {
    val a = Mat(2, 3, CvType.CV_64F).apply { put(0, 0, *m) }
    val o = Mat()
    Imgproc.invertAffineTransform(a, o)
    return o.toArray6()
}

/**
 * 월드 지도 전체(6144x4096)의 SIFT 특징점. PC판 vision.WorldMap 과 같은 방식.
 * 특징점 파일은 처음 한 번 만들어 저장해 두고 다음부터 읽는다.
 */
class WorldMap private constructor(
    private val pts: FloatArray,       // x0, y0, x1, y1, ...
    private val descBytes: ByteArray,  // n x 128 (SIFT 값은 0~255 정수)
) {
    val size get() = pts.size / 2
    private val desc32: Mat = Mat(size, 128, CvType.CV_8U).apply { put(0, 0, descBytes) }
        .let { val f = Mat(); it.convertTo(f, CvType.CV_32F); it.release(); f }
    private val sift = SIFT.create(0, 3, 0.02, 10.0, 1.6)
    private val siftScreen by lazy { SIFT.create(1200, 3, 0.02, 10.0, 1.6) }
    private val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
    private val flann: FlannBasedMatcher by lazy {
        FlannBasedMatcher.create().apply { add(listOf(desc32)); train() }
    }
    private val bf = BFMatcher.create(Core.NORM_L2, false)
    var lastScale: Double? = null

    /** 처음 위치를 찾을 때 쓰는 전체 검색 준비 (몇 초 걸려서 미리 해 둔다) */
    fun warmUp() { flann.hashCode() }

    fun save(file: File) {
        val bb = ByteBuffer.allocate(8 + pts.size * 4 + descBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0x53544631).putInt(size)
        pts.forEach { bb.putFloat(it) }
        bb.put(descBytes)
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bb.array())
        tmp.renameTo(file) || run { file.delete(); tmp.renameTo(file) }
    }

    private fun prep(gray: Mat): Mat = Mat().also { clahe.apply(gray, it) }

    /** 미니맵 BGR 이미지 → 위치. 못 찾으면 null */
    fun locate(bgr: Mat, round: Boolean = true, near: DoubleArray? = null,
               nearRadius: Double = 700.0, minInliers: Int = 7): Located? {
        if (bgr.empty()) return null
        var gray = Mat().also { Imgproc.cvtColor(bgr, it, Imgproc.COLOR_BGR2GRAY) }
        var up = 1.0
        if (min(gray.rows(), gray.cols()) < 260) {   // 작은 미니맵은 키워야 특징점이 나온다
            up = 260.0 / min(gray.rows(), gray.cols())
            gray = Mat().also { Imgproc.resize(gray, it, Size(), up, up, Imgproc.INTER_CUBIC) }
        }
        gray = prep(gray)
        val w = gray.cols(); val h = gray.rows()
        val mask = Mat.zeros(h, w, CvType.CV_8U)
        val c = Point(w / 2.0, h / 2.0)
        if (round) {
            Imgproc.ellipse(mask, c, Size(w * 0.46, h * 0.46), 0.0, 0.0, 360.0, Scalar(255.0), -1)
        } else {
            Imgproc.rectangle(mask, Point(w * 0.04, h * 0.04), Point(w * 0.96, h * 0.96), Scalar(255.0), -1)
        }
        Imgproc.circle(mask, c, (min(w, h) * 0.09).toInt(), Scalar(0.0), -1)   // 가운데 내 화살표는 지도에 없음
        val kp = MatOfKeyPoint(); val de = Mat()
        sift.detectAndCompute(gray, mask, kp, de)
        val kps = kp.toArray()
        if (de.empty() || kps.size < minInliers) return null

        var res: Solved? = null
        if (near != null) {
            val idx = ArrayList<Int>()
            for (i in 0 until size) {
                if (hypot(pts[2 * i] - near[0], pts[2 * i + 1] - near[1]) < nearRadius) idx.add(i)
            }
            if (idx.size > 30) {
                val sub = ByteArray(idx.size * 128)
                idx.forEachIndexed { j, i -> System.arraycopy(descBytes, i * 128, sub, j * 128, 128) }
                val sub32 = Mat().also { Mat(idx.size, 128, CvType.CV_8U).apply { put(0, 0, sub) }.convertTo(it, CvType.CV_32F) }
                val matches = ArrayList<MatOfDMatch>()
                bf.knnMatch(de, sub32, matches, 2)
                res = solve(kps, matches, idx, w, h, minInliers, true)
            }
        }
        if (res == null) {
            val matches = ArrayList<MatOfDMatch>()
            flann.knnMatch(de, matches, 2)
            res = solve(kps, matches, null, w, h, minInliers, true)
        }
        res ?: return null
        val m = res.m.copyOf()
        m[0] *= up; m[1] *= up; m[3] *= up; m[4] *= up   // 키운 미니맵 → 원래 미니맵 픽셀 기준
        val scale = res.scale * up
        lastScale = scale
        return Located(res.inliers, scale, res.angle, m, invert(m))
    }

    /** 게임 큰 지도 화면 → 화면 픽셀을 월드 좌표로 바꾸는 변환. 큰 지도가 아니면 null */
    fun locateScreen(bgr: Mat, minInliers: Int = 25, maxW: Int = 960): Located? {
        if (bgr.empty()) return null
        val f = min(1.0, maxW.toDouble() / bgr.cols())
        var gray = Mat().also { Imgproc.cvtColor(bgr, it, Imgproc.COLOR_BGR2GRAY) }
        if (f < 1) gray = Mat().also { Imgproc.resize(gray, it, Size(), f, f, Imgproc.INTER_AREA) }
        gray = prep(gray)
        val kp = MatOfKeyPoint(); val de = Mat()
        siftScreen.detectAndCompute(gray, Mat(), kp, de)
        val kps = kp.toArray()
        if (de.empty() || kps.size < minInliers) return null
        val matches = ArrayList<MatOfDMatch>()
        flann.knnMatch(de, matches, 2)
        val res = solve(kps, matches, null, gray.cols(), gray.rows(), minInliers, false) ?: return null
        val m = res.m.copyOf()
        m[0] *= f; m[1] *= f; m[3] *= f; m[4] *= f
        return Located(res.inliers, res.scale * f, res.angle, m, invert(m))
    }

    private class Solved(val inliers: Int, val scale: Double, val angle: Double, val m: DoubleArray)

    private fun solve(kps: Array<org.opencv.core.KeyPoint>, matches: List<MatOfDMatch>, idx: List<Int>?,
                      w: Int, h: Int, minInliers: Int, checkScale: Boolean): Solved? {
        val src = ArrayList<Point>(); val dst = ArrayList<Point>()
        for (mm in matches) {
            val a = mm.toArray()
            if (a.size == 2 && a[0].distance < 0.78 * a[1].distance) {
                val t = if (idx == null) a[0].trainIdx else idx[a[0].trainIdx]
                src.add(kps[a[0].queryIdx].pt)
                dst.add(Point(pts[2 * t].toDouble(), pts[2 * t + 1].toDouble()))
            }
        }
        if (src.size < minInliers) return null
        val inl = Mat()
        val mm = Calib3d.estimateAffinePartial2D(
            MatOfPoint2f(*src.toTypedArray()), MatOfPoint2f(*dst.toTypedArray()),
            inl, Calib3d.RANSAC, 12.0, 3000, 0.995, 10)
        if (mm.empty()) return null
        val n = Core.countNonZero(inl)
        val m = mm.toArray6()
        val scale = hypot(m[0], m[3])
        if (n < minInliers || scale !in 0.02..30.0) return null
        val ls = lastScale
        if (checkScale && ls != null && n < 20) {   // 미니맵 배율은 거의 안 바뀌니 크게 다르면 오인식
            val r = scale / ls
            if (r > 1.8 || r < 0.55) return null
        }
        return Solved(n, scale, Math.toDegrees(atan2(m[3], m[0])), m)
    }

    companion object {
        fun load(file: File): WorldMap? = runCatching {
            val bb = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            require(bb.int == 0x53544631)
            val n = bb.int
            val pts = FloatArray(n * 2) { bb.float }
            val desc = ByteArray(n * 128).also { bb.get(it) }
            WorldMap(pts, desc)
        }.getOrNull()

        /** 월드 지도 전체(회색조) → 특징점. progress(done, total) */
        fun build(gray: Mat, offX: Double = 0.0, offY: Double = 0.0, progress: (Int, Int) -> Unit = { _, _ -> }): WorldMap {
            val sift = SIFT.create(0, 3, 0.02, 10.0, 1.6)
            val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
            val g = Mat().also { clahe.apply(gray, it) }
            val T = 1024; val O = 64
            val H = g.rows(); val W = g.cols()
            val pts = ArrayList<Float>(400_000)
            val out = java.io.ByteArrayOutputStream(200_000 * 128)
            val total = ((H + T - 1) / T) * ((W + T - 1) / T)
            var done = 0
            for (y in 0 until H step T) for (x in 0 until W step T) {
                val x0 = max(0, x - O); val y0 = max(0, y - O)
                val tile = g.submat(Rect(x0, y0, min(W, x + T + O) - x0, min(H, y + T + O) - y0))
                val kp = MatOfKeyPoint(); val de = Mat()
                sift.detectAndCompute(tile, Mat(), kp, de)
                if (!de.empty()) {
                    val row = FloatArray(128)
                    val b = ByteArray(128)
                    kp.toArray().forEachIndexed { i, k ->
                        val gx = k.pt.x + x0; val gy = k.pt.y + y0
                        if (gx >= x && gx < x + T && gy >= y && gy < y + T) {   // 겹친 부분 중복 제거
                            pts.add((gx + offX).toFloat()); pts.add((gy + offY).toFloat())
                            de.get(i, 0, row)
                            for (j in 0 until 128) b[j] = row[j].roundToInt().coerceIn(0, 255).toByte()
                            out.write(b)
                        }
                    }
                }
                done++
                progress(done, total)
            }
            return WorldMap(pts.toFloatArray(), out.toByteArray())
        }
    }
}

/** 미니맵에 상자 아이콘이 '있는지' 색까지 비교. PC판 vision.MinimapIcons 와 같은 방식 */
class MinimapIcons {
    private val builtin = HashMap<String, MutableList<Mat>>()                    // 원형 안쪽만
    private class Raw(val img: Mat, val mask: Mat, val ratio: Double)
    private val raw = HashMap<String, MutableList<Raw>>()

    /**
     * 색으로 찾는 아이콘: 미니 퀴즈는 파란 마름모(안 그림은 ?·전구 등 여러 가지)라 모양 대신 파란 칸 비율로 봄.
     * 실제 캡처 13장에서: 퀴즈 아이콘 있는 자리 0.30~0.49, 푼 자리 0.0
     */
    private class ColorIcon(val hLo: Double, val hHi: Double, val sMin: Double, val vMin: Double, val full: Double)
    private val colorIcons = mapOf("puzzle" to ColorIcon(100.0, 122.0, 90.0, 90.0, 0.30))

    val hasAny get() = builtin.isNotEmpty() || raw.isNotEmpty()
    fun knows(kind: String) = builtin.containsKey(kind) || raw.containsKey(kind) || colorIcons.containsKey(kind)

    /** 아이콘 크기 칸 안의 그 색 비율(가장 높은 곳)을 0~1 점수로. full 비율이면 0.9 */
    private fun colorScore(mini: Mat, u: Double, v: Double, slack: Int, c: ColorIcon): Double {
        val H = mini.rows(); val W = mini.cols()
        val side = max(6, (min(H, W) * 0.085).roundToInt())
        val half = side / 2 + slack
        val x0 = max(0, (u - half).toInt()); val y0 = max(0, (v - half).toInt())
        val x1 = min(W, (u + half).toInt() + 1); val y1 = min(H, (v + half).toInt() + 1)
        if (x1 - x0 < side || y1 - y0 < side) return 0.0
        val hsv = Mat(); Imgproc.cvtColor(mini.submat(y0, y1, x0, x1), hsv, Imgproc.COLOR_BGR2HSV)
        val m = Mat(); Core.inRange(hsv, Scalar(c.hLo, c.sMin, c.vMin), Scalar(c.hHi, 255.0, 255.0), m)
        val f = Mat(); m.convertTo(f, CvType.CV_32F, 1.0 / 255)
        Imgproc.boxFilter(f, f, -1, Size(side.toDouble(), side.toDouble()))
        val mx = Core.minMaxLoc(f).maxVal
        listOf(hsv, m, f).forEach { it.release() }
        return min(1.0, mx / c.full * 0.9)
    }

    /** Raider King 지도 핀(64x64, BGR) → 테두리 안쪽만 */
    fun addBuiltin(kind: String, pinBgr: Mat) {
        if (pinBgr.rows() < 52 || pinBgr.cols() < 52) return
        builtin.getOrPut(kind) { ArrayList() }.add(pinBgr.submat(12, 52, 12, 52).clone())
    }

    /** 게임 미니맵에서 잘라 온 아이콘(BGR). refSide = 그 캡처 때 미니맵 영역 짧은 변 */
    fun addRaw(kind: String, bgr: Mat, refSide: Double) {
        val g = Mat().also { Imgproc.cvtColor(bgr, it, Imgproc.COLOR_BGR2GRAY) }
        val m = Mat().also { Imgproc.threshold(g, it, 140.0, 255.0, Imgproc.THRESH_BINARY) }
        Imgproc.dilate(m, m, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))
        raw.getOrPut(kind) { ArrayList() }.add(Raw(bgr.clone(), m, bgr.rows() / refSide))
    }

    private fun score(win: Mat, t: Mat, mask: Mat?): Double {
        val r = Mat()
        if (mask == null) Imgproc.matchTemplate(win, t, r, Imgproc.TM_CCOEFF_NORMED)
        else Imgproc.matchTemplate(win, t, r, Imgproc.TM_CCOEFF_NORMED, mask)
        Core.patchNaNs(r, 0.0)
        val mm = Core.minMaxLoc(r)
        return if (mm.maxVal.isFinite()) mm.maxVal else 0.0
    }

    private fun circleMask(sz: Int): Mat {
        val m1 = Mat.zeros(sz, sz, CvType.CV_8U)
        Imgproc.circle(m1, Point(sz / 2.0, sz / 2.0), (sz * 0.42).toInt(), Scalar(255.0), -1)
        return Mat().also { Core.merge(listOf(m1, m1, m1), it) }
    }

    /** 미니맵 픽셀 (u, v) 근처(±slack)에서 아이콘 일치도(0~1). 아이콘을 모르는 종류면 null */
    fun present(mini: Mat, u: Double, v: Double, slack: Int, kind: String): Double? {
        val H = mini.rows(); val W = mini.cols()
        colorIcons[kind]?.let { return colorScore(mini, u, v, slack, it) }
        val cands = ArrayList<Pair<Mat, Mat?>>()
        val base = min(H, W) * SIZE_RATIO
        builtin[kind]?.forEach { ic ->
            for (f in doubleArrayOf(0.9, 1.0, 1.1)) {
                val sz = max(8, (base * f).roundToInt())
                val t = Mat().also { Imgproc.resize(ic, it, Size(sz.toDouble(), sz.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA) }
                cands.add(t to circleMask(sz))
            }
        }
        raw[kind]?.forEach { r ->
            for (f in doubleArrayOf(0.9, 1.0, 1.1)) {
                val k = min(H, W) * r.ratio * f / r.img.rows()
                val sz = Size(max(8, (r.img.cols() * k).roundToInt()).toDouble(), max(8, (r.img.rows() * k).roundToInt()).toDouble())
                val t = Mat().also { Imgproc.resize(r.img, it, sz, 0.0, 0.0, Imgproc.INTER_AREA) }
                val m = Mat().also { Imgproc.resize(r.mask, it, sz, 0.0, 0.0, Imgproc.INTER_NEAREST) }
                cands.add(t to Mat().also { Core.merge(listOf(m, m, m), it) })
            }
        }
        if (cands.isEmpty()) return null
        var best = 0.0
        for ((t, mask) in cands) {
            val th = t.rows(); val tw = t.cols()
            val x0 = (u - tw / 2.0 - slack).toInt(); val y0 = (v - th / 2.0 - slack).toInt()
            val x1 = (u + tw / 2.0 + slack).toInt(); val y1 = (v + th / 2.0 + slack).toInt()
            if (x0 < 0 || y0 < 0 || x1 > W || y1 > H) continue
            best = max(best, score(mini.submat(y0, y1, x0, x1), t, mask))
        }
        return best
    }

    companion object {
        const val SIZE_RATIO = 0.154   // 아이콘 크기 / 미니맵 영역 짧은 변 (실제 게임 화면에서 잰 값)
    }
}

object MiniVision {
    /**
     * 분실 소포 같은 것에 가까이 가면 아이콘 대신 뜨는 금색 반투명 범위 원.
     * 노란 기운((R+G)/2-B)이 둘레보다 확 높은 원을 찾는다. 못 찾으면 null. 돌려주는 값: [x, y, r] (미니맵 px)
     * 누런 바닥을 범위로 잘못 볼 수도 있는데, 그러면 그 근처 판단만 잠깐 미뤄질 뿐이라 괜찮음.
     */
    fun findGoldArea(bgr: Mat, minContrast: Double = 25.0): DoubleArray? {
        val h = bgr.rows(); val w = bgr.cols()
        val ch = ArrayList<Mat>(); Core.split(bgr, ch)
        val b = Mat(); val g = Mat(); val r = Mat()
        ch[0].convertTo(b, CvType.CV_32F); ch[1].convertTo(g, CvType.CV_32F); ch[2].convertTo(r, CvType.CV_32F)
        val y = Mat(); Core.addWeighted(r, 0.5, g, 0.5, 0.0, y); Core.subtract(y, b, y)
        Imgproc.GaussianBlur(y, y, Size(0.0, 0.0), 3.0)
        val R = min(w, h) / 2.0 * 0.92; val cx = w / 2.0; val cy = h / 2.0
        val inMap = Mat.zeros(h, w, CvType.CV_8U)
        Imgproc.circle(inMap, Point(cx, cy), (R * 0.95).toInt(), Scalar(255.0), -1)
        val yn = Mat(); Core.normalize(y, yn, 0.0, 255.0, Core.NORM_MINMAX, CvType.CV_8U, inMap)
        val circles = Mat()
        Imgproc.HoughCircles(yn, circles, Imgproc.HOUGH_GRADIENT, 1.5, 15.0, 40.0, 12.0, (R * 0.25).toInt(), (R * 0.6).toInt())
        var best: DoubleArray? = null; var bestCon = minContrast
        val fy = FloatArray(w * h); y.get(0, 0, fy)
        val fm = ByteArray(w * h); inMap.get(0, 0, fm)
        for (i in 0 until min(circles.cols(), 8)) {
            val c = circles.get(0, i)
            val x0 = c[0]; val y0 = c[1]; val rr = c[2]
            var si = 0.0; var ni = 0; var sa = 0.0; var na = 0
            val ext = (rr * 1.6).toInt()
            for (yy in max(0, (y0 - ext).toInt()) until min(h, (y0 + ext).toInt() + 1))
                for (xx in max(0, (x0 - ext).toInt()) until min(w, (x0 + ext).toInt() + 1)) {
                    val k = yy * w + xx
                    if (fm[k].toInt() == 0) continue
                    val d = hypot(xx - x0, yy - y0)
                    if (d < rr * 0.85) { si += fy[k]; ni++ } else if (d > rr * 1.15 && d < rr * 1.6) { sa += fy[k]; na++ }
                }
            if (ni < 50 || na < 50) continue
            val con = si / ni - sa / na
            if (con > bestCon) { bestCon = con; best = doubleArrayOf(x0, y0, rr) }
        }
        listOf(b, g, r, y, yn, inMap, circles).forEach { it.release() }; ch.forEach { it.release() }
        return best
    }

    /** 미니맵 가운데 근처의 금색 플레이어 화살표 중심 (u, v). 못 찾으면 null */
    fun findArrow(bgr: Mat): DoubleArray? {
        val h = bgr.rows(); val w = bgr.cols()
        val hsv = Mat().also { Imgproc.cvtColor(bgr, it, Imgproc.COLOR_BGR2HSV) }
        val m = Mat().also { Core.inRange(hsv, Scalar(12.0, 30.0, 200.0), Scalar(40.0, 200.0, 255.0), it) }
        val zone = Mat.zeros(h, w, CvType.CV_8U)
        Imgproc.circle(zone, Point(w / 2.0, h / 2.0), (min(w, h) * 0.28).toInt(), Scalar(255.0), -1)
        Core.bitwise_and(m, zone, m)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
        val labels = Mat(); val stats = Mat(); val cent = Mat()
        val n = Imgproc.connectedComponentsWithStats(m, labels, stats, cent)
        if (n < 2) return null
        fun st(i: Int, c: Int) = stats.get(i, c)[0].toInt()
        var big = 1
        for (i in 2 until n) if (st(i, Imgproc.CC_STAT_AREA) > st(big, Imgproc.CC_STAT_AREA)) big = i
        if (st(big, Imgproc.CC_STAT_AREA) < 20) return null
        var x0 = st(big, 0); var y0 = st(big, 1)
        var x1 = x0 + st(big, 2); var y1 = y0 + st(big, 3)
        val bc = cent.get(big, 0)[0] to cent.get(big, 1)[0]
        for (i in 1 until n) {   // 화살표가 두 조각으로 보일 때 붙이기
            if (i == big || st(i, Imgproc.CC_STAT_AREA) < 8) continue
            if (hypot(cent.get(i, 0)[0] - bc.first, cent.get(i, 1)[0] - bc.second) < 16) {
                x0 = min(x0, st(i, 0)); y0 = min(y0, st(i, 1))
                x1 = max(x1, st(i, 0) + st(i, 2)); y1 = max(y1, st(i, 1) + st(i, 3))
            }
        }
        if (max(x1 - x0, y1 - y0) > min(w, h) * 0.3) return null
        return doubleArrayOf((x0 + x1) / 2.0, (y0 + y1) / 2.0)
    }

    /** 게임 미니맵 지도 원의 반지름 (월드 px). 화면 해상도가 달라도 미니맵이 보여 주는 범위는 같음 */
    private const val MAP_R_WORLD = 111.0

    /** 찾은 미니맵 영역과 그때 축척(월드 px / 미니맵 px) */
    class FoundMinimap(val rect: Rect, val scale: Double, val inliers: Int, val ring: Double)

    fun findMinimap(screen: Mat, world: WorldMap): Rect? = findMinimapEx(screen, world)?.rect

    /**
     * 게임 화면 전체에서 미니맵(둥근 지도)을 자동으로 찾는다. 폰마다 해상도·노치·UI 크기가 달라도 되게
     * 1) 왼쪽 위에서 월드 지도와 맞는 자리를 찾고 (동그라미 후보 + 창 훑기)
     * 2) 그 축척으로 미니맵 크기를 계산한 뒤, 그 크기의 둥근 테두리로 정확한 가운데를 맞춘다.
     * 동그라미만 믿으면 미니맵을 품은 엉뚱한 큰 동그라미를 고르는 일이 많았음.
     */
    fun findMinimapEx(screen: Mat, world: WorldMap): FoundMinimap? {
        val W = screen.cols(); val H = screen.rows()
        val short = min(W, H)
        val rw = (W * 0.42).toInt(); val rh = (H * 0.55).toInt()
        val gray = Mat().also { Imgproc.cvtColor(screen.submat(0, rh, 0, rw), it, Imgproc.COLOR_BGR2GRAY) }
        val blur = Mat(); Imgproc.medianBlur(gray, blur, 5)
        val circles = Mat()
        Imgproc.HoughCircles(blur, circles, Imgproc.HOUGH_GRADIENT, 1.5, short * 0.05,
            120.0, 45.0, (short * 0.05).toInt(), (short * 0.22).toInt())
        val hits = ArrayList<Pair<Rect, Located>>()
        fun tryRect(x: Int, y: Int, side: Int, round: Boolean) {
            val x0 = x.coerceIn(0, W - 1); val y0 = y.coerceIn(0, H - 1)
            val r = Rect(x0, y0, min(side, W - x0), min(side, H - y0))
            if (min(r.width, r.height) < 40) return
            world.lastScale = null
            world.locate(screen.submat(r), round, minInliers = 9)?.let { hits.add(r to it) }
        }
        for (i in 0 until min(circles.cols(), 8)) {
            val c = circles.get(0, i) ?: continue
            val side = (c[2] * 2 / 0.92).roundToInt()
            tryRect((c[0] - side / 2.0).roundToInt(), (c[1] - side / 2.0).roundToInt(), side, true)
        }
        var best = refineBest(screen, gray, hits, world)
        if (best == null || best.ring < 120) {   // 동그라미로 안 되면 왼쪽 위를 창으로 훑음
            hits.clear()
            val side = (short * 0.3).toInt(); val step = (side * 0.5).toInt()
            var y = 0
            while (y <= short * 0.2) {
                var x = 0
                while (x <= W * 0.2) { tryRect(x, y, side, false); x += step }
                y += step
            }
            val b2 = refineBest(screen, gray, hits, world)
            if (b2 != null && (best == null || b2.ring > best.ring)) best = b2
        }
        world.lastScale = null
        listOf(gray, blur, circles).forEach { it.release() }
        return best
    }

    private fun refineBest(screen: Mat, gray: Mat, hits: List<Pair<Rect, Located>>, world: WorldMap): FoundMinimap? {
        var best: FoundMinimap? = null
        for ((r, loc) in hits.sortedByDescending { it.second.inliers }.take(4)) {
            val f = refineMinimap(screen, gray, r, loc, world) ?: continue
            if (best == null || f.ring > best.ring) best = f
            if (f.ring >= 120) break
        }
        return best
    }

    /** 지도와 맞은 자리(r) 근처에서 미니맵의 정확한 가운데와 크기 */
    private fun refineMinimap(screen: Mat, gray: Mat, r: Rect, loc: Located, world: WorldMap): FoundMinimap? {
        val R = MAP_R_WORLD / loc.scale
        if (R < 25 || R > min(screen.cols(), screen.rows()) * 0.3) return null
        val pad = (R * 0.6).toInt()
        val x0 = max(0, r.x - pad); val y0 = max(0, r.y - pad)
        val x1 = min(gray.cols(), r.x + r.width + pad); val y1 = min(gray.rows(), r.y + r.height + pad)
        if (x1 - x0 < 40 || y1 - y0 < 40) return null
        val g = ByteArray(gray.cols() * gray.rows()).also { gray.get(0, 0, it) }
        val gw = gray.cols(); val gh = gray.rows()
        /** 가운데 (cx,cy), 반지름 rr 둘레의 안팎 밝기 차이 (중간값: 일부만 가려져도 됨) */
        fun ring(cx: Double, cy: Double, rr: Double): Double {
            val d = max(1.5, rr * 0.025); val v = DoubleArray(60)
            for (a in 0 until 60) {
                val c = kotlin.math.cos(a * Math.PI / 30); val sn = kotlin.math.sin(a * Math.PI / 30)
                fun px(q: Double): Int {
                    val x = (cx + c * q).roundToInt(); val y = (cy + sn * q).roundToInt()
                    return if (x < 0 || y < 0 || x >= gw || y >= gh) -1 else g[y * gw + x].toInt() and 255
                }
                val i = px(rr - d); val o = px(rr + d)
                v[a] = if (i < 0 || o < 0) 0.0 else kotlin.math.abs(i - o).toDouble()
            }
            v.sort(); return v[24] + v[30] + v[36]
        }
        // 진짜 미니맵 테두리는 점수 130 이상, 다른 곳은 110 이하로 뚜렷이 갈림 → 근처를 촘촘히 훑어 제일 뚜렷한 원을 고름.
        // (화살표 색으로 찾으면 바닥이 밝을 때 섞여서 놓침)
        var bs = 0.0; var bx = 0.0; var by = 0.0; var br = R
        fun look(cx: Double, cy: Double, rr: Double) { val v = ring(cx, cy, rr); if (v > bs) { bs = v; bx = cx; by = cy; br = rr } }
        val st = max(1.0, R * 0.04)
        var cy = y0 + R * 0.5
        while (cy < y1 - R * 0.5) {
            var cx = x0 + R * 0.5
            while (cx < x1 - R * 0.5) { for (k in -2..3) look(cx, cy, R * (1 + 0.03 * k)); cx += st }
            cy += st
        }
        val fx = bx; val fy = by; val fr = br; val f = max(0.5, R * 0.01)
        for (i in -4..4) for (j in -4..4) for (k in -2..2) look(fx + i * f, fy + j * f, fr + k * f)
        if (bs < 60) return null
        val side = (R * 2 / 0.92).roundToInt()
        val q = Rect((bx - side / 2.0).roundToInt().coerceAtLeast(0), (by - side / 2.0).roundToInt().coerceAtLeast(0), side, side)
        if (q.x + q.width > screen.cols() || q.y + q.height > screen.rows()) return null
        val mini = screen.submat(q)
        // 테두리가 흐리면 가운데에 화살표도 있어야 함
        if (bs < 120 && findArrow(mini)?.let { hypot(it[0] - side / 2.0, it[1] - side / 2.0) < R * 0.15 } != true) return null
        world.lastScale = null
        val l = world.locate(mini, true, minInliers = 9) ?: return null
        if (kotlin.math.abs(l.scale / loc.scale - 1) > 0.1) return null   // 다른 곳과 우연히 맞은 것
        return FoundMinimap(q, l.scale, l.inliers, bs)
    }
}
