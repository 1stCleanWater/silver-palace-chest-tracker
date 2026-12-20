"""범위 체크 로직 테스트. 게임·화면 없이 돌아가도록 cv2/keyboard/mss/webview/vision 을 가짜로 바꿔 끼운다.

실행: python -m unittest discover tests
"""
import json
import sys
import tempfile
import types
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

for name in ("cv2", "keyboard", "mss", "webview"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["mss"].mss = getattr(sys.modules["mss"], "mss", object)
if "vision" not in sys.modules:
    v = types.ModuleType("vision")

    class _Stub:
        tpls = []
        items = []

        def load(self, *a, **k):
            pass

    v.MinimapIcons = v.PickupDetector = _Stub
    v.WorldMap = object
    v.find_arrow = lambda img: None
    sys.modules["vision"] = v

import app  # noqa: E402
from area import ids_in_rect  # noqa: E402

MARKERS = [
    {"id": 1, "k": "chest", "x": 100, "y": 100},
    {"id": 2, "k": "chest", "x": 150, "y": 120, "s": "safe"},   # 도전자의 금고
    {"id": 3, "k": "chest", "x": 500, "y": 500},                # 범위 밖
    {"id": 4, "k": "lost-package", "x": 120, "y": 110},         # 체크할 종류 아님
    {"id": 5, "k": "teleporter", "x": 130, "y": 130},
    {"id": 6, "k": "chest", "x": 200, "y": 200},                # 경계선 위
]


class IdsInRect(unittest.TestCase):
    def test_basic(self):
        self.assertEqual(ids_in_rect(MARKERS, 50, 50, 200, 200, {"chest"}, set()), [1, 2, 6])

    def test_corner_order_does_not_matter(self):
        self.assertEqual(ids_in_rect(MARKERS, 200, 200, 50, 50, {"chest"}, set()), [1, 2, 6])
        self.assertEqual(ids_in_rect(MARKERS, 200, 50, 50, 200, {"chest"}, set()), [1, 2, 6])

    def test_skips_found_and_other_kinds(self):
        self.assertEqual(ids_in_rect(MARKERS, 50, 50, 200, 200, {"chest"}, {1}), [2, 6])
        self.assertEqual(ids_in_rect(MARKERS, 50, 50, 200, 200, {"chest", "lost-package"}, set()), [1, 2, 4, 6])

    def test_empty(self):
        self.assertEqual(ids_in_rect(MARKERS, 0, 0, 10, 10, {"chest"}, set()), [])


class TrackerAreaCheck(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        app.DATA = Path(self.tmp.name) / "data"
        app.CACHE = Path(self.tmp.name) / "cache"
        self.t = app.Tracker()
        self.t.settings["show_kinds"] = ["chest", "teleporter"]   # 아래 테스트들은 상자만 보이는 상태 기준
        self.t.markers = MARKERS
        self.t.by_id = {m["id"]: m for m in MARKERS}
        self.pushed = []
        self.t.push = lambda **m: self.pushed.append(m)

    def tearDown(self):
        self.tmp.cleanup()

    def saved(self):
        return json.loads(self.t.state_file.read_text("utf-8"))

    def test_area_check_and_single_undo(self):
        self.t.mark(3, True, "manual")                 # 평소 체크 하나
        got = self.t.check_area(50, 50, 200, 200)
        self.assertEqual(got, [1, 2, 6])
        self.assertEqual(self.t.found, {1, 2, 3, 6})
        self.assertEqual(self.saved()["found"], [1, 2, 3, 6])   # 저장 형식: 정수 id 목록 그대로
        self.assertEqual(self.pushed[-1], {"type": "found_many", "ids": [1, 2, 6], "on": True, "how": "area"})

        self.t.undo_last()                              # F9 한 번 = 범위 체크 통째로 취소
        self.assertEqual(self.t.found, {3})
        self.assertEqual(self.saved()["found"], [3])
        self.assertTrue(any(m.get("type") == "found_many" and m["on"] is False and sorted(m["ids"]) == [1, 2, 6]
                            for m in self.pushed))

        self.t.undo_last()                              # 다음 F9 = 그 전 체크
        self.assertEqual(self.t.found, set())

    def test_already_found_are_not_in_undo_group(self):
        self.t.mark(1, True, "manual")
        self.assertEqual(self.t.check_area(50, 50, 200, 200), [2, 6])
        self.t.undo_last()
        self.assertEqual(self.t.found, {1})              # 원래 체크해 둔 1번은 남는다

    def test_undo_skips_group_unchecked_by_click(self):
        self.t.check_area(50, 50, 200, 200)
        for i in (1, 2, 6):
            self.t.mark(i, False, "click")             # 하나하나 클릭으로 이미 해제
        self.t.mark(3, True, "manual")
        self.t.undo_last()
        self.assertEqual(self.t.found, set())
        self.pushed.clear()
        self.t.undo_last()
        self.assertEqual(self.pushed[-1], {"type": "toast", "text": "되돌릴 체크가 없어요"})

    def test_empty_area_changes_nothing(self):
        self.assertEqual(self.t.check_area(0, 0, 10, 10), [])
        self.assertEqual(self.t.undo, [])
        self.assertFalse(self.t.state_file.exists())

    def test_area_uses_shown_kinds_not_auto_kinds(self):
        self.t.settings["auto_kinds"] = ["chest"]                        # 자동 체크는 상자만이어도
        self.t.settings["show_kinds"] = ["lost-package", "teleporter"]   # 지도에 보이는 분실 소포는 범위 체크됨
        self.assertEqual(self.t.check_area(50, 50, 200, 200), [4])

    def test_area_all_shown_kinds_except_teleporter(self):
        self.t.settings["show_kinds"] = ["chest", "lost-package", "teleporter"]
        self.assertEqual(self.t.check_area(50, 50, 200, 200), [1, 2, 4, 6])

    def test_api_returns_count(self):
        self.assertEqual(app.Api(self.t).check_area(50, 50, 200, 200), 3)


if __name__ == "__main__":
    unittest.main()
