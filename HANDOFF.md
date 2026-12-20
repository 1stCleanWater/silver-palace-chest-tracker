# 실버팰리스 상자 트래커 — 이어서 작업하기 위한 메모

## 무엇인가
실버 팰리스 파밍용 플로팅 지도(항상 위) + 상자 자동 체크 프로그램. Python + pywebview.
실행: `실행.bat` (또는 `python app.py`). 필요 패키지: pywebview opencv-python numpy mss keyboard pillow

## 파일
- `app.py` — 메인. 데이터 받기, 화면 캡처 루프(worker), 체크 로직, 단축키, 웹 창 API(Api 클래스)
- `vision.py` — WorldMap(SIFT로 미니맵→월드 좌표), PickupDetector(획득 알림 템플릿), MinimapIcons(미니맵 상자 아이콘 색 비교), find_arrow(금색 플레이어 화살표)
- `area.py` — 범위 체크용 순수 계산 `ids_in_rect` (사각형 안 미체크 마커 고르기)
- `regionpick.py` — 화면 멈추고 드래그로 영역 고르기 (서브프로세스)
- `web/index.html` — 플로팅 지도 UI
- `tests/test_area.py` — 범위 체크·되돌리기 단위 테스트 (`python -m unittest discover tests`, 게임 없이 돌아감)
- `web/cache/` — loreden 지도 타일(z4, 12x8 x 512px = 6144x4096), loot.json/move.json, map.png, icons/(Raider King 상자 아이콘)
- `data/state.json` — 체크 기록(found: loreden 마커 id), 설정. `data/features.npz` — 월드맵 SIFT 캐시

## 데이터 출처
- 지도/마커: https://loreden.org/sp-map/ (silvernia.loot.json 등, 좌표 = 6144x4096 지도 픽셀). 사이트 localStorage `lv.sp-map.v1`.found 와 id 호환
- 미니맵 상자 아이콘: https://raiderking.com/wp-content/uploads/2026/12/silver-palace-map-icons/pin-chest_{basic,fine,luxury,festive}.png (64x64 핀, 안쪽 [12:52,12:52] 사용)

## 체크 방식 (단축키)
1. 위치: 미니맵(F6로 영역 지정) → SIFT 매칭 → 금색 화살표 중심을 내 위치로. 위치 보정 기능 있음
2. 이미 먹은 상자: 미니맵에 보여야 할 상자 자리에 아이콘이 연속 4번 없으면 체크 (가장자리 20%, 화살표 주변 13% 제외, 신뢰도 15 미만 무시)
3. 새로 먹은 상자: F7로 획득 알림 템플릿 등록 → 감지 시 가장 가까운 상자 체크 (아직 사용자 등록 안 함)
4. 수동: F8 가까운 상자 체크, F9 되돌리기, F10 감지 켜기/끄기, F11 아이콘 추가 캡처
5. 범위 체크: 지도 창에서 **Shift를 누른 채 드래그** → 초록 점선 사각형 안의 상자를 한 번에 체크
   - 트래커 켜기 전에 이미 연 상자들을 정리하는 용도
   - 대상: 설정의 "체크할 종류"(auto_kinds) 중 "지도에 표시"(show_kinds)로 보이는 것, 아직 체크 안 된 것만. 텔레포터 제외. 도전자의 금고(주황 네모)도 사각형 안에 있으면 체크됨
   - 드래그 중 사각형 안에 들어온 점은 초록 테두리 + "N개 체크" 표시. **Esc**로 취소. 움직이지 않은 Shift+클릭은 평소 클릭처럼 체크/해제
   - **F9 한 번**이면 그 범위 체크 전체가 취소됨 (undo 목록에 id 묶음 하나로 들어감, 이미 체크돼 있던 건 묶음에 안 들어가서 안 풀림)
   - 저장 형식(state.json의 found = 정수 id 목록)은 그대로

## 실제 게임에서 확인된 것
- 위치 인식 신뢰도 65~114, 화살표 기준으로 바꾼 뒤 위치 정확
- 상자 아이콘 있음 0.90 / 없음 0.43 이하 (TM_CCOEFF_NORMED, 원형 마스크, 아이콘 크기 = 미니맵 짧은 변 x 0.154)
- 도전자의 금고(s=="safe")는 미니맵 아이콘이 달라 자동 판단 제외 → F8로 체크, 지도에 주황 네모로 표시
## 남은 일 / 아이디어
- 범위 체크(Shift+드래그) 실제 PC 창에서 확인 (지금은 로직 단위 테스트만 통과)
- 분실 소포·나무상자 등 다른 종류의 미니맵 아이콘 확인 후 추가 (실제 스크린샷 필요)
- 획득 알림(F7) 실사용 검증
- 지하 1~4층 지도 미지원
- 게임이 관리자 권한이면 트래커도 관리자 권한으로 실행해야 단축키 동작
