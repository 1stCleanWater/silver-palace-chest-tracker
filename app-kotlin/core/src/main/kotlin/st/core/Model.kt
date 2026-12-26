package st.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 지도 위 표시 하나 (loreden 데이터 그대로). x, y = 월드 지도(6144x4096) 픽셀 */
@Serializable
data class Marker(
    val id: Long,
    val k: String,
    val s: String? = null,
    val x: Double,
    val y: Double,
    val nm: String? = null,
    val cd: String? = null,   // 비밀번호 퀴즈(금고·잠긴 상자)의 비밀번호
    val a: Int? = null,       // 지하(하수도) 표시면 하수도 번호
    val f: Int? = null,       // 하수도 층
    val man: Int? = null,     // 1 = 미니맵 자동 체크 안 함 (실버팰리스 맵스에서 가져온 것: 인스턴스·실내 등 미니맵에 안 뜨는 자리가 섞여 있음)
) {
    val manual: Boolean get() = man == 1
    val underground: Boolean get() = a != null
    /** 표시 종류 키. 전투·탐험·의뢰·출몰 구역은 세부 종류까지 나눠서 켜고 끔 */
    val key: String get() = if (s != null && k in GameData.SPLIT) "$k:$s" else k
}

/** 지도 표시 종류. color = ARGB, square = 네모 모양, checkable = 체크 가능한 것(이동 장소는 아님) */
/** 지도 점 모양. 그룹마다 모양을 달리해서 색만으로 헷갈리지 않게 */
enum class Shape { CIRCLE, DIAMOND, TRIANGLE, ROUND, SQUARE }

data class Kind(val key: String, val name: String, val group: String, val color: Long,
                val square: Boolean = false, val checkable: Boolean = true, val glyph: String = "") {
    /** 그룹별 모양: 보물·수집 동그라미, 전투 마름모, 적 세모, 탐사 둥근 네모, 이동 네모 */
    val shape: Shape get() = when (group) {
        "전투" -> Shape.DIAMOND; "적" -> Shape.TRIANGLE; "탐사" -> Shape.ROUND; "이동" -> Shape.SQUARE
        else -> if (square) Shape.SQUARE else Shape.CIRCLE
    }
    /** 점 안 글자 색 (밝은 바탕이면 검정) */
    val glyphDark: Boolean get() {
        val r = (color shr 16) and 0xFF; val g = (color shr 8) and 0xFF; val b = color and 0xFF
        return 0.299 * r + 0.587 * g + 0.114 * b > 170
    }
}

/** 설정. PC판 state.json 의 settings 와 같은 이름을 쓴다 */
@Serializable
data class Settings(
    var autoKinds: List<String> = listOf("chest"),
    var showKinds: List<String> = listOf("chest", "lost-package", "collectible", "document", "teleporter", "stairs", "entrance", "waterway", "fight:adversary"),
    var running: Boolean = true,
    var iconScan: Boolean = true,
    var iconThreshold: Double = 0.72,
    var iconMisses: Int = 3,
    var iconZone: Double = 0.8,
    var iconKindsOk: List<String> = emptyList(),
    var noAuto: List<Long> = emptyList(),   // 미니맵 자동 체크를 하지 않을 표시 (직접 체크만)
    var mmScale: Double? = null,
    var manualRadius: Double = 250.0,
    var hideFound: Boolean = true,
    var miniView: Boolean = true,
    var miniMul: Double = 1.0,
    /** 마지막으로 지상에서 찾은 위치 (x, y). 지하에서 트래커를 켰을 때 어느 하수도인지 고르는 데 씀 */
    var lastGround: List<Double>? = null,
)

@Serializable
data class SavedState(
    val found: List<Long> = emptyList(),
    val settings: Settings = Settings(),
)

object GameData {
    const val COLS = 12
    const val ROWS = 8
    const val TILE = 512
    const val SITE = "https://loreden.org"
    const val UA = "Mozilla/5.0 silver-tracker"
    val CHEST_ICONS = listOf("chest_basic", "chest_fine", "chest_luxury", "chest_festive")
    fun tileUrl(x: Int, y: Int) = "$SITE/sp-map/tiles/silvernia/4/${x}_${y}.webp"
    fun dataUrl(name: String) = "$SITE/sp-map/silvernia.$name.json"
    fun iconUrl(name: String) =
        "https://raiderking.com/wp-content/uploads/2026/12/silver-palace-map-icons/pin-$name.png"

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

    /** 세부 종류(s)까지 나눠서 보는 종류 */
    val SPLIT = setOf("fight", "task", "enemy-area", "quest")
    /** 받아야 하는 데이터 파일 */
    val DATA_FILES = listOf("loot", "move", "explore", "enemy")
    // 파일마다 id 가 겹칠 수 있어 새로 넣은 파일은 id 앞자리를 띄움 (loot·move 는 예전 기록 그대로)
    private val ID_OFFSET = mapOf("explore" to 10_000_000_000L, "enemy" to 20_000_000_000L, "sewer" to 30_000_000_000L)
    /** 앱에 같이 넣은 지하(하수도) 표시 파일 (loreden /sp-map/sewers/markers-*.json, 좌표는 지상 지도 기준) */
    const val SEWER_FILE = "sewer"
    val SEWER_NAMES = mapOf(1 to "센터 원탑 하수도", 2 to "교회 남쪽 구역 하수도", 3 to "교회 북쪽 구역 하수도", 4 to "메도우구 하수도")

    /** files: 파일 이름 → 내용. 없는 파일은 건너뜀 */
    fun parseMarkers(files: Map<String, String>): List<Marker> {
        val known = KINDS.associateBy { it.key }
        val out = ArrayList<Marker>()
        for ((name, text) in files) {
            val off = ID_OFFSET[name] ?: 0L
            for (m in json.decodeFromString<List<Marker>>(text)) {
                val mm = if (off != 0L) m.copy(id = m.id + off) else m
                if (mm.key in known) out += mm
            }
        }
        return out
    }

    fun parseMarkers(loot: String, move: String): List<Marker> = parseMarkers(mapOf("loot" to loot, "move" to move))

    val KINDS = listOf(
        Kind("chest", "보물상자", "보물·수집", 0xFFE8B54A, glyph = "상"),
        Kind("lost-package", "분실 소포", "보물·수집", 0xFFC98A5A, glyph = "포"),
        Kind("collectible", "수집품", "보물·수집", 0xFFB67EE8, glyph = "수"),
        Kind("document", "문서", "보물·수집", 0xFF5CC6D8, glyph = "문"),
        Kind("crate", "필드 상자(온스)", "보물·수집", 0xFF8F949E, glyph = "온"),
        Kind("fight:adversary", "강적과 대결하기", "전투", 0xFFE5484D, glyph = "강"),
        Kind("fight:clearance", "위험 구역 정리", "전투", 0xFFE07A5F, glyph = "위"),
        Kind("fight:hostages", "인질 구출", "전투", 0xFFF2A65A, glyph = "인"),
        Kind("fight:patrol", "위기 해결", "전투", 0xFFD9822B, glyph = "기"),
        Kind("fight:response", "특무 대책", "전투", 0xFFC2410C, glyph = "특"),
        Kind("fight:zone", "전투 구역", "전투", 0xFFB45309, glyph = "구"),
        Kind("fight", "기타 전투", "전투", 0xFFA16207, glyph = "투"),
        Kind("boss", "침식의 파도", "적", 0xFF9F1239, square = true, glyph = "파"),
        Kind("enemy-area:werewolves", "늑대인간 출몰 구역", "적", 0xFF7C3AED, glyph = "늑"),
        Kind("enemy-area:wax", "밀랍 괴물 출몰 구역", "적", 0xFFA855F7, glyph = "밀"),
        Kind("enemy-area:witch", "마녀 출몰 구역", "적", 0xFFC026D3, glyph = "마"),
        Kind("puzzle", "미니 퀴즈", "탐사", 0xFF22C55E, glyph = "퀴"),
        Kind("task:voltacell", "폭주한 전류세포 포획", "탐사", 0xFF84CC16, glyph = "세"),
        Kind("task:feline", "가출한 고양이", "탐사", 0xFF65A30D, glyph = "고"),
        Kind("task:nightmare", "악몽 군체", "탐사", 0xFF4D7C0F, glyph = "악"),
        Kind("task:equestrian", "승마", "탐사", 0xFFA3E635, glyph = "승"),
        Kind("quest:main", "의뢰(메인)", "탐사", 0xFFFACC15, glyph = "메"),
        Kind("quest:side", "의뢰(서브)", "탐사", 0xFFFDE68A, glyph = "서"),
        Kind("quest:step", "의뢰 단계", "탐사", 0xFFD6D3D1, glyph = "단"),
        Kind("gossip", "항간의 소문", "탐사", 0xFFF9A8D4, glyph = "말"),
        Kind("mailbox", "우체통", "탐사", 0xFFF472B6, glyph = "우"),
        Kind("duct", "통풍구", "탐사", 0xFF94A3B8, glyph = "통"),
        Kind("teleporter", "텔레포터", "이동", 0xFF2F78FF, square = true, checkable = false, glyph = "텔"),
        Kind("stairs", "계단 (지하)", "이동", 0xFF9AA3B5, square = true, checkable = false, glyph = "계"),
        Kind("entrance", "지하 입구", "이동", 0xFF818CF8, square = true, checkable = false, glyph = "입"),
        Kind("waterway", "상승 수로", "이동", 0xFF93C5FD, square = true, checkable = false, glyph = "수"),
        Kind("dungeon", "던전", "이동", 0xFF1D4ED8, square = true, checkable = false, glyph = "던"),
        Kind("landmark", "랜드마크", "이동", 0xFF60A5FA, square = true, checkable = false, glyph = "랜"),
        Kind("sewer-entry", "하수도 출입구", "이동", 0xFF0EA5E9, square = true, checkable = false, glyph = "하"),
        Kind("place", "장소", "이동", 0xFF38BDF8, square = true, checkable = false, glyph = "장"),
    )
    val KIND_BY_KEY = KINDS.associateBy { it.key }
    val KIND_NAMES = KINDS.associate { it.key to it.name }
    fun kindOf(m: Marker) = KIND_BY_KEY[m.key]
    /** 미니 퀴즈 세부 종류: 이름, 점 글자 (loreden 지도와 같은 이름) */
    val PUZZLES = mapOf(
        "maze" to ("벽 위의 게임" to "벽"),
        "grid" to ("고장난 전력망 차단" to "전"),
        "streetscape" to ("거리 풍경 재현" to "거"),
        "ruins" to ("유적 복원" to "유"),
        "spinotrode" to ("극추 재가동" to "극"),
        "lighting" to ("고장난 조명 교정" to "조"),
        "gate" to ("전동문 잠금 해제" to "문"),
        "code" to ("탐문의 잠긴 상자" to "비"),
    )
    fun nameOf(m: Marker) = when {
        m.s == "safe" -> "도전자의 금고"
        m.k == "chest" && m.s == "small" -> "일반 보물상자"
        m.k == "chest" && m.s == "medium" -> "정교한 보물상자"
        m.k == "chest" && m.s == "large" -> "진귀한 보물상자"
        m.k == "chest" && m.s == "festive" -> "축제 보물상자 (하늘 상자)"
        m.k == "puzzle" && m.s in PUZZLES -> "미니 퀴즈 · " + PUZZLES.getValue(m.s!!).first
        else -> KIND_NAMES[m.key] ?: m.k
    }
    /** 마우스 올리면 보여 줄 글: 종류 · 이름 · 비밀번호 */
    /** 유튜브 검색어: 게임 이름 + 장소 + 종류 (+ 이름) */
    fun searchQuery(m: Marker): String {
        val place = m.a?.let { (SEWER_NAMES[it] ?: "하수도") + (m.f?.let { f -> " 지하 ${f}층" } ?: " 지하") } ?: ""
        val name = m.nm?.takeIf { it.isNotBlank() && m.k != "stairs" } ?: nameOf(m)
        return listOf("실버 팰리스", place, name, if (m.k == "puzzle") "공략" else "위치").filter { it.isNotBlank() }.joinToString(" ")
    }

    fun labelOf(m: Marker): String {
        val n = nameOf(m)
        return n + (m.nm?.takeIf { it.isNotBlank() && !n.endsWith(it) }?.let { " · $it" } ?: "") +
            (m.cd?.takeIf { it.isNotBlank() }?.let { " · 비밀번호 $it" } ?: "") +
            (m.a?.let { " · 지하 " + (SEWER_NAMES[it] ?: "하수도") + (m.f?.let { f -> " ${f}층" } ?: "") } ?: "")
    }
    /** 점 색. 금고는 주황, 축제 보물상자는 하늘색 */
    fun colorOf(m: Marker): Long? = when {
        m.s == "safe" -> 0xFFE0703F
        m.k == "chest" && m.s == "festive" -> 0xFF5CC8FF
        else -> null
    }
    /** 점 안 글자. 금고와 퀴즈 세부 종류는 따로 */
    fun glyphOf(m: Marker) = when {
        m.s == "safe" -> "금"
        m.k == "chest" && m.s == "festive" -> "축"
        m.k == "puzzle" && m.s in PUZZLES -> PUZZLES.getValue(m.s!!).second
        else -> KIND_BY_KEY[m.key]?.glyph ?: ""
    }
}

/** 범위 안의 체크 안 된 표시들 (PC판 area.py 와 같은 기준) */
fun idsInRect(markers: List<Marker>, x1: Double, y1: Double, x2: Double, y2: Double,
              kinds: Set<String>, found: Set<Long>): List<Long> {
    val l = minOf(x1, x2); val r = maxOf(x1, x2); val t = minOf(y1, y2); val b = maxOf(y1, y2)
    return markers.filter { it.key in kinds && it.id !in found && it.x in l..r && it.y in t..b }.map { it.id }
}
