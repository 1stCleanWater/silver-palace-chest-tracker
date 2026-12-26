package st.core

import org.opencv.core.Mat
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** 지금 내 위치 (미니맵 한 장을 인식한 결과) */
class Position(
    val x: Double, val y: Double,
    val loc: Located,
    val cu: Double, val cv: Double,   // 미니맵 속 내 위치 (화살표 중심)
    val arrow: Boolean,
    val t: Long,
    val level: Int = 0,        // 0 = 지상, 1~ = 지하 층
    val area: Int? = null,     // 지하면 하수도 번호
    val levelSure: Boolean = true,   // 지하에서 층이 확실한지 (같은 방이 여러 층에 겹치면 false)
)

/**
 * 플랫폼과 상관없는 트래커 두뇌: 위치 찾기, 미니맵 아이콘으로 먹은 것 판단, 체크/되돌리기, 저장.
 * 안드로이드 서비스와 PC 프로그램이 같이 쓴다. 판단 기준은 PC 파이썬판(app.py)과 같다.
 */
class TrackerCore(
    val markers: List<Marker>,
    val world: WorldMap,
    val icons: MinimapIcons,
    state: SavedState,
    private val saveFn: (SavedState) -> Unit,
    private val logFn: (String) -> Unit = {},
) {
    val settings: Settings = state.settings
    /** 지하 위치 인식 (앱이 준비되면 채움) */
    @Volatile var sewer: SewerMatcher? = null
    private var groundFails = 0
    /** 마지막으로 지상에서 찾은 위치 */
    @Volatile private var lastGround: Position? = null
    private var lastFullSewer = 0L
    /** 큰 지도에서 읽은 지하 층 (지하 미니맵만으로는 층을 못 가름). 지상으로 나오면 지움 */
    @Volatile var underFloor: Int? = null
    @Volatile private var underArea: Int? = null

    /** 큰 지도에서 층을 읽었을 때 */
    /** 위치를 놓쳤을 때(큰 지도를 닫은 직후 등) 바로 전체에서 다시 찾게 함 */
    fun relocateNow() { groundFails = 3; lastFullSewer = 0 }

    fun setUnderFloor(f: Int) {
        underFloor = f; underArea = pos?.area
        pos?.let { p -> if (p.level > 0) pos = Position(p.x, p.y, p.loc, p.cu, p.cv, p.arrow, p.t, f, p.area, true) }
    }

    /** 지하 미니맵 축척 (월드 px / 미니맵 px) */
    private fun underWpm(mini: Mat) = settings.mmScale?.let { it * SewerMatcher.UNDER_RATIO }
        ?: (SewerMatcher.DEFAULT_WPM_175 * 175.0 / mini.cols())

    /** 지하에 있던 중: 그 하수도 근처에서 찾고, 못 찾으면(지상으로 나왔을 수도) null */
    private fun underground(mini: Mat, prev: Position): SewerMatcher.Hit? {
        val s = sewer ?: return null
        val h = s.locate(mini, underWpm(mini), Triple(prev.area ?: return null, prev.x, prev.y), prev.level) ?: return null
        if (h.score >= 0.72) return h
        // 넓은 방처럼 벽이 적은 곳은 점수가 낮게 나옴 → 직전 위치 바로 옆이면 0.62까지 믿음
        if (h.score < 0.62) return null
        val w = h.loc.toWorld(mini.cols() / 2.0, mini.rows() / 2.0)
        return h.takeIf { hypot(w[0] - prev.x, w[1] - prev.y) < 40 }
    }
    private val lock = Any()
    private val foundSet = LinkedHashSet(state.found)
    val found: Set<Long> get() = synchronized(lock) { foundSet.toSet() }
    private val undoStack = ArrayDeque<Pair<Boolean, List<Long>>>()   // (자동 체크인가, ids)
    private val miss = HashMap<Long, Int>()
    private val seenAgain = HashMap<Long, Int>()
    private val healedAt = HashMap<Long, Long>()
    val byId = markers.associateBy { it.id }

    @Volatile var pos: Position? = null; private set
    @Volatile var pausedUntil = 0L        // 큰 지도가 열려 있는 동안 등 판단 멈춤

    /** 화면에 알릴 것: 체크 바뀜(id, on, how), 짧은 알림 */
    var onMark: (List<Long>, Boolean, String) -> Unit = { _, _, _ -> }
    var onToast: (String) -> Unit = {}

    val chestTotal get() = markers.count { it.k in settings.autoKinds }
    val chestFound get() = synchronized(lock) { foundSet.count { byId[it]?.k in settings.autoKinds } }

    fun save() = saveFn(SavedState(found.toList(), settings))

    // ---------- 체크 ----------
    fun mark(id: Long, on: Boolean, how: String, why: String = "") {
        logFn("${if (on) "체크" else "해제"}  id=$id  방법=$how  $why")
        synchronized(lock) {
            if (on) { if (!foundSet.add(id)) return; undoStack.addLast((how == "minimap" || how == "pickup") to listOf(id)) }
            else if (!foundSet.remove(id)) return
        }
        save()
        onMark(listOf(id), on, how)
    }

    fun markMany(ids: List<Long>, how: String = "area"): List<Long> {
        val new = synchronized(lock) {
            val n = ids.distinct().filter { it !in foundSet }
            if (n.isEmpty()) return emptyList()
            foundSet.addAll(n); undoStack.addLast(false to n); n
        }
        logFn("범위 체크  ${new.size}개  방법=$how")
        save()
        onMark(new, true, how)
        return new
    }

    fun toggle(id: Long) = mark(id, id !in found, "click")

    /** 자동 체크를 되돌린 곳은 이번 실행 동안 다시 자동 체크하지 않음 (아이콘이 계속 안 보여 곧바로 또 체크되니까) */
    private val autoBlocked: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val noAutoSet: Set<Long> by lazy { settings.noAuto.toSet() }

    /** auto=false: 직접 한 체크(클릭·F8·범위)만, auto=true: 자동 체크(미니맵)만 되돌림 */
    fun undo(auto: Boolean = false): Int {
        val last = synchronized(lock) {
            val i = undoStack.indices.reversed().firstOrNull { i ->
                undoStack[i].first == auto && undoStack[i].second.any { id -> id in foundSet }
            } ?: return@synchronized null
            val e = undoStack.removeAt(i).second.filter { id -> id in foundSet }
            foundSet.removeAll(e.toSet())
            if (auto) autoBlocked.addAll(e)
            e
        } ?: run { onToast(if (auto) "되돌릴 자동 체크가 없어요" else "되돌릴 직접 체크가 없어요"); return 0 }
        logFn("되돌리기${if (auto) "(자동)" else ""}  ${last.size}개")
        save()
        onMark(last, false, "undo")
        onToast(when {
            auto -> "자동 체크를 취소했어요 (이 점은 다시 자동 체크 안 함)"
            last.size == 1 -> "체크를 취소했어요"
            else -> "범위 체크 ${last.size}개를 취소했어요"
        })
        return last.size
    }

    fun nearest(x: Double, y: Double, radius: Double, kinds: Collection<String>): Marker? =
        markers.filter { it.key in kinds && it.id !in found && onMyLevel(it) }
            .minByOrNull { hypot(it.x - x, it.y - y) }
            ?.takeIf { hypot(it.x - x, it.y - y) <= radius }

    /** 단축키/버튼: 내 위치에서 가장 가까운 안 먹은 것 체크 */
    fun checkNearest(): Marker? {
        val p = pos ?: run { onToast("위치를 아직 못 찾았어요"); return null }
        val kinds = areaKinds()
        val m = nearest(p.x, p.y, settings.manualRadius, kinds)
            ?: run { onToast("근처에 체크할 게 없어요"); return null }
        mark(m.id, true, "manual")
        onToast("${GameData.nameOf(m)} 체크")
        return m
    }

    /** 지금 있는 층(지상/지하)의 표시인가. 위치를 모르면 지상으로 봄 */
    fun onMyLevel(m: Marker): Boolean {
        val p = pos
        return if (p == null || p.level == 0) !m.underground else m.a == p.area
    }

    fun areaKinds() = settings.showKinds.filter { GameData.KIND_BY_KEY[it]?.checkable == true }.toSet()

    /**
     * 미니맵 영역을 새로 찾았을 때 부름. 저장된 축척은 '그때 화면' 기준이라, 해상도가 바뀌었거나 (폰 화질 설정, 폴드 펼침)
     * 예전에 잘못 잡힌 값이면 맞는 위치도 계속 버리게 됨 → 새로 찾은 영역의 축척으로 바꿈
     */
    fun minimapFound(scale: Double) { settings.mmScale = scale }

    // ---------- 위치 ----------
    /** 미니맵 한 장 → 내 위치. 미니맵이 가려졌거나(큰 지도·메뉴) 확실하지 않으면 null */
    fun locate(mini: Mat, round: Boolean = true): Position? {
        val prev = pos
        val near = prev?.takeIf { System.currentTimeMillis() - it.t < 10_000 }?.let { doubleArrayOf(it.x, it.y) }
        // 미니맵 축척은 늘 거의 같다. 크게 다르면 미니맵 자리에 다른 화면이 떠 있는 것
        val exp = settings.mmScale
        // 지하에선 잠깐 놓쳐도 1분까지는 지하로 보고 그 근처에서 찾음
        val wasUnder = prev != null && prev.level > 0 && System.currentTimeMillis() - prev.t < 60_000
        // 지하에 있던 중이면 지하부터 (지상 지도에서 엉뚱하게 맞는 걸 막음)
        var hit: SewerMatcher.Hit? = if (wasUnder) underground(mini, prev!!) else null
        var found = if (hit != null) hit.loc else
            world.locate(mini, round, near)?.takeIf { exp == null || abs(it.scale / exp - 1) <= 0.12 }
        if (found == null) {
            groundFails++
            // 지상에서 몇 번 연속 못 찾으면 지하 전체에서 찾아봄 (느려서 3초에 한 번)
            val now = System.currentTimeMillis()
            if (sewer != null && groundFails >= 3 && now - lastFullSewer > 3000) {
                lastFullSewer = now
                // 지하에 있다가 놓쳤으면 그 하수도 전체에서, 아니면 지하로 들어가기 직전 지상 위치 근처의 하수도에서만 찾음
                val g = lastGround?.takeIf { now - it.t < 180_000 }?.let { listOf(it.x, it.y) } ?: settings.lastGround
                val areas = if (wasUnder && prev!!.area != null) setOf(prev.area!!)
                    else g?.takeIf { it.size == 2 }?.let { gp -> Sewers.AREAS.filter { it.near(gp[0], gp[1], 300.0) }.map { it.id }.toSet() }
                hit = if (areas != null && areas.isEmpty()) null
                    else sewer!!.locate(mini, underWpm(mini), null, underFloor, areas)?.takeIf { it.score >= (if (wasUnder) 0.7 else 0.8) }
                // 지상에서 막 내려간 거면, 내려간 자리(마지막 지상 위치) 바로 근처여야 함 (전투·메뉴로 미니맵이 이상할 때 엉뚱하게 지하로 잡히는 것 막기)
                if (hit != null && !wasUnder) {
                    val hw = hit!!.loc.toWorld(mini.cols() / 2.0, mini.rows() / 2.0)
                    if (g == null || g.size != 2 || hypot(hw[0] - g[0], hw[1] - g[1]) > 400) hit = null
                }
                found = hit?.loc
            }
        } else if (hit == null) groundFails = 0
        val loc = found ?: return null
        if (hit != null) {
            if (underArea != null && underArea != hit.area.id) underFloor = null
            val f = underFloor
            // 내 화살표 (지상과 같은 모양). 상자 판단은 화살표가 보일 때만 함
            val ar = MiniVision.findArrow(mini)
            val cu = ar?.get(0) ?: (mini.cols() / 2.0)
            val cv = ar?.get(1) ?: (mini.rows() / 2.0)
            val w = loc.toWorld(cu, cv)
            // 층은 큰 지도에서 읽은 걸 씀. 모르면 직전 층(없으면 1층)으로 두고 "층 불확실"
            val lv = f ?: prev?.level?.takeIf { it > 0 } ?: 1
            val p = Position(w[0], w[1], loc, cu, cv, ar != null, System.currentTimeMillis(),
                lv, hit.area.id, f != null)
            pos = p
            return p
        }
        underFloor = null; underArea = null
        if (loc.inliers >= 40 && (exp == null || abs(loc.scale / exp - 1) < 0.05)) {
            settings.mmScale = if (exp == null) loc.scale else exp * 0.95 + loc.scale * 0.05
        }
        val a = MiniVision.findArrow(mini)
        val cu = a?.get(0) ?: (mini.cols() / 2.0)
        val cv = a?.get(1) ?: (mini.rows() / 2.0)
        val w = loc.toWorld(cu, cv)
        if (near != null && hypot(w[0] - near[0], w[1] - near[1]) > 500 && loc.inliers < 25) return null
        val p = Position(w[0], w[1], loc, cu, cv, a != null, System.currentTimeMillis())
        pos = p
        lastGround = p
        settings.lastGround = listOf(p.x, p.y)
        return p
    }

    // ---------- 미니맵 아이콘으로 먹은 것 판단 ----------
    fun thr(m: Marker): Double {
        val base = settings.iconThreshold.coerceIn(0.62, 0.85)
        return if (m.k == "lost-package") base - 0.10 else base
    }

    private fun healThr(m: Marker) = if (m.k == "lost-package") 0.75 else 0.85

    /** 가까이 가면 범위 원으로 바뀌는 종류 */
    private val AREA_KINDS = setOf("lost-package", "puzzle")

    /**
     * 미니 퀴즈는 미니맵에 아이콘이 안 뜨는 것(잠긴 상자 등)도 있고, 멀리선 안 뜨기도 해서
     * '아이콘 없음'만으로는 푼 건지 알 수 없음 → 이번에 켠 뒤 그 자리에서 아이콘을 실제로 본 점만 자동 체크
     */
    private val NEED_SIGHT = setOf("puzzle")
    private val sighted: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    class IconSeen(val m: Marker, val u: Double, val v: Double, val score: Double)

    /** 지금 미니맵에 보여야 할 표시들과 아이콘 일치도 */
    fun iconView(p: Position, mini: Mat, anyFloor: Boolean = false): List<IconSeen> {
        val h = mini.rows(); val w = mini.cols()
        val R = min(w, h) / 2.0 * settings.iconZone
        val inner = min(w, h) * 0.13                 // 가운데 내 화살표에 가려지는 곳
        val worldR = R * p.loc.scale
        val slack = min(15.0, 4 + 8 / maxOf(p.loc.scale, 0.05)).toInt()
        val out = ArrayList<IconSeen>()
        for (m in markers) {
            if (m.key !in settings.showKinds || !icons.knows(m.k) || m.manual) continue
            if (m.k == "chest" && m.s == "festive") continue   // 하늘 상자(축제)는 미니맵으로 판단 안 함
            // 지상에선 지상 것만, 지하에선 그 하수도 것만 판단 (지하 미니맵엔 층 상관없이 다 뜸)
            if (m.underground != (p.level > 0)) continue
            if (p.level > 0 && m.a != p.area) continue
            if (abs(m.x - p.x) > worldR || abs(m.y - p.y) > worldR) continue
            val uv = p.loc.toMini(m.x, m.y)
            val d = hypot(uv[0] - p.cu, uv[1] - p.cv)
            if (d < inner || d > R) continue
            val sc = icons.present(mini, uv[0], uv[1], slack, m.k) ?: continue
            out.add(IconSeen(m, uv[0], uv[1], sc))
        }
        return out
    }

    fun scanIcons(p: Position, mini: Mat) {
        if (!settings.iconScan || !icons.hasAny || p.loc.inliers < 20) return
        if (System.currentTimeMillis() < pausedUntil) return
        if (!p.arrow) return   // 내 화살표가 안 보이면 미니맵이 제대로 안 보이는 것
        val view = iconView(p, mini)
        val fnd = found
        // 체크돼 있는데 아이콘이 또렷이 보이면 = 안 먹은 것 → 체크 풀기
        for (s in view) {
            if (s.m.id !in fnd) continue
            // 퀴즈는 푼 뒤에도 비슷한 파란 마름모(의뢰 표시 등)가 떠서 '아이콘 보임'이 잘못 나옴 → 퀴즈는 체크를 풀지 않음
            if (s.m.k == "puzzle") continue
            val exact = icons.present(mini, s.u, s.v, 4, s.m.k) ?: 0.0
            if (s.score >= healThr(s.m) && exact >= healThr(s.m)) {
                val n = (seenAgain[s.m.id] ?: 0) + 1
                seenAgain[s.m.id] = n
                if (n >= 3) {
                    seenAgain.remove(s.m.id); miss.remove(s.m.id)
                    healedAt[s.m.id] = System.currentTimeMillis()
                    mark(s.m.id, false, "minimap", "아이콘 보임 점수=%.2f".format(s.score))
                    onToast("미니맵에 아이콘이 보여서 체크를 풀었어요")
                }
            } else seenAgain.remove(s.m.id)
        }
        val todo = view.filter { it.m.id !in fnd }
        // 실제 미니맵에서 아이콘을 한 번이라도 본 종류. 미니 퀴즈는 실제 게임 캡처로 이미 확인한 색 판단이라 처음부터 믿음
        val seen = (settings.iconKindsOk + "puzzle").toMutableSet()
        var changed = false
        for (s in todo) if (s.score >= thr(s.m) && seen.add(s.m.k)) changed = true
        if (changed) { settings.iconKindsOk = seen.sorted(); save() }
        // 분실 소포는 가까이 가면 아이콘 대신 금색 범위 원이 떠서 아이콘이 '없어진' 것처럼 보임 → 범위 원 안은 판단 안 함
        val area = if (todo.any { it.m.k in AREA_KINDS && it.score < thr(it.m) }) MiniVision.findGoldArea(mini) else null
        for (s in todo) {
            if (s.m.id in autoBlocked || s.m.id in noAutoSet) continue
            if (s.m.k !in seen) continue   // 그 종류 아이콘을 한 번도 못 봤으면 캡처가 잘못됐을 수 있으니 체크 안 함
            if (area != null && s.m.k in AREA_KINDS && hypot(s.u - area[0], s.v - area[1]) < area[2] * 1.4) {
                miss[s.m.id] = 0; continue
            }
            if (s.score >= thr(s.m)) { miss[s.m.id] = 0; sighted.add(s.m.id) }
            else if (s.m.k in NEED_SIGHT && s.m.id !in sighted) continue
            else {
                val n = (miss[s.m.id] ?: 0) + 1
                miss[s.m.id] = n
                // 지하는 위치가 조금씩 흔들려서 더 여러 번 확인. 방금 '아이콘 보임'으로 풀린 점은 훨씬 더 오래 확인
                var need = settings.iconMisses.coerceIn(2, 8)
                if (p.level > 0) need *= 2
                if ((healedAt[s.m.id] ?: 0L) > System.currentTimeMillis() - 180_000) need *= 4
                if (n >= need) {
                    miss.remove(s.m.id)
                    mark(s.m.id, true, "minimap",
                        "아이콘 없음 점수=%.2f 위치=(%.0f,%.0f) 신뢰도=%d".format(s.score, p.x, p.y, p.loc.inliers))
                }
            }
        }
    }

    private var floorVotes = 0
    private var floorVote = 0

    /** 층을 모를 때: 미니맵에 또렷이 보이는 아이콘이 어느 층 표시인지로 층을 정함.
     *  (다른 층 표시는 미니맵에 안 뜨니까, 보이는 아이콘 = 지금 층) */
    private fun guessFloor(p: Position, mini: Mat) {
        val all = iconView(p, mini, anyFloor = true).filter { it.m.f != null }
        val floors = HashSet<Int>()
        for (s in all) {
            if (s.score < thr(s.m)) continue
            val exact = icons.present(mini, s.u, s.v, 4, s.m.k) ?: 0.0
            if (exact < thr(s.m)) continue
            // 다른 층 표시가 거의 같은 자리에 있으면 어느 층인지 모름
            val clash = all.any { o -> o.m.f != s.m.f && hypot(o.u - s.u, o.v - s.v) < 10 }
            if (!clash) floors.add(s.m.f!!)
        }
        if (floors.size != 1) return
        val f = floors.first()
        if (f == floorVote) floorVotes++ else { floorVote = f; floorVotes = 1 }
        if (floorVotes >= 3) {
            floorVotes = 0
            setUnderFloor(f)
            logFn("층 정함: 지하 ${f}층 (미니맵에 그 층 표시가 보임)")
            onToast("지하 ${f}층으로 맞췄어요")
        }
    }

    /** 미니맵 한 장 처리: 위치 찾고, 감지 중이면 아이콘 판단까지 */
    fun step(mini: Mat, round: Boolean = true): Position? {
        val p = locate(mini, round) ?: return null
        if (settings.running) scanIcons(p, mini)
        return p
    }
}
