# BLE RULES (연결 · 등록 · 실차 사실)

코드로 알 수 없는 실차/프로토콜 지식. BLE 계층을 만지기 전에 읽는다.

## 연결 정책

- **[MUST]** 차량 연결의 정본은 **저장된 MAC 직행 + `connectGatt(autoConnect=true)`**. 스캔은 보조 수단이다
  - why: 개발자 실기기(삼성 폰)에서 앱 스캔이 차 광고를 아예 못 받음 — nRF Connect/TePilot은 잡는데 우리 스캔 콜백엔 안 옴(미해결). autoConnect=true는 OS가 기기 출현 순간 붙여줘서 이 문제를 우회함. 2025 Model Y 실차에서 이 방식만 재현 성공
  - ✅ `app/src/main/java/com/wemade/teslamacro/data/gateway/BleVehicleGateway.kt:156` (direct), `:179` (saved)
- **[NEVER]** ScanFilter에 serviceUuid와 deviceName을 함께 걸지 않는다 — 아예 필터 없이 스캔하고 코드에서 거른다
  - why: UUID는 ADV 패킷, 이름은 SCAN_RSP 패킷에 나뉘어 옴. 한 필터에 묶으면 한 패킷 안 동시 매칭을 요구해 영영 못 잡음
  - ✅ `tesla-ble/src/main/java/com/wemade/teslable/TeslaBleScanner.kt` `startScan(emptyList(), ...)`
- **[MUST]** 테파일럿처럼 한 번에 스캔 하나만 연다: 무필터·BALANCED로 legacy 7.5초 후 extended 7.5초
  - why: 같은 갤럭시에서 테파일럿은 발견했지만 기존 3중 동시 스캔은 결과가 0건이었다. 이식 후 실차 재확인 필요 (`TeslaBleScanner.kt`)
  - ✅ `tesla-ble/src/main/java/com/wemade/teslable/TeslaBleScanner.kt`의 순차 스캔
- **[MUST]** Android 12+에서도 `BLUETOOTH_SCAN`·`BLUETOOTH_CONNECT`와 정확한·대략적 위치를 런타임에 함께 요청한다
  - why: `neverForLocation`을 쓰지 않아 위치 권한 선언만으로는 스캔 결과가 보장되지 않는다. 테파일럿도 네 권한을 함께 요청하며, Smart Tesla는 위치를 선언만 하고 12+에서 요청하지 않아 동일 스캔 설정으로도 0건이었다
  - ✅ `app/src/main/java/com/wemade/teslamacro/MainActivity.kt` `runtimePermissionsFor()`
- 광고 이름 후보: `"S" + SHA1(VIN)[:8].hex + [C/D/R/P]` (18자) — `tesla-ble/src/main/java/com/wemade/teslable/TeslaBleSpec.kt`
- **[NEVER]** 페어링 목록의 `Tesla Model …` 주소로 키 연결을 시도하지 않는다. 110B/110E/111E UUID는 음악·통화용 클래식 BT다
  - why: 클래식 BT 주소는 차량 키의 BLE 주소가 아니다.
  - ✅ 저장된 BLE MAC을 사용하는 `app/src/main/java/com/wemade/teslamacro/data/gateway/BleVehicleGateway.kt`
- 차량 닉네임(대소문자 그대로)은 `getBondedDevices()`에서 온다 — 스캔 불필요, BLUETOOTH_CONNECT만 필요 (`TeslaBleScanner.kt:59`)
- **[MUST]** 사용 모드별로 인증 GATT 수명을 가른다 (`StatePoller.decideVehicleConnection`)
  - why: 빈 차의 지속 연결과 휴대폰 키 이탈 잠금 실패가 함께 관찰됐다. 인과관계는 실차 A/B 미확인이다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/data/poll/StatePoller.kt`의 사용 모드별 연결 판정
  - 휴대 모드: 앱 화면·직접 명령이 연결 사유다. 안심운전 자동 실행이 켜져 있으면 전원 상승 뒤
    최대 60초 동안 VCSEC 탑승 상태만 확인한다(연결 최대 2회, 확인 간격 2초).
    첫 미탑승·미확인 응답이나 일시 오류 뒤에도 남은 시간 안에서 확인하고,
    탑승 확인·시간 만료·전원 해제·사용자 연결 해제 시 다시 끊는다.
    그 외 충전 전원·자동 매크로·보호 해제 저장값은 무시한다
  - 거치 모드: 자동 안심운전이 켜져 있으면 전원 상승 뒤 60초 확인 창 안에서 착석을 재확인한다
    (연결 최대 2회, 목표 확인 간격 2초). 첫 미탑승·미확인으로 종료하지 않으며 기존 매크로 조회는 유지한다.
    위치·예보 조회 뒤에도 만료·전원 해제를 재검사해 늦은 탑승 응답을 버린다.
    동기 예보 HTTP가 진행 중이면 실제 연결 해제는 해당 IO 반환까지 늦어질 수 있다.
    자동 안심운전이 꺼져 있어도 자동 매크로가 켜져 있고 활성 문 열림 트리거가 있으면
    같은 60초·연결 최대 2회 예산으로 감시한다(0.9.54). 착석·미착석 응답만으로 끝내지 않는다.
    첫 조회 전에 열린 문은 소급 발동하지 않는다.
    0.9.55부터 문 감시의 GPS·예보는 BLE 폴링과 별도로 조회한다.
    실제 관측한 문 열림에서 위치·예보만 미확인이면 최대 30초 보류 후 모든 조건을 다시 확인한다.
    다른 문 변화로 보류 시간을 늘리지 않으며 전원·수동 해제, 규칙 변경·비활성, 만료 시 폐기한다.
    재개에는 새 차체 응답이 필요하고 이미 확인된 조건 불충족은 소급하지 않는다.
    위치는 2분 이내 측위와 오차 범위까지 반경 안인 경우만 인정하며 저장된 과거 좌표로 대체하지 않는다.
    기존 `MacroEngine.fired`·`ConditionEvaluator.holds`·`VehiclePowerWakeCheck`와
    `PortableBoardingPollTest`의 실제 폴러 fixture를 재사용한다.
    `cachedLocation`의 동기 대기는 문 감시를 멈추므로 해당 경로만 비동기로 분리한다.
    둘 다 없으면 기존처럼 첫 VCSEC 확인으로 끝낸다.
    확인 종료 후에는 탑승이 확인된 동안만 전원을 연결 사유로 쓴다.
    빈 차는 앱 전면·직접 명령·실행 중 매크로·스텔스 충전 1회가 없으면 연결을 끊는다.
    스텔스 충전 1회는 대기·실행·전류 원복 동안만 보호를 미루고 끝나면 기존 설정으로 돌아간다
  - `지금 연결 끊기`는 실행 중 매크로를 멈추고, 다음 앱 열기·직접 명령·차량 전원 상승까지 재연결을 막는다
  - why: 앱 키가 빈 차에 계속 연결된 상태와 공식 휴대폰 키의 이탈 잠금 실패가 함께 관찰됐다.
    인과관계는 아직 실차 A/B 미확인이므로 직접 잠금 명령 버그로 단정하지 않는다.
- **[MUST]** 보호 모드에서 10분 이상 전원이 끊겼다 복귀하면 첫 신선한 VCSEC 응답을 새 탑승
  세션으로 판정한다. 10분 미만은 기존 세션을 이어가 탑승 중 안심운전 재실행을 막는다.
  - why: 짧은 전원 복귀를 새 탑승으로 오판하면 안내가 중복 실행된다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/data/poll/StatePoller.kt`의 전원 복귀 판정

## 도메인 · 요청 규율

- 음성·런처 빠른 명령은 앱 상단에 대기 상태와 취소 버튼을 표시한다(0.9.59).
  `QuickActionRequests`가 취소와 `gateway.send`/매크로 실행 진입을 같은 잠금으로 결정한다.
  연결 대기 중 취소 성공이면 명령을 보내지 않는다. 전송 처리 진입 뒤에는 취소 버튼을 숨기고 철회를 보장하지 않는다.
  스마트싱스는 기존 설정 유효시간(10~600초), 그 외 빠른 명령은 수신부터 120초를 적용한다.
  기존 `CommandDeadline`/`ensureCommandActive`와 연결 사용권 정리 경로를 유지하며 프로세스 재시작 뒤 대기 요청을 재생하지 않는다.
  단위 테스트는 취소/전송 경합과 늦은 연결을 검증한다. 실제 차량 개폐 및 UI 표시 시점은 실차 미확인이다.

- 도메인 2개: **VCSEC**(잠금/개폐 — 차가 자는 중에도 동작) / **INFOTAINMENT**(공조/시트 — 차가 깨어 있어야) — `tesla-ble/src/main/java/com/wemade/teslable/TeslaClient.kt:100`
- **[NEVER]** BLE 요청을 병렬로 보내지 않는다 — requestLock 직렬화가 응답 매칭의 유일한 안전장치
  - why: VCSEC 응답엔 request_uuid가 비어 옴. `matchesRequest`가 빈 uuid를 무조건 매칭으로 처리하므로(`TeslaClient.kt:271`), in-flight 요청이 둘이면 응답이 뒤바뀐다
  - ✅ `tesla-ble/src/main/java/com/wemade/teslable/TeslaClient.kt`의 `requestLock`
- **[NEVER]** 프로토콜 정답 벡터(루트 `ARCHITECTURE.md` 고정 목록)와 `ProtocolVectorTest.kt` 기대값을 바꾸지 않는다
  - why: 테슬라 공식 규격 벡터. 틀리면 코드가 틀린 것
  - ✅ `tesla-ble/src/test/java/com/wemade/teslable/crypto/ProtocolVectorTest.kt`의 기대값 유지

## 등록(카드키) 흐름

- **[MUST]** 등록 완료 판정은 "요청 전송 성공"이 아니라 **카드 태그 후 VCSEC 핸드셰이크 성공**(verifyEnrollment 폴링, 3초×30회=90초 창)
  - why: 전송 성공을 완료로 치면 태그 안내 전에 화면이 넘어가는 버그가 실제로 있었음
  - ✅ `app/src/main/java/com/wemade/teslamacro/feature/pairing/PairingViewModel.kt:227`
- **[MUST]** VIN 저장(isPaired)과 키 등록 완료(isEnrolled)는 별개 플래그 — VIN은 등록 첫 단계에서 저장된다
  - why: VIN 입력만으로는 카드키 핸드셰이크가 완료되지 않는다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/data/settings/SettingsStore.kt:29`

## 실차 사실 (2025 Model Y Juniper 검증)

| 항목 | 상태 |
|---|---|
| 직행 연결 + 카드키 등록 + 시트 제어(INFOTAINMENT) | ✅ 실차 확인 |
| 온도/배터리 읽기 값 표시 | ⚠️ 0.3.9 수정(matchesRequest 완화 + 접속 시 전체 읽기) 후 실차 미확인 |
| 앱 자체 스캔으로 차 발견 | ❌ 미해결 — 직행 연결로 우회 중 |
| 좀비 GATT 워치독(3연속 전멸 시 강제 재연결, 0.8.2) | ⚠️ 실차 미확인 — 밤샘 후 아침 탑승 시나리오로 검증 필요 |
| 거치 모드 전원 상승 후 최대 60초 착석 재확인(0.9.33) | ⚠️ 실차 미확인 — 앱을 열지 않은 상태에서 늦은 착석·네이버 자동 안내 확인 필요 |
| 거치 문 열림 매크로 전원 복귀 후 60초 감시(0.9.54) | ⚠️ 실차 미확인 — 늦은 문 열림·위치 조건·네이버 실행 로그 확인 필요 |
| 문 순서·늦은 착석·GPS/예보 비동기 확인·과거 위치 차단(0.9.55) | ⚠️ 실차 미확인 — 로컬 엔진/폴러 회귀 테스트 통과, 실제 문 감지와 지도 화면 표시 확인 필요 |
| 사용 모드별 휴대폰 키 간섭 방지(빈 차 확인 후 GATT 종료) | ⚠️ 실차 미확인 — 거치/휴대 모드 설정 후 이탈 잠금 A/B 필요 |
| 차량 변경 시 VIN·BLE 주소 원자 저장, 이전 차량 연결 재사용 방지·페어링 취소(0.9.126) | 실차 미확인 — 저장 상태 전환은 로컬 검증, 차량 검색·직접 연결·카드키 승인 중 취소는 실차 확인 필요 |

- 실차 연결은 아직 BLE이므로 **차 근처(~수십 m)에서만** 동작한다.
  음성/바로가기 단일 명령은 토큰 등록 후 Fleet를 선택할 수 있다. 직접 조작·자동 매크로·폴링은 BLE를 유지한다.
  0.9.68부터 음성/바로가기는 실제 차량 GATT와 명령 클라이언트가 있으면 BLE를 우선 사용한다.
  음악·통화용 블루투스 연결과 시뮬레이터는 BLE 우선 조건이 아니다. 미연결이면 기존 Fleet 설정을 따른다.
  경로는 전송 전에 한 번만 고르며 실패 뒤 다른 경로로 재전송하지 않는다. 연결 해제 경합은 기존 BLE 재연결·유효시간을 따른다.
  Fleet는 서버 대기열을 사용하며 자동 깨우기/서버 취소는 지원하지 않는다. 접수 뒤에는 결과 확인만 중단한다.
  BLE 우선 선택과 진동 모드 확인음은 로컬 검증 대상이며 실제 차량·스피커·진동 출력은 사용자 로그 전까지 미확인이다.
  토큰 저장·전송 계약 및 미검증 안전 조건은 [FLEET_QUEUE_PREP.md](../tasks/FLEET_QUEUE_PREP.md)를 따른다.
  서버는 `https://tesla.choondoggy.com`, 구현 범위·남은 계약·효과음 정책은 [FLEET_CLIENT.md](../tasks/FLEET_CLIENT.md)를 따른다.
- 좌석 통풍/열선 상태는 차에서 읽을 수 없다 → `SeatStore`에 클라 저장, 통풍/열선은 상호배타 토글(반대 모드 끄는 명령 동시 전송), 운전석·동승석은 통합 컨트롤 — `app/src/main/java/com/wemade/teslamacro/feature/dashboard/DashboardViewModel.kt:152`

## 좌석 기본 자동화 (0.9.70)

- 운전석/조수석은 각 문 열림과 P단에서만 켠다. 통풍은 외부 30/26/23℃ 또는 실내 29/25/22℃ 이상에서 3/2/1단 중 높은 단계 하나를 고른다.
- 두 온도를 모두 읽기 전에는 추측하지 않는다. 열선은 외부 ≤12℃ AND 실내 ≤18℃일 때 2단으로 900초 켠 뒤 끈다.
- 주행(D)을 관측한 뒤 P단에서 운전석 문이 열리면 양쪽 통풍·열선을 끄고 기존 좌석 타이머를 취소한다. 하차 중에는 탑승 프리셋이 켜지지 않는다.
- 하차 문을 본 뒤 P단·양 앞문 닫힘·운전자 부재가 확인되면 다음 탑승을 허용한다. 앱 재시작/폴링 공백 뒤에는 과거 주행을 추측하지 않는다.
- `Signal`·`MacroEngine`·`MacroRunner`·`RuleStore`의 기존 판정/실행/프리셋 추가 경로를 사용한다. 자동 실행은 기존 거치 모드·자동화 설정에 따른다.
- 손대지 않은 옛 여름/겨울 탑승 프리셋만 교체한다. 사용자 수정본과 삭제한 새 프리셋은 보존한다.
- 온도 경계·좌석별 문·주행 후 종료·900초 타이머는 로컬 검증 대상이다. 실제 문/기어 관측과 좌석 동작은 실차 로그 전까지 미확인이다.

## 민감정보

- **[NEVER]** 사용자 실 VIN을 코드·테스트·문서·로그 샘플에 넣지 않는다
  - why: VIN은 차량 식별 개인정보. 저장은 기기 내 DataStore에만
  - ✅ 테스트 더미는 `5YJS0000000000000` (`tesla-ble/src/test/java/com/wemade/teslable/TeslaBleSpecTest.kt:15`)

## 보닛 바로가기 요청 수명 (0.9.34)

- `open_frunk` 바로가기는 서비스 전달 시점부터 최대 120초 동안 저장 주소 연결을 재시도하고,
  연결 뒤 기존 차량 깨우기·P단 조회를 수행한다. P단 조회 무응답은 남은 수명 안에서 재확인한다.
- 절전 시간을 포함한 단조시계로 만료를 계산하고 실제 GATT 쓰기 직전에도 검사한다.
  만료 뒤 신규 전송은 차단하지만 이미 차량에 제출한 명령은 회수할 수 없다.
- 성공·실패·만료 뒤 직접 명령 연결 사용권과 wake lock을 해제한다.
- 보닛 개방 명령 자체는 재시도하지 않는다. 다른 바로가기·저장 매크로 수명은 기존대로다.
- 실차 접근·잠든 차량 깨우기·120초 초과 후 미실행은 사용자 로그 확인 전까지 미확인이다.
