"""실버 팰리스 상자 트래커 — 플로팅 지도 + 자동 체크."""
import base64
import ctypes
import ctypes.wintypes
import json
import math
import queue
import subprocess
import sys
import threading
import time
import urllib.request
from pathlib import Path

try:
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
except Exception:
    pass

import cv2
import keyboard
import mss
import numpy as np

MSS = getattr(mss, "MSS", None) or mss.mss
import webview

from area import ids_in_rect
from vision import MinimapIcons, PickupDetector, WorldMap, find_arrow

TITLE = "실버팰리스 상자 트래커"
ROOT = Path(__file__).resolve().parent
WEB = ROOT / "web"
CACHE = WEB / "cache"          # 웹 창이 읽는 지도 타일/마커
DATA = ROOT / "data"           # 내 체크 기록, 설정, 알림 템플릿
SITE = "https://loreden.org"
COLS, ROWS, TILE = 12, 8, 512  # 줌 4 = 6144 x 4096

DEFAULTS = {
    "auto_kinds": ["chest"],
    "show_kinds": ["chest", "lost-package", "collectible", "document", "teleporter"],
    "round_minimap": True,
    "minimap": None,            # {"left","top","width","height"}
    "templates": [],            # [{"file","search"}]
    "threshold": 0.78,
    "auto_radius": 70,          # 알림 떴을 때 이 거리 안의 가장 가까운 것 체크 (지도 픽셀)
    "manual_radius": 250,       # 단축키 체크 범위
    "proximity": False,         # 알림 없이 가까이 가면 체크
    "prox_radius": 18,
    "loc_interval": 0.25,       # 미니맵 보는 간격(초). 말 타고 지나가도 놓치지 않게 짧게
    "opacity": 100,
    "running": False,
    "center_offset": [0.0, 0.0],  # 미니맵 영역 가운데와 실제 캐릭터 위치의 차이 (미니맵 픽셀)
    "icon_scan": True,
    "icons_verified": False,
    "icon_kinds_ok": [],        # 미니맵에서 아이콘을 실제로 본 종류 (본 뒤부터 그 종류를 체크)    # 미니맵에서 상자 아이콘을 한 번이라도 찾았는지 (다음 실행에도 기억)
    "hide_found": True,         # 지도에서 체크한 곳 숨기기
    "bigmap_overlay": True,
    "passthru": True,           # 트래커 창 클릭 통과 (게임하다 마우스가 가도 클릭이 게임으로 감). F12로 켜고 끔     # 게임 큰 지도(M) 위에 안 먹은 곳 점 표시          # 미니맵에 아이콘이 없는 상자 = 이미 먹은 상자로 체크
    "icon_files": [],           # 미니맵 상자 아이콘 캡처 파일들
    "icon_threshold": 0.72,
    "icon_misses": 3,           # 연속 몇 번 안 보여야 체크할지 (0.25초 x 3 = 0.75초)
    "icon_zone": 0.8,           # 미니맵 반지름의 몇 % 안쪽만 볼지 (가장자리는 잘려서 제외)
    "hotkeys": {"minimap": "f6", "template": "f7", "check": "f8", "undo": "f9", "toggle": "f10", "icon": "f11", "bigmap": "m", "passthru": "f12"},
}


def fetch(path):
    req = urllib.request.Request(SITE + path, headers={"User-Agent": "Mozilla/5.0 silver-tracker"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.read()


class Tracker:
    def __init__(self):
        DATA.mkdir(exist_ok=True)
        (CACHE / "tiles").mkdir(parents=True, exist_ok=True)
        self.state_file = DATA / "state.json"
        st = json.loads(self.state_file.read_text("utf-8")) if self.state_file.exists() else {}
        self.settings = {**json.loads(json.dumps(DEFAULTS)), **st.get("settings", {})}
        self.settings["hotkeys"] = {**DEFAULTS["hotkeys"], **self.settings.get("hotkeys", {})}
        if self.settings.get("loc_interval") == 0.5:   # 예전 기본값 → 새 기본값
            self.settings["loc_interval"] = DEFAULTS["loc_interval"]
        if not 2 <= self.settings.get("icon_misses", 3) <= 8:
            self.settings["icon_misses"] = DEFAULTS["icon_misses"]
        if not 0.62 <= self.settings.get("icon_threshold", 0.72) <= 0.85:
            self.settings["icon_threshold"] = DEFAULTS["icon_threshold"]
        if self.settings.get("icon_misses") == 4:
            self.settings["icon_misses"] = DEFAULTS["icon_misses"]
        self.found = set(st.get("found", []))
        self.undo = []
        self.markers = []
        self.window = None
        self.world = None
        self.detector = PickupDetector()
        self.detector.load(self.settings["templates"], DATA)
        self.icons = MinimapIcons()
        self.icons.load(self.settings["icon_files"], DATA)
        self.miss = {}            # 상자 id → 연속으로 아이콘이 안 보인 횟수
        self.icon_ok = False      # 이번 실행에서 아이콘을 한 번이라도 찾았는지 (못 찾으면 체크 안 함)
        self.jobs = queue.Queue()
        self.bm_active = False            # 큰 지도 인식 중인지
        self.bm_closed = 0.0              # 큰 지도가 닫힌 시각
        self.seen_again = {}              # 체크됐는데 아이콘이 또렷이 보인 횟수 (잘못 체크 되돌리기)
        self.bm_event = threading.Event()
        self.overlay = None               # 점 그리는 투명 창 (서브프로세스)
        self.pos = None          # dict(x, y, t, inliers)
        self.view_center = None
        self.status = "준비 중"
        self.lock = threading.RLock()
        self.last_score = 0.0

    # ---------- 저장 / 웹으로 보내기 ----------
    def save(self):
        with self.lock:
            data = {"found": sorted(self.found), "settings": self.settings}
        tmp = self.state_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1), "utf-8")
        tmp.replace(self.state_file)

    def push(self, **msg):
        if self.window:
            try:
                self.window.evaluate_js(f"window.onPush && onPush({json.dumps(msg, ensure_ascii=False)})")
            except Exception:
                pass

    def toast(self, text):
        self.push(type="toast", text=text)

    def set_status(self, text):
        self.status = text
        self.push(type="status", text=text)

    # ---------- 데이터 받기 ----------
    def ensure_data(self, force=False):
        need = [(f"/sp-map/tiles/silvernia/4/{x}_{y}.webp", CACHE / "tiles" / f"{x}_{y}.webp")
                for y in range(ROWS) for x in range(COLS)]
        need += [(f"/sp-map/silvernia.{n}.json", CACHE / f"{n}.json") for n in ("loot", "move")]
        todo = [(u, p) for u, p in need if force or not p.exists()]
        for i, (u, p) in enumerate(todo):
            self.set_status(f"지도 받는 중 {i + 1}/{len(todo)}")
            p.write_bytes(fetch(u))
        mp = CACHE / "map.png"
        if todo or not mp.exists():
            self.set_status("지도 합치는 중")
            big = np.zeros((ROWS * TILE, COLS * TILE, 3), np.uint8)
            for y in range(ROWS):
                for x in range(COLS):
                    t = cv2.imread(str(CACHE / "tiles" / f"{x}_{y}.webp"))
                    if t is not None:
                        big[y * TILE:y * TILE + t.shape[0], x * TILE:x * TILE + t.shape[1]] = t[:TILE, :TILE]
            cv2.imwrite(str(mp), big)
        loot = json.loads((CACHE / "loot.json").read_text("utf-8"))
        move = json.loads((CACHE / "move.json").read_text("utf-8"))
        self.markers = loot + [m for m in move if m.get("k") == "teleporter"]
        self.by_id = {m["id"]: m for m in self.markers}
        self.push(type="markers", markers=self.markers)
        # 미니맵 상자 아이콘: 게임 원본 지도 아이콘 (Raider King 지도에서 받음)
        (CACHE / "icons").mkdir(exist_ok=True)
        rk = "https://raiderking.com/wp-content/uploads/2026/12/silver-palace-map-icons/pin-{}.png"
        names = ["chest_basic", "chest_fine", "chest_luxury", "chest_festive"]
        for n in names:
            f = CACHE / "icons" / f"{n}.png"
            if force or not f.exists():
                try:
                    req = urllib.request.Request(rk.format(n), headers={"User-Agent": "Mozilla/5.0 silver-tracker"})
                    with urllib.request.urlopen(req, timeout=30) as r:
                        f.write_bytes(r.read())
                except Exception:
                    pass
        self.icons.load_builtin({"chest": [f"{n}.png" for n in names]}, CACHE / "icons")
        self.icons.load_raw("lost-package", ROOT / "icons" / "lost_package_minimap.png", 182)
        self.set_status("위치 인식 준비 중 (처음 한 번은 1~2분 걸려요)")
        self.world = WorldMap(mp, DATA / "features.npz")
        self.set_status("준비 완료")

    # ---------- 체크 ----------
    def log(self, text, img=None):
        """data/log.txt 에 한 줄 남김. img 가 있으면 data/log/ 에 그때 미니맵 사진도 저장 (최근 200장)."""
        try:
            ts = time.strftime("%m-%d %H:%M:%S")
            if img is not None:
                d = DATA / "log"
                d.mkdir(exist_ok=True)
                name = time.strftime("%m%d_%H%M%S") + f"_{int(time.time() * 1000) % 1000:03d}.png"
                cv2.imwrite(str(d / name), img)
                text += f"  [사진 log/{name}]"
                old = sorted(d.glob("*.png"))
                for f in old[:-200]:
                    f.unlink(missing_ok=True)
            with open(DATA / "log.txt", "a", encoding="utf-8") as f:
                f.write(f"{ts}  {text}\n")
        except Exception:
            pass

    def mark(self, mid, on=True, how="", why=""):
        self.log(f"{'체크' if on else '해제'}  id={mid}  방법={how or '?'}  {why}")
        with self.lock:
            if on and mid not in self.found:
                self.found.add(mid)
                self.undo.append(mid)
            elif not on and mid in self.found:
                self.found.discard(mid)
            else:
                return
        self.save()
        self.push(type="found", id=mid, on=on, how=how)

    def mark_many(self, ids, how="area"):
        """여러 개를 한 번에 체크. F9 한 번으로 통째로 되돌릴 수 있게 묶어서 기록한다."""
        self.log(f"범위 체크  {len(ids)}개  방법={how}")
        with self.lock:
            new = [i for i in dict.fromkeys(ids) if i not in self.found]
            if not new:
                return []
            self.found.update(new)
            self.undo.append(list(new))  # 목록 = 범위 체크 한 번
        self.save()
        self.push(type="found_many", ids=new, on=True, how=how)
        return new

    def area_kinds(self):
        """범위 체크 대상 = 지금 지도에 보이는 종류 전부 (텔레포터 제외).
        눈으로 보고 직접 정리하는 기능이라 자동 체크용 '체크할 종류'와는 상관없다."""
        return set(self.settings["show_kinds"]) - {"teleporter"}

    def check_area(self, x1, y1, x2, y2):
        with self.lock:
            ids = ids_in_rect(self.markers, x1, y1, x2, y2, self.area_kinds(), self.found)
        return self.mark_many(ids, "area")

    def nearest(self, x, y, radius, kinds):
        best, bd = None, radius
        for m in self.markers:
            if m["k"] in kinds and m["id"] not in self.found:
                d = math.hypot(m["x"] - x, m["y"] - y)
                if d <= bd:
                    best, bd = m, d
        return best, bd

    # ---------- 화면 ----------
    def grab(self, sct, r):
        try:
            img = np.asarray(sct.grab({k: int(r[k]) for k in ("left", "top", "width", "height")}))
            return img[:, :, :3]
        except Exception:
            return None

    def locate(self, sct, fresh_ok=True):
        mm = self.settings["minimap"]
        if not mm or not self.world:
            return None
        near = None
        if self.pos and time.time() - self.pos["t"] < 10:
            near = (self.pos["x"], self.pos["y"])
        img = self.grab(sct, mm)
        r = self.world.locate(img, self.settings["round_minimap"], near=near)
        if r:
            # 미니맵 축척(지도px/미니맵px)은 늘 거의 같다. 크게 다르면 미니맵이 아니라
            # 큰 지도(M)나 메뉴 화면이 그 자리에 떠 있는 것 → 위치로 쓰지 않는다
            exp = self.settings.get("mm_scale")
            if exp and abs(r["scale"] / exp - 1) > 0.12:
                return None
            if r["inliers"] >= 40 and (not exp or abs(r["scale"] / exp - 1) < 0.05):
                new = round(r["scale"] if not exp else exp * 0.95 + r["scale"] * 0.05, 4)
                if new != exp:
                    self.settings["mm_scale"] = new
            r["img"] = img
            # 미니맵 속 내 캐릭터 위치 = 금색 화살표 중심 (못 찾으면 영역 가운데) + 보정값
            h, w = img.shape[:2]
            a = find_arrow(img)
            r["bu"], r["bv"] = a if a else (w / 2, h / 2)
            r["arrow"] = a is not None
            dx, dy = self.settings["center_offset"]
            r["cu"], r["cv"] = r["bu"] + dx, r["bv"] + dy
            r["x"], r["y"] = (float(c) for c in r["M"] @ np.array([r["cu"], r["cv"], 1.0]))
            if near and math.hypot(r["x"] - near[0], r["y"] - near[1]) > 500 and r["inliers"] < 25:
                return None  # 순간이동처럼 튀면 확실할 때만 믿는다
            r["t"] = time.time()
            self.pos = r
            self.push(type="pos", x=r["x"], y=r["y"], q=r["inliers"], a=r["angle"], s=r["scale"],
                      mw=img.shape[1], mh=img.shape[0])
        return r

    def current_pos(self, sct):
        r = self.locate(sct)
        if r:
            return r
        if self.pos and time.time() - self.pos["t"] < 3:
            return self.pos
        return None

    def worker(self):
        last_loc, was_hit, last_fire = 0.0, False, 0.0
        with MSS() as sct:
            while True:
                try:
                    job = self.jobs.get(timeout=0.08)
                except queue.Empty:
                    job = None
                try:
                    if job:
                        job(sct)
                    s = self.settings
                    if not s["running"] or not self.world:
                        continue
                    now = time.time()
                    if s["minimap"] and now - last_loc >= s["loc_interval"]:
                        last_loc = now
                        r = self.locate(sct)
                        if r:
                            self.scan_icons(r)
                        elif not self.pos or now - self.pos["t"] > 3:
                            self.push(type="pos_lost")
                    if self.detector.items:
                        sc = self.detector.score(lambda r: self.grab(sct, r))
                        self.last_score = sc
                        hit = sc >= s["threshold"]
                        if hit and not was_hit and now - last_fire > 1.2:
                            last_fire = now
                            self.on_pickup(sct)
                        was_hit = hit
                    if s["proximity"] and self.pos and now - self.pos["t"] < 1.5:
                        m, _ = self.nearest(self.pos["x"], self.pos["y"], s["prox_radius"], s["auto_kinds"])
                        if m:
                            self.mark(m["id"], True, "auto")
                except Exception as e:  # 한 번 실패해도 계속 돈다
                    self.toast(f"오류: {e}")
                    time.sleep(0.5)

    # ---------- 게임 큰 지도(M) 위에 점 표시 ----------
    COLORS = {"chest": "#e8b54a", "lost-package": "#c98a5a", "collectible": "#b67ee8",
              "document": "#5cc6d8", "crate": "#8f949e"}

    def ov_send(self, obj):
        try:
            if self.overlay is None or self.overlay.poll() is not None:
                self.overlay = subprocess.Popen([sys.executable, str(ROOT / "overlay.py")], stdin=subprocess.PIPE,
                                                text=True, encoding="utf-8",
                                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            self.overlay.stdin.write(json.dumps(obj) + "\n")
            self.overlay.stdin.flush()
        except Exception:
            self.overlay = None

    def game_monitor(self, sct):
        mm = self.settings["minimap"]
        mons = sct.monitors[1:] or sct.monitors
        if mm:
            cx, cy = mm["left"] + mm["width"] / 2, mm["top"] + mm["height"] / 2
            for m in mons:
                if m["left"] <= cx < m["left"] + m["width"] and m["top"] <= cy < m["top"] + m["height"]:
                    return dict(m)
        return dict(mons[0])

    def bigmap_capture(self, sct, mon):
        """게임 화면을 찍되, 미니맵과 트래커 창은 가린다 (둘 다 지도 그림이라 헷갈리니까)."""
        img = self.grab(sct, mon)
        if img is None:
            return None
        img = img.copy()
        boxes = []
        mm = self.settings["minimap"]
        if mm:
            boxes.append((mm["left"], mm["top"], mm["left"] + mm["width"], mm["top"] + mm["height"]))
        hwnd = ctypes.windll.user32.FindWindowW(None, TITLE)
        if hwnd and not ctypes.windll.user32.IsIconic(hwnd):
            rc = ctypes.wintypes.RECT()
            ctypes.windll.user32.GetWindowRect(hwnd, ctypes.byref(rc))
            boxes.append((rc.left, rc.top, rc.right, rc.bottom))
        for l, t, r, b in boxes:
            l, t, r, b = l - mon["left"], t - mon["top"], r - mon["left"], b - mon["top"]
            img[max(0, t):max(0, b), max(0, l):max(0, r)] = 0
        return img

    def bigmap_dots(self, res, mon):
        s = self.settings
        kinds = set(s["show_kinds"]) - {"teleporter"}
        Minv = res["Minv"]
        dots = []
        for m in self.markers:
            if m["k"] not in kinds or m["id"] in self.found:
                continue
            u, v = Minv @ np.array([m["x"], m["y"], 1.0])
            if 0 <= u < mon["width"] and 0 <= v < mon["height"]:
                safe = m.get("s") == "safe"
                dots.append([int(u), int(v), "#e0703f" if safe else self.COLORS.get(m["k"], "#ffffff"),
                             "square" if safe else "circle"])
        return dots

    def bigmap_loop(self):
        with MSS() as sct:
            while True:
                self.bm_event.wait()
                if not self.world:
                    self.bm_active = False
                    self.bm_event.clear()
                    continue
                mon = self.game_monitor(sct)
                self.ov_send({"mon": mon})
                t0, fails, shown, n = time.time(), 0, False, 0
                self.log(f"큰 지도 열림  화면={mon['width']}x{mon['height']}+{mon['left']}+{mon['top']}")
                while self.bm_active:
                    img = self.bigmap_capture(sct, mon)
                    try:
                        r = self.world.locate_screen(img)
                    except Exception as e:
                        r = None
                        self.log(f"  큰 지도 인식 오류: {e}")
                    n += 1
                    if n == 1 or (r is None) != (fails > 0):   # 처음, 그리고 성공↔실패가 바뀔 때만 기록
                        small = cv2.resize(img, None, fx=0.4, fy=0.4) if img is not None else None
                        self.log(f"  큰 지도 인식 {'성공' if r else '실패'}" +
                                 (f" 신뢰도={r['inliers']} 축척={r['scale']:.2f}" if r else ""), small)
                    if r:
                        fails, shown = 0, True
                        dots = self.bigmap_dots(r, mon)
                        if n == 1:
                            self.log(f"  점 {len(dots)}개 표시")
                        self.ov_send({"dots": dots})
                    else:
                        fails += 1
                        if (shown and fails >= 3) or (not shown and time.time() - t0 > 4):
                            break  # 큰 지도가 닫혔거나 처음부터 안 열림
                    time.sleep(0.12)
                self.log(f"큰 지도 닫힘  ({n}번 인식, 마지막 {'실패' if fails else '성공'})")
                self.bm_active = False
                self.bm_closed = time.time()
                self.bm_event.clear()
                self.ov_send({"hide": True})

    def bigmap_key(self):
        if not self.settings["bigmap_overlay"]:
            return
        if self.bm_active:      # 큰 지도 닫기
            self.bm_active = False
        else:                   # 큰 지도 열기 → 인식 시작
            self.bm_active = True
            self.bm_event.set()

    # ---------- 미니맵 아이콘으로 먹은 상자 찾기 ----------
    def icon_view(self, r):
        """현재 미니맵에 보여야 할 미체크 상자들과 아이콘 일치도. [(marker, u, v, score)]"""
        s = self.settings
        img = r["img"]
        h, w = img.shape[:2]
        cx, cy = r["cu"], r["cv"]
        R = min(w, h) / 2 * s["icon_zone"]
        inner = min(w, h) * 0.13                  # 가운데 내 캐릭터 화살표에 가려지는 곳
        world_R = R * r["scale"]
        slack = int(min(15, 4 + 8 / max(r["scale"], 0.05)))
        out = []
        for m in self.markers:
            if m["k"] not in s["show_kinds"]:   # 아이콘을 아는 종류만 아래에서 걸러짐
                continue
            if m.get("s") == "safe":  # 도전자의 금고는 미니맵 아이콘이 달라서 이 방식으로 판단 안 함
                continue
            if abs(m["x"] - r["x"]) > world_R or abs(m["y"] - r["y"]) > world_R:
                continue
            u, v = r["Minv"] @ np.array([m["x"], m["y"], 1.0])
            d = math.hypot(u - cx, v - cy)
            if d < inner or d > R:
                continue
            sc = self.icons.present(img, u, v, slack, m["k"])
            if sc is not None:  # 아이콘 모양을 모르는 종류는 건너뜀
                out.append((m, u, v, sc))
        return out

    def heal_thr(self, m):
        """체크를 풀 때 기준: 설정과 상관없이 아이콘이 '또렷이' 보일 때만 (분실 소포 0.75, 나머지 0.85)."""
        return 0.75 if m["k"] == "lost-package" else 0.85

    def thr(self, m):
        """아이콘 판단 기준. 분실 소포는 흰 그림만 비교해서 점수가 조금 낮게 나오므로 기준을 낮춤
        (실제 미니맵: 없는 곳 최고 0.55, 있는 곳 최소 0.71)."""
        base = min(0.85, max(0.62, self.settings["icon_threshold"]))
        return base - 0.10 if m["k"] == "lost-package" else base

    def snap(self, r, m, u, v, sc):
        img = r["img"].copy()
        cv2.circle(img, (int(r["cu"]), int(r["cv"])), 3, (255, 120, 0), -1)
        cv2.circle(img, (int(u), int(v)), 12, (0, 0, 255), 1)
        return img

    def scan_icons(self, r):
        s = self.settings
        if not s["icon_scan"] or not self.icons.tpls or r["inliers"] < 20:
            return
        if self.bm_active or time.time() - self.bm_closed < 2:
            return  # 큰 지도가 열려 있으면 미니맵이 가려져 있을 수 있음
        if not r.get("arrow"):
            return  # 내 화살표가 안 보이면 미니맵이 제대로 안 보이는 것
        view = self.icon_view(r)
        # 체크돼 있는데 아이콘이 또렷이 보이면 = 안 먹은 것 → 체크 풀기
        for m, u, v, sc in view:
            if m["id"] in self.found:
                if sc >= self.heal_thr(m) and self.icons.present(r["img"], u, v, 4, m["k"]) >= self.heal_thr(m):
                    self.seen_again[m["id"]] = self.seen_again.get(m["id"], 0) + 1
                    if self.seen_again[m["id"]] >= 3:
                        self.seen_again.pop(m["id"], None)
                        self.miss.pop(m["id"], None)
                        self.mark(m["id"], False, "minimap",
                                  f"아이콘 보임 점수={sc:.2f} 위치=({r['x']:.0f},{r['y']:.0f}) 신뢰도={r['inliers']} 축척={r['scale']:.2f}")
                        self.log("  ↳ 판단 사진", self.snap(r, m, u, v, sc))
                        self.toast("미니맵에 아이콘이 보여서 체크를 풀었어요")
                else:
                    self.seen_again.pop(m["id"], None)
        view = [t for t in view if t[0]["id"] not in self.found]
        seen = set(s.get("icon_kinds_ok", []))   # 실제 미니맵에서 아이콘을 한 번이라도 본 종류
        if s["icons_verified"]:
            seen.add("chest")
        for m, _, _, sc in view:
            if sc >= self.thr(m) and m["k"] not in seen:
                seen.add(m["k"])
                s["icon_kinds_ok"] = sorted(seen)
                if m["k"] == "chest":
                    s["icons_verified"] = True
                self.save()
        for m, u, v, sc in view:
            if m["k"] not in seen:
                continue  # 그 종류 아이콘을 한 번도 못 봤으면 캡처가 잘못됐을 수 있으니 체크 안 함
            if sc >= self.thr(m):
                self.miss[m["id"]] = 0
            else:
                self.miss[m["id"]] = self.miss.get(m["id"], 0) + 1
                if self.miss[m["id"]] >= s["icon_misses"]:
                    self.miss.pop(m["id"], None)
                    self.mark(m["id"], True, "minimap",
                              f"아이콘 없음 점수={sc:.2f} 위치=({r['x']:.0f},{r['y']:.0f}) 신뢰도={r['inliers']} 축척={r['scale']:.2f}")
                    self.log("  ↳ 판단 사진", self.snap(r, m, u, v, sc))

    def on_pickup(self, sct):
        p = self.current_pos(sct)
        if not p:
            self.toast("획득 감지! 그런데 위치를 못 찾았어요 → F8로 직접 체크")
            return
        m, d = self.nearest(p["x"], p["y"], self.settings["auto_radius"], self.settings["auto_kinds"])
        if m:
            self.mark(m["id"], True, "auto")
        else:
            self.toast("획득 감지! 근처에 안 찍힌 상자가 없어요")

    def manual_check(self, sct):
        kinds = self.settings["auto_kinds"]
        p = self.current_pos(sct)
        src = "내 위치"
        if not p:
            p, src = self.view_center, "지도 가운데"
        if not p:
            self.toast("위치를 몰라요. 지도에서 직접 눌러 주세요")
            return
        m, d = self.nearest(p["x"], p["y"], self.settings["manual_radius"], kinds)
        if m:
            self.mark(m["id"], True, "manual")
        else:
            self.toast(f"{src} 근처에 안 찍힌 상자가 없어요")

    def undo_last(self, sct=None):
        while self.undo:
            entry = self.undo.pop()
            if isinstance(entry, list):  # 범위 체크 한 번 = 통째로 취소
                with self.lock:
                    ids = [i for i in entry if i in self.found]
                    self.found.difference_update(ids)
                if not ids:
                    continue
                self.save()
                self.push(type="found_many", ids=ids, on=False, how="undo")
                self.toast(f"범위 체크 {len(ids)}개를 취소했어요")
                return
            if entry in self.found:
                self.mark(entry, False, "undo")
                self.toast("마지막 체크를 취소했어요")
                return
        self.toast("되돌릴 체크가 없어요")

    # ---------- 영역 고르기 ----------
    def pick(self, hint, save=None):
        # 단축키 누른 순간의 화면을 바로 찍어 둔다 (알림이 금방 사라지니까)
        shot = DATA / "_screen.png"
        with MSS() as sct:
            g = sct.grab(sct.monitors[0])
            cv2.imwrite(str(shot), np.asarray(g)[:, :, :3])
        args = [sys.executable, str(ROOT / "regionpick.py"), hint, str(save or ""), str(shot)]
        out = subprocess.run(args, capture_output=True, text=True,
                             creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)).stdout.strip()
        return json.loads(out) if out else None

    def pick_minimap(self):
        r = self.pick("미니맵을 드래그로 감싸 주세요 (원형이면 원에 딱 맞게)")
        if r:
            self.settings["minimap"] = r
            self.settings["center_offset"] = [0.0, 0.0]  # 영역을 새로 잡았으니 보정도 새로
            self.save()
            self.push(type="settings", settings=self.settings)
            self.toast("미니맵 영역을 저장했어요")
            self.jobs.put(self.test_locate)

    def pick_template(self):
        n = len(self.settings["templates"])
        fname = f"pickup_{int(time.time())}.png"
        r = self.pick("획득 알림에서 '항상 똑같이 보이는 부분'만 드래그하세요", DATA / fname)
        if not r:
            return
        m = 40
        search = {"left": r["left"] - m, "top": r["top"] - m, "width": r["width"] + 2 * m, "height": r["height"] + 2 * m}
        self.settings["templates"].append({"file": fname, "search": search})
        self.detector.load(self.settings["templates"], DATA)
        self.save()
        self.push(type="settings", settings=self.settings)
        self.toast(f"획득 알림 {n + 1}개째 등록했어요")

    def pick_icon(self):
        fname = f"icon_{int(time.time())}.png"
        r = self.pick("미니맵에서 상자 아이콘 하나만 딱 맞게 드래그하세요 (작게!)", DATA / fname)
        if not r:
            return
        self.settings["icon_files"].append(fname)
        self.icons.load(self.settings["icon_files"], DATA)
        self.icon_ok = False
        self.save()
        self.push(type="settings", settings=self.settings)
        self.toast(f"미니맵 상자 아이콘 {len(self.settings['icon_files'])}개째 등록했어요")
        self.jobs.put(self.test_locate)

    def test_locate(self, sct):
        mm = self.settings["minimap"]
        if not mm:
            return
        r = self.locate(sct)
        img = r["img"].copy() if r else self.grab(sct, mm)
        info = ""
        if r and self.icons.tpls:
            view = self.icon_view(r)
            have = sum(sc >= self.thr(m) for m, _, _, sc in view)
            for m, u, v, sc in view:
                col = (90, 210, 90) if sc >= self.thr(m) else (60, 60, 230)
                cv2.circle(img, (int(u), int(v)), 7, col, 2)
            info = f"미체크 상자 {len(view)}개 중 아이콘 보임 {have}개 (초록=보임, 빨강=안 보임→먹은 걸로 처리)"
            img = cv2.resize(img, None, fx=2, fy=2, interpolation=cv2.INTER_NEAREST)
        ok, buf = cv2.imencode(".png", img) if img is not None else (False, None)
        self.push(type="test", ok=bool(r), q=r["inliers"] if r else 0, info=info,
                  img="data:image/png;base64," + base64.b64encode(buf).decode() if ok else None)
        if r:
            self.push(type="center", x=r["x"], y=r["y"])

    # ---------- 단축키 ----------
    def bind_hotkeys(self):
        for h in getattr(self, "_hk", []):
            try:
                keyboard.remove_hotkey(h)
            except Exception:
                pass
        hk = self.settings["hotkeys"]
        spawn = lambda f: (lambda: threading.Thread(target=f, daemon=True).start())
        self._hk = [
            keyboard.add_hotkey(hk["minimap"], spawn(self.pick_minimap)),
            keyboard.add_hotkey(hk["template"], spawn(self.pick_template)),
            keyboard.add_hotkey(hk["icon"], spawn(self.pick_icon)),
            keyboard.add_hotkey(hk["check"], lambda: self.jobs.put(self.manual_check)),
            keyboard.add_hotkey(hk["undo"], lambda: self.jobs.put(self.undo_last)),
            keyboard.add_hotkey(hk["bigmap"], self.bigmap_key),
            keyboard.add_hotkey(hk["passthru"], self.toggle_passthru),
            keyboard.add_hotkey("esc", lambda: setattr(self, "bm_active", False)),
            keyboard.add_hotkey(hk["toggle"], lambda: self.api_set_running(not self.settings["running"])),
        ]

    def api_set_running(self, on):
        self.settings["running"] = bool(on)
        self.save()
        self.push(type="settings", settings=self.settings)
        self.toast("자동 감지 켬" if on else "자동 감지 끔")

    def set_opacity(self, pct):
        hwnd = ctypes.windll.user32.FindWindowW(None, TITLE)
        if not hwnd:
            return
        GWL_EXSTYLE, WS_EX_LAYERED, LWA_ALPHA = -20, 0x80000, 0x2
        u = ctypes.windll.user32
        u.SetWindowLongW(hwnd, GWL_EXSTYLE, u.GetWindowLongW(hwnd, GWL_EXSTYLE) | WS_EX_LAYERED)
        u.SetLayeredWindowAttributes(hwnd, 0, int(255 * max(20, min(100, pct)) / 100), LWA_ALPHA)
        self.apply_passthru()

    def apply_passthru(self):
        """클릭 통과: 켜면 마우스 클릭·휠이 트래커 창을 지나 뒤의 게임으로 간다."""
        hwnd = ctypes.windll.user32.FindWindowW(None, TITLE)
        if not hwnd:
            return
        u = ctypes.windll.user32
        GWL_EXSTYLE, WS_EX_LAYERED, WS_EX_TRANSPARENT, WS_EX_NOACTIVATE = -20, 0x80000, 0x20, 0x08000000
        st = u.GetWindowLongW(hwnd, GWL_EXSTYLE) | WS_EX_LAYERED
        if self.settings["passthru"]:
            st |= WS_EX_TRANSPARENT | WS_EX_NOACTIVATE
        else:
            st &= ~(WS_EX_TRANSPARENT | WS_EX_NOACTIVATE)
        u.SetWindowLongW(hwnd, GWL_EXSTYLE, st)

    def toggle_passthru(self):
        self.settings["passthru"] = not self.settings["passthru"]
        self.save()
        self.apply_passthru()
        self.push(type="settings", settings=self.settings)
        self.toast("클릭 통과 켬: 마우스가 게임으로 가요 (F12로 끄기)" if self.settings["passthru"]
                   else "클릭 통과 끔: 트래커 창을 누를 수 있어요 (F12로 다시 켜기)")


class Api:
    """웹 창에서 부르는 함수들."""

    def __init__(self, t: Tracker):
        self._t = t

    def init(self):
        t = self._t
        return {"markers": t.markers, "found": sorted(t.found), "settings": t.settings, "status": t.status}

    def toggle(self, mid):
        t = self._t
        t.mark(mid, mid not in t.found, "click")
        return mid in t.found

    def check_area(self, x1, y1, x2, y2):
        """지도에서 Shift+드래그한 사각형(지도 픽셀) 안의 상자를 한 번에 체크. 체크한 개수를 돌려준다."""
        return len(self._t.check_area(x1, y1, x2, y2))

    def set_setting(self, key, val):
        t = self._t
        if key not in DEFAULTS or key in ("minimap", "templates", "hotkeys", "icon_files"):
            return
        t.settings[key] = val
        t.save()
        if key == "opacity":
            t.set_opacity(val)
        if key == "running":
            t.api_set_running(val)

    def set_hotkey(self, name, combo):
        t = self._t
        old = dict(t.settings["hotkeys"])
        t.settings["hotkeys"][name] = combo
        try:
            t.bind_hotkeys()
        except Exception as e:
            t.settings["hotkeys"] = old
            t.bind_hotkeys()
            return f"못 쓰는 키예요: {e}"
        t.save()
        return ""

    def calibrate(self, x, y):
        """지도에서 찍은 '진짜 내 위치'로 미니맵 중심 보정값을 계산한다."""
        t = self._t
        p = t.pos
        if not p or time.time() - p["t"] > 5:
            return "지금 위치를 인식하고 있을 때만 보정할 수 있어요 (감지 켜기)"
        u, v = p["Minv"] @ np.array([x, y, 1.0])
        h, w = p["img"].shape[:2]
        dx, dy = u - p["bu"], v - p["bv"]
        if math.hypot(dx, dy) > min(w, h) * 0.35:
            return "너무 멀리 찍었어요. 파란 점 근처의 실제 위치를 찍어 주세요"
        t.settings["center_offset"] = [float(dx), float(dy)]
        t.save()
        t.pos = None
        return ""

    def reset_calibration(self):
        self._t.settings["center_offset"] = [0.0, 0.0]
        self._t.save()

    def view_center(self, x, y):
        self._t.view_center = {"x": x, "y": y}

    def pick_minimap(self):
        threading.Thread(target=self._t.pick_minimap, daemon=True).start()

    def pick_template(self):
        threading.Thread(target=self._t.pick_template, daemon=True).start()

    def pick_icon(self):
        threading.Thread(target=self._t.pick_icon, daemon=True).start()

    def clear_icons(self):
        t = self._t
        for f in t.settings["icon_files"]:
            (DATA / f).unlink(missing_ok=True)
        t.settings["icon_files"] = []
        t.icons.load([], DATA)
        t.icon_ok = False
        t.save()
        return t.settings

    def clear_templates(self):
        t = self._t
        for e in t.settings["templates"]:
            (DATA / e["file"]).unlink(missing_ok=True)
        t.settings["templates"] = []
        t.detector.load([], DATA)
        t.save()
        return t.settings

    def test_locate(self):
        self._t.jobs.put(self._t.test_locate)

    def score(self):
        return round(self._t.last_score, 3)

    def check_nearest(self):
        self._t.jobs.put(self._t.manual_check)

    def undo(self):
        self._t.jobs.put(self._t.undo_last)

    def export_snippet(self):
        ids = json.dumps(sorted(self._t.found))
        return ("(()=>{const k='lv.sp-map.v1';const s=JSON.parse(localStorage.getItem(k)||'{\"v\":1}');"
                f"s.found=[...new Set([...(s.found||[]),...{ids}])];localStorage.setItem(k,JSON.stringify(s));"
                "location.reload();})()")

    def import_ids(self, text):
        t = self._t
        try:
            ids = [int(i) for i in json.loads(text)]
        except Exception:
            return -1
        with t.lock:
            n = len(set(ids) - t.found)
            t.found |= set(ids)
        t.save()
        return n

    def reset_found(self):
        t = self._t
        with t.lock:
            t.found.clear()
            t.undo.clear()
        t.save()

    def refresh_data(self):
        threading.Thread(target=lambda: self._t.ensure_data(force=True), daemon=True).start()


def main():
    t = Tracker()
    api = Api(t)
    t.window = webview.create_window(TITLE, str(WEB / "index.html"), js_api=api, width=440, height=560,
                                     on_top=True, min_size=(280, 240), background_color="#14161c")

    def started():
        try:
            t.bind_hotkeys()
        except Exception as e:
            t.toast(f"단축키 등록 실패: {e}")
        time.sleep(0.5)
        t.set_opacity(t.settings["opacity"])
        threading.Thread(target=t.worker, daemon=True).start()
        threading.Thread(target=t.bigmap_loop, daemon=True).start()
        t.ov_send({"hide": True})   # 점 그리는 창을 미리 켜 둠 (처음 M 눌렀을 때 늦지 않게)
        try:
            t.ensure_data()
        except Exception as e:
            t.set_status(f"지도 데이터를 못 받았어요: {e}")

    webview.start(started)


if __name__ == "__main__":
    main()
