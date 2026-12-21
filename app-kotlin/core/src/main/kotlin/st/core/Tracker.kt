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
    private val lock = Any()
    private val foundSet = LinkedHashSet(state.found)
    val found: Set<Long> get() = synchronized(lock) { foundSet.toSet() }
    private val undoStack = ArrayDeque<Pair<Boolean, List<Long>>>()   // (자동 체크인가, ids)
    private val miss = HashMap<Long, Int>()
    private val seenAgain = HashMap<Long, Int>()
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
        markers.filter { it.key in kinds && it.id !in found }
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

    fun areaKinds() = settings.showKinds.filter { GameData.KIND_BY_KEY[it]?.checkable == true }.toSet()

    // ---------- 위치 ----------
    /** 미니맵 한 장 → 내 위치. 미니맵이 가려졌거나(큰 지도·메뉴) 확실하지 않으면 null */
    fun locate(mini: Mat, round: Boolean = true): Position? {
        val prev = pos
        val near = prev?.takeIf { System.currentTimeMillis() - it.t < 10_000 }?.let { doubleArrayOf(it.x, it.y) }
        val loc = world.locate(mini, round, near) ?: return null
        // 미니맵 축척은 늘 거의 같다. 크게 다르면 미니맵 자리에 다른 화면이 떠 있는 것
        val exp = settings.mmScale
        if (exp != null && abs(loc.scale / exp - 1) > 0.12) return null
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

    class IconSeen(val m: Marker, val u: Double, val v: Double, val score: Double)

    /** 지금 미니맵에 보여야 할 표시들과 아이콘 일치도 */
    fun iconView(p: Position, mini: Mat): List<IconSeen> {
        val h = mini.rows(); val w = mini.cols()
        val R = min(w, h) / 2.0 * settings.iconZone
        val inner = min(w, h) * 0.13                 // 가운데 내 화살표에 가려지는 곳
        val worldR = R * p.loc.scale
        val slack = min(15.0, 4 + 8 / maxOf(p.loc.scale, 0.05)).toInt()
        val out = ArrayList<IconSeen>()
        for (m in markers) {
            if (m.key !in settings.showKinds || !icons.knows(m.k)) continue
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
            val exact = icons.present(mini, s.u, s.v, 4, s.m.k) ?: 0.0
            if (s.score >= healThr(s.m) && exact >= healThr(s.m)) {
                val n = (seenAgain[s.m.id] ?: 0) + 1
                seenAgain[s.m.id] = n
                if (n >= 3) {
                    seenAgain.remove(s.m.id); miss.remove(s.m.id)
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
            if (s.m.id in autoBlocked) continue
            if (s.m.k !in seen) continue   // 그 종류 아이콘을 한 번도 못 봤으면 캡처가 잘못됐을 수 있으니 체크 안 함
            if (area != null && s.m.k in AREA_KINDS && hypot(s.u - area[0], s.v - area[1]) < area[2] * 1.4) {
                miss[s.m.id] = 0; continue
            }
            if (s.score >= thr(s.m)) miss[s.m.id] = 0
            else {
                val n = (miss[s.m.id] ?: 0) + 1
                miss[s.m.id] = n
                if (n >= settings.iconMisses.coerceIn(2, 8)) {
                    miss.remove(s.m.id)
                    mark(s.m.id, true, "minimap",
                        "아이콘 없음 점수=%.2f 위치=(%.0f,%.0f) 신뢰도=%d".format(s.score, p.x, p.y, p.loc.inliers))
                }
            }
        }
    }

    /** 미니맵 한 장 처리: 위치 찾고, 감지 중이면 아이콘 판단까지 */
    fun step(mini: Mat, round: Boolean = true): Position? {
        val p = locate(mini, round) ?: return null
        if (settings.running) scanIcons(p, mini)
        return p
    }
}
