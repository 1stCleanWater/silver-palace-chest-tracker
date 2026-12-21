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
   - 대상: "지도에 표시"(show_kinds)로 보이는 종류 전부(보물상자·분실 소포·수집품·문서 등), 아직 체크 안 된 것만. 텔레포터 제외. "체크할 종류"(auto_kinds)와는 무관. 도전자의 금고(주황 네모)도 사각형 안에 있으면 체크됨
   - 드래그 중 사각형 안에 들어온 점은 초록 테두리 + "N개 체크" 표시. **Esc**로 취소. 움직이지 않은 Shift+클릭은 평소 클릭처럼 체크/해제
   - **F9 한 번**이면 그 범위 체크 전체가 취소됨 (undo 목록에 id 묶음 하나로 들어감, 이미 체크돼 있던 건 묶음에 안 들어가서 안 풀림)
   - 저장 형식(state.json의 found = 정수 id 목록)은 그대로

6. 미니맵 판단 속도: 0.25초마다, 연속 3번 안 보이면 체크 (말 타고 지나가도 잡히게)
7. 미니맵 맞춤 보기: 상단 "미니맵" 버튼 → 트래커 지도가 게임 미니맵과 같은 축척·회전으로 내 위치를 따라감 (pos 메시지의 a=회전, s=지도px/미니맵px, devicePixelRatio 보정). 휠로 크기 배율, 끌면 보통 보기로. 이 보기에서는 Shift 범위 체크 막음
8. 큰 지도(M) 점 표시: M 누르면 bigmap_loop 가 화면(미니맵·트래커 창은 검게 가림)을 SIFT(nfeatures 1200, 960px 폭)로 월드맵에 맞춰 화면→지도 변환을 구하고, overlay.py(투명·클릭 통과 tkinter 창, stdin JSON)로 안 먹은 점을 그림. 약 0.14초/회. 3번 연속 실패하면(지도 닫힘) 숨김. M/Esc 로 끔
   - 합성 화면 테스트: 축척 0.3~3배에서 12/12, 점 위치 오차 화면 1px 이하, 지도 아닌 화면은 인식 안 함. 실제 게임 큰 지도로는 아직 미확인

9. 분실 소포 미니맵 판단: icons/lost_package_minimap.png (사용자 실제 미니맵 캡처, 미니맵 짧은 변 182px 기준). 흰 그림+둘레만 마스크로 비교, 기준은 icon_threshold-0.10 (없는 곳 최고 0.55, 있는 곳 최소 0.71). 종류마다 아이콘을 한 번 본 뒤에만 체크(icon_kinds_ok)

## 실제 게임에서 확인된 것
- 위치 인식 신뢰도 65~114, 화살표 기준으로 바꾼 뒤 위치 정확
- 상자 아이콘 있음 0.90 / 없음 0.43 이하 (TM_CCOEFF_NORMED, 원형 마스크, 아이콘 크기 = 미니맵 짧은 변 x 0.154)
- 도전자의 금고(s=="safe")는 미니맵 아이콘이 달라 자동 판단 제외 → F8로 체크, 지도에 주황 네모로 표시
## 남은 일 / 아이디어
- 범위 체크(Shift+드래그): 실제 창에서 동작 확인됨
- 큰 지도(M) 점 표시·미니맵 맞춤 보기 실제 게임에서 확인
- 분실 소포·나무상자 등 다른 종류의 미니맵 아이콘 확인 후 추가 (실제 스크린샷 필요)
- 획득 알림(F7) 실사용 검증
- 지하 1~4층 지도 미지원
- 게임이 관리자 권한이면 트래커도 관리자 권한으로 실행해야 단축키 동작

## 안드로이드판 / Kotlin 이전 (app-kotlin/)
- 구조: `core` (순수 Kotlin + OpenCV 자바 API, PC·안드로이드 공용) + `android` (앱). PC판도 나중에 core 를 쓰는 Compose Desktop 으로 옮길 예정
- core: Vision.kt (WorldMap SIFT·locate, MinimapIcons, findArrow, **findMinimap 자동 찾기**), Tracker.kt (파이썬 app.py 의 판단 로직 그대로), Model.kt
- 테스트: `./gradlew :core:test` — 실제 스크린샷 4장으로 위치·아이콘 점수·미니맵 자동 찾기 확인 (파이썬판과 결과 동일)
- 안드로이드: MediaProjection 으로 0.25초마다 캡처 → 미니맵 자동 찾기 → core.step. 게임 위 오버레이(FloatingMap)는 내 위치 중심, 미니맵과 같은 방향
- 빌드: `./gradlew :android:assembleDebug` (Android SDK 경로는 local.properties 의 sdk.dir, compileSdk 37.2). APK → app-kotlin/dist/
- 아직 실제 폰에서 확인 안 함. 폰 미니맵 아이콘 크기 비율(0.154)·분실 소포 아이콘이 PC와 같은지 확인 필요
- 0.4 (2026-12-21): 게임 위 지도 창이 안 옮겨지던 문제 수정 — 막대 터치 리스너가 ACTION_DOWN 에서 false 를 돌려줘서 MOVE 가 안 들어왔음. 이제 막대나 지도를 한 손가락으로 끌면 창이 옮겨지고(두 손가락은 확대), 화면 밖으로 안 나가게 맞춤. 처음 위치는 지금 화면(가로) 기준 오른쪽 위 (전에는 세로 폭 기준이라 가로 화면에서 가운데쯤에 떴음)
- 0.4: '지도' 탭에서 내 위치 따라가기 중 천천히 끌면 지도가 다시 내 위치로 돌아오던 문제 수정 (한 손가락으로 끌면 바로 따라가기 끔, 위쪽 칩으로 다시 켬)
- 0.4: 지도 데이터 받기: 조각마다 4번까지 다시 받기, .part 로 받은 뒤 이름 바꾸기, 실패하면 '다시 시도' 버튼 (받은 조각은 건너뜀)
- 이 환경에는 Android SDK 가 없어 0.4 변경은 빌드 확인 못 함 → PC에서 `./gradlew :android:assembleDebug` 로 확인
