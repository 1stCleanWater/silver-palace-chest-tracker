"""범위 체크: 지도에서 고른 사각형 안의 마커 고르기 (화면/게임과 상관없는 순수 계산)."""


def ids_in_rect(markers, x1, y1, x2, y2, kinds, found):
    """사각형(지도 픽셀, 꼭짓점 순서 상관없음) 안에 있는 미체크 마커 id 목록.

    kinds 에 든 종류만 고르고, 이미 found 에 있는 것은 뺀다. 경계선 위도 포함.
    """
    left, right = min(x1, x2), max(x1, x2)
    top, bottom = min(y1, y2), max(y1, y2)
    return [m["id"] for m in markers
            if m.get("k") in kinds and m["id"] not in found
            and left <= m["x"] <= right and top <= m["y"] <= bottom]
