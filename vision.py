"""화면 인식: 미니맵 → 월드맵 위치, 획득 알림 템플릿 감지."""
import math
from pathlib import Path

import cv2
import numpy as np

_CLAHE = cv2.createCLAHE(clipLimit=2.0, tileGridSize=(8, 8))


def _prep(gray):
    return _CLAHE.apply(gray)


class WorldMap:
    """월드맵 전체(6144x4096) 의 SIFT 특징점을 들고 있다가 미니맵 위치를 찾는다."""

    def __init__(self, map_png: Path, cache_npz: Path):
        self.sift = cv2.SIFT_create(contrastThreshold=0.02)
        if cache_npz.exists() and cache_npz.stat().st_mtime >= map_png.stat().st_mtime:
            d = np.load(cache_npz)
            self.pts, self.desc = d["pts"], d["desc"]
        else:
            gray = _prep(cv2.imread(str(map_png), cv2.IMREAD_GRAYSCALE))
            pts, descs = [], []
            # 메모리 아끼려고 겹치게 잘라서 특징점 추출
            T, O = 1024, 64
            H, W = gray.shape
            for y in range(0, H, T):
                for x in range(0, W, T):
                    x0, y0 = max(0, x - O), max(0, y - O)
                    tile = gray[y0:min(H, y + T + O), x0:min(W, x + T + O)]
                    kp, de = self.sift.detectAndCompute(tile, None)
                    if de is None:
                        continue
                    for k, dd in zip(kp, de):
                        gx, gy = k.pt[0] + x0, k.pt[1] + y0
                        if x <= gx < x + T and y <= gy < y + T:  # 겹친 부분 중복 제거
                            pts.append((gx, gy))
                            descs.append(dd)
            self.pts = np.array(pts, np.float32)
            self.desc = np.array(descs, np.float32)
            np.savez_compressed(cache_npz, pts=self.pts, desc=self.desc)
        self.flann = cv2.FlannBasedMatcher(dict(algorithm=1, trees=4), dict(checks=64))
        self.flann.add([self.desc])
        self.flann.train()
        self.bf = cv2.BFMatcher(cv2.NORM_L2)
        self.last_scale = None

    def locate(self, bgr, round_minimap=True, near=None, near_radius=700, min_inliers=7):
        """미니맵 이미지 → dict(x, y, inliers, scale, angle) 또는 None."""
        if bgr is None or bgr.size == 0:
            return None
        gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
        up = 1.0
        if min(gray.shape) < 260:  # 작은 미니맵은 키워야 특징점이 나온다
            up = 260 / min(gray.shape)
            gray = cv2.resize(gray, None, fx=up, fy=up, interpolation=cv2.INTER_CUBIC)
        gray = _prep(gray)
        h, w = gray.shape
        mask = np.zeros_like(gray)
        if round_minimap:
            cv2.ellipse(mask, (w // 2, h // 2), (int(w * 0.46), int(h * 0.46)), 0, 0, 360, 255, -1)
        else:
            mask[int(h * 0.04):int(h * 0.96), int(w * 0.04):int(w * 0.96)] = 255
        # 가운데 플레이어 화살표는 지도에 없으니 빼기
        cv2.circle(mask, (w // 2, h // 2), int(min(w, h) * 0.09), 0, -1)
        kp, de = self.sift.detectAndCompute(gray, mask)
        if de is None or len(kp) < min_inliers:
            return None

        res = None
        if near is not None:
            idx = np.where(np.hypot(self.pts[:, 0] - near[0], self.pts[:, 1] - near[1]) < near_radius)[0]
            if len(idx) > 30:
                matches = self.bf.knnMatch(de, self.desc[idx], k=2)
                res = self._solve(kp, matches, idx, w, h, min_inliers)
        if res is None:
            matches = self.flann.knnMatch(de, k=2)
            res = self._solve(kp, matches, None, w, h, min_inliers)
        if res is None:
            return None
        res["scale"] *= up  # 원래 미니맵 픽셀 기준 배율
        M = res["M"].copy()
        M[:, :2] *= up      # 원래 미니맵 픽셀 → 월드 좌표
        res["M"] = M
        res["Minv"] = cv2.invertAffineTransform(M)  # 월드 → 미니맵 픽셀
        self.last_scale = res["scale"]
        return res

    def locate_screen(self, bgr, min_inliers=25, max_w=960):
        """게임 큰 지도(M) 화면 → 화면 픽셀을 월드 좌표로 바꾸는 M (2x3). 큰 지도가 아니면 None."""
        if bgr is None or bgr.size == 0:
            return None
        f = min(1.0, max_w / bgr.shape[1])
        gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
        if f < 1:
            gray = cv2.resize(gray, None, fx=f, fy=f, interpolation=cv2.INTER_AREA)
        gray = _prep(gray)
        if not hasattr(self, "sift_screen"):  # 큰 지도는 특징점이 넘치니 개수를 제한해서 빠르게
            self.sift_screen = cv2.SIFT_create(nfeatures=1200, contrastThreshold=0.02)
        kp, de = self.sift_screen.detectAndCompute(gray, None)
        if de is None or len(kp) < min_inliers:
            return None
        h, w = gray.shape
        res = self._solve(kp, self.flann.knnMatch(de, k=2), None, w, h, min_inliers, check_scale=False)
        if res is None:
            return None
        M = res["M"].copy()
        M[:, :2] *= f   # 줄인 화면 → 원래 화면 픽셀 기준
        res["M"], res["Minv"] = M, cv2.invertAffineTransform(M)
        return res

    def _solve(self, kp, matches, idx, w, h, min_inliers, check_scale=True):
        src, dst = [], []
        for m in matches:
            if len(m) == 2 and m[0].distance < 0.78 * m[1].distance:
                t = m[0].trainIdx if idx is None else idx[m[0].trainIdx]
                src.append(kp[m[0].queryIdx].pt)
                dst.append(self.pts[t])
        if len(src) < min_inliers:
            return None
        src, dst = np.float32(src), np.float32(dst)
        M, inl = cv2.estimateAffinePartial2D(src, dst, method=cv2.RANSAC,
                                             ransacReprojThreshold=12, maxIters=3000, confidence=0.995)
        if M is None:
            return None
        n = int(inl.sum())
        scale = math.hypot(M[0, 0], M[1, 0])
        if n < min_inliers or not (0.02 < scale < 30):
            return None
        if check_scale and self.last_scale and n < 20:
            # 미니맵 배율은 거의 안 바뀌니 크게 다르면 오인식으로 본다
            r = scale / self.last_scale
            if r > 1.8 or r < 0.55:
                return None
        cx, cy = M @ np.array([w / 2, h / 2, 1.0])
        return dict(x=float(cx), y=float(cy), inliers=n, scale=scale, M=M,
                    angle=math.degrees(math.atan2(M[1, 0], M[0, 0])))


class PickupDetector:
    """'획득' 알림 모양을 템플릿으로 찾아낸다."""

    def __init__(self):
        self.items = []  # (gray template, search rect)

    def load(self, entries, base: Path):
        self.items = []
        for e in entries:
            img = cv2.imread(str(base / e["file"]), cv2.IMREAD_GRAYSCALE)
            if img is not None:
                self.items.append((img, e["search"]))

    def score(self, grab):
        """grab(rect) -> BGR ndarray. 가장 높은 일치도(0~1) 반환."""
        best = 0.0
        for tpl, rect in self.items:
            img = grab(rect)
            if img is None:
                continue
            g = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
            if g.shape[0] < tpl.shape[0] or g.shape[1] < tpl.shape[1]:
                continue
            r = cv2.matchTemplate(g, tpl, cv2.TM_CCOEFF_NORMED)
            best = max(best, float(r.max()))
        return best


class MinimapIcons:
    """미니맵에 상자 아이콘이 '있는지' 색까지 비교해서 확인한다.
    기본 아이콘: 게임 원본 지도 아이콘(Raider King 지도에서 받은 것). 사용자가 캡처한 것도 추가로 쓸 수 있다."""

    SIZE_RATIO = 0.154  # 아이콘 크기 / 미니맵 영역 짧은 변 (실제 게임 화면에서 잰 값)

    def __init__(self):
        self.builtin = {}   # 종류 → [BGR 원본 아이콘(원형 안쪽)]
        self.user = []      # 사용자가 캡처한 BGR 템플릿 (크기 그대로, 보물상자용)
        self.raw = {}       # 종류 → [(게임 미니맵에서 잘라 온 아이콘, 마스크, 크기/미니맵 짧은 변)]

    @property
    def tpls(self):  # 쓸 수 있는 아이콘이 하나라도 있는지
        return bool(self.builtin) or bool(self.user) or bool(self.raw)

    def load_builtin(self, mapping, base: Path):
        """mapping: 종류 → 파일 이름들. Raider King 핀 이미지(64x64)에서 테두리 안쪽만 쓴다."""
        self.builtin = {}
        for kind, files in mapping.items():
            for f in files:
                im = cv2.imread(str(base / f), cv2.IMREAD_UNCHANGED)
                if im is not None:
                    self.builtin.setdefault(kind, []).append(im[12:52, 12:52, :3])

    def load_raw(self, kind, path: Path, ref_side):
        """게임 미니맵에서 잘라 온 아이콘. ref_side = 그 캡처 때 미니맵 영역 짧은 변(px).
        흰 그림 부분과 그 둘레만 비교한다 (뒤에 깔린 지도는 매번 다르니까)."""
        im = cv2.imread(str(path))
        if im is None:
            return
        g = cv2.cvtColor(im, cv2.COLOR_BGR2GRAY)
        m = cv2.dilate((g > 140).astype(np.uint8) * 255, np.ones((5, 5), np.uint8))
        self.raw.setdefault(kind, []).append((im, m, im.shape[0] / ref_side))

    def load(self, files, base: Path):
        self.user = [t for t in (cv2.imread(str(base / f)) for f in files) if t is not None]

    @staticmethod
    def _score(win, t, circle):
        m = None
        if isinstance(circle, np.ndarray):
            m = circle
        elif circle:
            sz = t.shape[0]
            m1 = np.zeros(t.shape[:2], np.uint8)
            cv2.circle(m1, (sz // 2, sz // 2), int(sz * 0.42), 255, -1)
            m = cv2.merge([m1, m1, m1])
        r = cv2.matchTemplate(win, t, cv2.TM_CCOEFF_NORMED, mask=m)
        return float(np.nan_to_num(r, nan=0.0, posinf=0.0, neginf=0.0).max())

    def present(self, mini_bgr, u, v, slack, kind="chest"):
        """미니맵 픽셀 (u, v) 근처(±slack)에서 아이콘 일치도(0~1). 아이콘이 없는 종류면 None."""
        H, W = mini_bgr.shape[:2]
        cands = []
        base = min(H, W) * self.SIZE_RATIO
        for ic in self.builtin.get(kind, []):
            for f in (0.9, 1.0, 1.1):
                sz = max(8, int(round(base * f)))
                cands.append((cv2.resize(ic, (sz, sz), interpolation=cv2.INTER_AREA), True))
        if kind == "chest":
            cands += [(t, False) for t in self.user]
        for im, m, ratio in self.raw.get(kind, []):
            for f in (0.9, 1.0, 1.1):
                k = min(H, W) * ratio * f / im.shape[0]
                sz = (max(8, int(round(im.shape[1] * k))), max(8, int(round(im.shape[0] * k))))
                mm = cv2.resize(m, sz, interpolation=cv2.INTER_NEAREST)
                cands.append((cv2.resize(im, sz, interpolation=cv2.INTER_AREA), cv2.merge([mm, mm, mm])))
        if not cands:
            return None
        best = 0.0
        for t, circle in cands:
            th, tw = t.shape[:2]
            x0, y0 = int(u - tw / 2 - slack), int(v - th / 2 - slack)
            x1, y1 = int(u + tw / 2 + slack), int(v + th / 2 + slack)
            if x0 < 0 or y0 < 0 or x1 > W or y1 > H:
                continue
            best = max(best, self._score(mini_bgr[y0:y1, x0:x1], t, circle))
        return best


def find_arrow(bgr):
    """미니맵 가운데 근처의 금색 플레이어 화살표 중심 (u, v). 못 찾으면 None."""
    h, w = bgr.shape[:2]
    hsv = cv2.cvtColor(bgr, cv2.COLOR_BGR2HSV)
    m = cv2.inRange(hsv, (12, 30, 200), (40, 200, 255))
    zone = np.zeros((h, w), np.uint8)
    cv2.circle(zone, (w // 2, h // 2), int(min(w, h) * 0.28), 255, -1)
    m = cv2.morphologyEx(m & zone, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
    n, _, stats, cent = cv2.connectedComponentsWithStats(m)
    if n < 2:
        return None
    big = 1 + int(np.argmax(stats[1:, cv2.CC_STAT_AREA]))
    if stats[big, cv2.CC_STAT_AREA] < 20:
        return None
    x0, y0 = stats[big, 0], stats[big, 1]
    x1, y1 = x0 + stats[big, 2], y0 + stats[big, 3]
    for i in range(1, n):  # 화살표가 두 조각으로 나뉘어 보일 때 붙이기
        if i != big and stats[i, cv2.CC_STAT_AREA] >= 8 and np.hypot(*(cent[i] - cent[big])) < 16:
            x0, y0 = min(x0, stats[i, 0]), min(y0, stats[i, 1])
            x1, y1 = max(x1, stats[i, 0] + stats[i, 2]), max(y1, stats[i, 1] + stats[i, 3])
    if max(x1 - x0, y1 - y0) > min(w, h) * 0.3:
        return None
    return (x0 + x1) / 2, (y0 + y1) / 2
