# PITFALLS (증상 → 원인 → 처방)

## BLE

- **Symptom:** 앱 스캔에 차가 안 잡힘 — nRF Connect/TePilot에서는 바로 보임
  - Cause: 3중 동시 스캔을 단일 스캔으로 바꾼 뒤에도 0건. 테파일럿은 Android 12+에서 BLE 두 권한과 위치 두 권한을 함께 요청하지만 Smart Tesla는 위치를 manifest에 선언만 하고 런타임 요청에서 빠뜨림
  - Fix: 테파일럿과 같은 네 권한을 함께 요청하고 단일 무필터 BALANCED 스캔을 legacy → extended 순서로 실행. 이식 후 실차 재확인 필요 — [BLE_RULES.md](ai-rules/BLE_RULES.md) 연결 정책

- **Symptom:** 스캔 0대 뒤 `Expected at least one element matching the predicate`로 연결 실패
  - Cause: 빈 스캔 Flow가 정상 종료됐는데 `first {}`가 예외를 던져 후보 없음 처리까지 못 감
  - Fix: `firstOrNull {}`로 받아 후보 0대 안내와 정상 실패 흐름을 계속 탄다 — `BleVehicleGateway.kt`

- **Symptom:** VCSEC 명령(잠금 등)이 계속 "응답 시간 초과"
  - Cause: VCSEC 응답에 request_uuid가 비어 와서 엄격 매칭이 전부 버림
  - Fix: `tesla-ble/src/main/java/com/wemade/teslable/TeslaClient.kt:271` 빈 uuid 허용 폴백 유지 + 요청 직렬화(requestLock) 절대 깨지 말 것

- **Symptom:** 등록 실패했는데 설정 화면에 VIN이 남아 있음
  - Cause: VIN 저장을 등록 완료로 오인 — VIN은 첫 단계에서 저장됨
  - Fix: isPaired(VIN)와 isEnrolled(키 등록) 분리 유지 — `app/src/main/java/com/wemade/teslamacro/data/settings/SettingsStore.kt:29`

- **Symptom:** 카드키 태그 안내가 안 뜨고 등록이 그냥 넘어감
  - Cause: "등록 요청 전송 성공"을 완료로 처리 (과거 실버그)
  - Fix: verifyEnrollment 폴링으로 태그 대기 — `app/src/main/java/com/wemade/teslamacro/feature/pairing/PairingViewModel.kt:227`

- **Symptom:** "GATT 끊김" 후 "읽기 실패: 연결되어 있지 않다"가 몇 분씩 반복되고 재연결을 안 함
  - Cause: 링크가 끊겨도 linkState가 Ready로 남아 폴러가 재연결 분기에 못 들어감
  - Fix: 읽기/전송 길목의 `ensureLinked()`가 링크 생사를 확인해 상태를 내린다 — `app/src/main/java/com/wemade/teslamacro/data/gateway/BleVehicleGateway.kt`

- **Symptom:** VIN 없이도 "연결 성공"이 떠서 등록이 통과됨
  - Cause: `useRealVehicle()` 미호출 — 시뮬레이터 게이트웨이가 가짜 성공 반환
  - Fix: 등록 시 실차 게이트웨이 교체 — `app/src/main/java/com/wemade/teslamacro/di/AppContainer.kt:74`

- **Symptom:** 아침에 타보니 데이터 갱신이 멈춰 있고 매크로도 침묵 — VIN 재등록해야 복구 (실차 2026-08-13)
  - Cause: 좀비 GATT — 밤새 BT 절전 후 GATT는 "연결됨"인데 차는 무응답. `ensureLinked`는 isConnected만 봐서 못 잡고, 재등록은 게이트웨이를 새로 만들어서 우연히 고쳐진 것
  - Fix: 읽기가 사이클 통째로 3연속 전멸하면 강제 disconnect → 재연결 — `app/src/main/java/com/wemade/teslamacro/data/poll/StatePoller.kt` 워치독 (0.8.2, 실차 미확인)

- **Symptom:** 페어링된 기기 목록의 테슬라 주소로 직접 연결하면 30초 타임아웃만 반복 (실차 확인 2026-08-13)
  - Cause: 블루투스 페어링 목록의 테슬라는 **음악·통화용 클래식 BT 주소**다 (uuids에 110B/111E 등 오디오 프로파일). 키 연결용 BLE(VCSEC) 주소는 별개이고 페어링 목록에 안 나온다
  - Fix: nRF Connect에서 `S<VIN해시>C` 이름을 찾아 키 연결용 BLE 주소를 확인한다

## 빌드 / 테스트

- **Symptom:** `./gradlew test` success does not prove visual correctness; ordinary tests previously also generated unwanted images.
  - Cause: Paparazzi test bodies can render reports without record/verify tasks, but do not compare baselines. Rendering tests are now excluded by default in `app/build.gradle.kts`.
  - Fix: Keep `./gradlew test` non-rendering by default. Use minimal screenshots only for an explicit request or a necessary final review after layout/visual UI changes; finish edits first and inspect representative affected screens once. Repeat only after fixing observed failures or subsequent relevant changes. Review may consume image tool results, but user-facing delivery requires an explicit show/send request. Report observed results in text; optional snapshot omission alone does not block release, but observed failures do — [CLI snapshot policy](../AI_RULES.md), [release steps](ai-rules/tasks/RELEASE_BUILD.md).

- **Symptom:** combine에 flow를 하나 더 넣었더니 컴파일 에러
  - Cause: Kotlin combine 타입 안전 오버로드는 5-arg까지
  - Fix: 부수 상태를 private data class로 묶어 중첩 combine — `app/src/main/java/com/wemade/teslamacro/feature/dashboard/DashboardViewModel.kt:62`

- **Symptom:** 실기기에 APK가 설치 안 되거나 universal APK를 못 찾음
  - Cause: ABI split만 있고 universal 미생성
  - Fix: `app-arm64-v8a-debug.apk`를 쓴다 — `app/build.gradle.kts:24`

## 런타임

- **Symptom:** 앱 재시작 뒤 같은 매크로가 쿨다운을 무시하거나 실행 중 재발동이 쿨다운을 계속 미룸
  - Cause: 폴러 메모리에만 기록하고 러너가 중복 요청을 거절하기 전에 시각을 갱신함
  - Fix: `MacroRunner.launch`의 수락 시점에 기존 `StatePoller.recordFired`를 호출하고 기존 `SettingsStore.edit`로 기록을 원자 저장한다(0.9.56). 복구는 `StatePoller.loop`, 회귀 검증은 `MacroCooldownSettingsTest`·`PortableBoardingPollTest`. 일부 명령이 적용됐을 수 있어 실패 후 쿨다운 해제·전체 재시도는 하지 않는다.

- **Symptom:** 안내 실패나 조건 대기 시간 초과가 있었는데 마지막 로그만 보면 완료로 보임
  - Cause: 개별 실패와 최종 종료 결과를 구분하지 않음
  - Fix: 기존 `MacroRunner` 단계 실행 함수를 재사용해 실패·시간 초과 개수를 최종 로그에 남긴다(0.9.56). 조건 대기의 시간 초과 후 계속 진행 의미와 안내 요청/실제 화면 표시 구분은 유지한다.

- **Symptom:** 빅스비 루틴의 "앱을 열거나 앱 동작 바로 실행"에 `Smart Tesla 열기`만 보임
  - Cause: APK의 정적 바로가기는 삼성 루틴 목록에 앱 동작으로 수집되지 않음 (갤럭시 실기기 2026-09-02)
  - Fix: `MacroShortcutPublisher`가 저장 매크로를 런타임 동적 바로가기로 발행한다. 시스템 슬롯이 적으면 수동 매크로를 우선한다 (0.9.7, 실기기 미확인)

- **Symptom:** 빅스비 루틴에서 보닛 열기를 수동 실행해도 차량과 진단 로그가 모두 조용함
  - Cause: `Theme.NoDisplay`인 `QuickActionActivity`가 BLE 연결이 끝날 때까지 `finish()`를 미뤄 Android가 `onResume`에서 강제 종료함. 직접 명령은 수신·결과 로그도 없었음
  - Fix: 숨은 화면은 요청을 `MacroService`에 넘기고 즉시 종료한다. 서비스가 명시적 사용자 요청으로 연결·명령을 처리하며 수신/성공/실패를 모두 진단 로그에 남긴다

- **Symptom:** 빅스비 보닛 열기 요청은 수신됐지만 `기어=null`로 차단됨
  - Cause: 보닛 안전검사가 잠든 차량의 인포테인먼트에 곧바로 DRIVE 상태를 요청해, 차량을 깨우기도 전에 조회 실패를 P단 아님으로 처리함
  - Fix: 기존 `sendInfotainmentAwake()` 경로로 DRIVE 상태를 읽는다. 첫 조회가 실패하면 VCSEC으로 차량을 깨우고 재조회하며, 끝까지 P단을 확인하지 못했을 때만 차단한다

- **Symptom:** 온도/배터리가 "--"로 남음 (제어는 됨)
  - Cause: 0.3.9 이전엔 유휴 폴링이 VCSEC만 읽음 + 응답 매칭이 INFOTAINMENT 읽기를 버림
  - Fix: 접속 시 전체 읽기 + matchesRequest 완화로 수정됨. 실차 재발 시 DiagLog 덤프부터 — 실차 미확인 항목([BLE_RULES.md](ai-rules/BLE_RULES.md) 표)

- **Symptom:** 배터리·온도·시트가 실제 차량 값과 다르게 멈춰 있음 (예: 실제 92%인데 94% 표시)
  - Cause: 평상시 폴링이 VCSEC(차체)만 읽음 — 접속 때 한 번 읽은 값이 계속 표시됨
  - Fix: 탑승 중(isUserPresent)에는 CLIMATE·CHARGE도 갱신 — `app/src/main/java/com/wemade/teslamacro/data/poll/StatePoller.kt` 카테고리 선택. 빈 차는 여전히 VCSEC만 (차 재우기)

## 스텔스 충전

- **Symptom:** 스텔스 충전을 끄거나 충전이 멈췄는데 전류를 계속 흔듦 / 조건이 다시 참이 돼도 재개 안 함
  - Cause: `runLoop()`이 무한 `delay`에 갇혀 있어, 평범한 `collect`면 on/off 신호의 다음 값을 못 받는다
  - Fix: `collectLatest`로 수집해 조건이 false로 바뀌면 실행 중이던 `runLoop`을 취소 — `app/src/main/java/com/wemade/teslamacro/data/charge/StealthChargeController.kt:46`
- **Symptom:** 16A 이하 충전기에서 지나치게 낮은 전류가 오래 유지되거나 충전이 끝난 뒤 앱 키 연결이 남음
  - Cause: 5A~32A 전체 범위 난수와 계속 켜지는 설정이 실제 충전기 상한·휴대폰 키 보호 수명과 맞지 않음
  - Fix: 차량 상한의 위쪽 25%만 사용하고, 다음 충전 1회가 끝나면 원래 전류를 복구한 뒤 설정을 끄고 연결 정책을 재적용한다

## 문서 드리프트

- **Symptom:** 루트 `ARCHITECTURE.md` 디자인 절(다크 4단계, #3E6AE1, 그림자 0)이 코드와 다름
  - Cause: 0.4.x 토스 라이트 리디자인이 문서에 미반영
  - Fix: 디자인은 `app/src/main/java/com/wemade/teslamacro/ui/theme/Color.kt`가 정본 — [CODING_RULES.md](ai-rules/CODING_RULES.md) UI 절

## 배경에서 다른 앱 화면이 안 뜬다 (지도 안내가 조용히 실패)

**0.9.35 대응**: `키가드잠금=true` 또는 `기기잠금=true`이면 내부 인증 Activity에서 화면을 켜고 시스템 잠금 해제를 요청한다.
두 값이 모두 false인 것을 콜백·실행 이어가기·외부 전달 직전에 확인한다.
같은 안심운전 URI를 Activity가 살아 있는 동안 전달하며 신뢰 기기 등록은 요구하지 않는다.
0.9.32는 `기기잠금`만 검사해 키가드가 남은 상태에서도 배경 직접 실행으로 빠졌다.
실차 09-11 00:09에는 화면 꺼짐·키가드=true·기기잠금=false에서 전달 로그만 남고 네이버가 표시되지 않았다.
분기 누락은 코드로 확인했지만 OS 차단과 네이버 내부 종료 중 실제 원인은 기기 로그로 확정되지 않았다.
인증 취소·60초 만료·프로세스 재시작 뒤 오래된 알림은 실행하지 않는다.
인증 화면의 자동 표시가 지연되면 같은 요청의 알림에서 이어갈 수 있다(알림 허용 필요).
고정 3초 홈 전환과 해당 설정은 제거했다. 시스템 전달 로그는 여전히 실제 안심운전 시작 증거가 아니다.
단위 테스트는 요청 수명, 스냅샷은 안내 화면을 검증하며 삼성 기기 인증·네이버 실제 시작은 실기기 확인 대상이다.

**0.9.31 점검**: 설정 → 주행에서 실행 방식을 고르고 `10초 뒤 실행 점검`을 누른 뒤
화면을 잠근다. 예약은 서비스가 유지하며 전체 진단은 두 통로를 순서대로 호출한다.
점검은 홈 전환을 생략하고 화면 켜짐·잠금·대상 앱 버전을 실행 시각과 함께 기록한다.
전체 진단에서 관찰한 성공은 다음 점검에서 각 통로를 단독 실행해 구분한다.
실제 탑승 자동 실행은 기존대로 한 통로만 호출하며, BLE 확인과 실행 전달 로그를 따로 본다.

**증상**: 매크로가 정상 발동하고 진단 로그에 `네이버 지도 안내 실행 요청 → …`까지 찍히는데 지도가 안 뜬다.
앱을 한 번 열어보면 그때는 뜬다.

**원인**: 안드로이드 14부터 `SYSTEM_ALERT_WINDOW` 권한을 **가지고만 있는 것으로는** 배경 실행 예외가 안 열린다.
실제로 떠 있는 창이 있어야 한다. 권한만 믿고 `startActivity`를 부르면
**예외도 안 나고 그냥 무시된다** — `runCatching`이 성공으로 판정해 로그가 거짓말을 한다.

**증거 (0.8.31 실차)**: 앱을 최근에 켠 뒤(업데이트 설치 직후·설정 만진 직후)에는 떴고,
배경에 55분 있었을 때는 안 떴다. 포그라운드 유예 시간에만 통하고 있었다.

**0.8.32 대응의 한계 (0.9.5 실차)**: 1×1 투명 창은 `addView`가 성공해도 배경 화면 전환 예외를
안정적으로 열지 못했다. 저녁 로그에서 서비스·매크로·인텐트 요청이 모두 정상인데 화면만 안 떴다.

**대응 (0.9.6)**: `NaverNavigator.launchFromBackground()` — 실제 보이는 작은 안내 창을 올리고
500ms 뒤 인텐트를 던진다. 화면 전환 판정이 끝나도록 1초 더 유지한 뒤 내린다.
`startActivity` 성공은 화면 표시 증명이 아니므로 로그도 `안내 실행 요청`으로 정확히 적는다.

**Android 14+ 추가 대응 (0.9.18)**: 보이는 오버레이 위에서 `PendingIntent`를 보내고,
송신자·생성자의 background activity start 모드를 `ALLOWED`로 명시한다.
resolve된 대상 Activity와 전달 방식을 로그에 남기되, 시스템 전달을 화면 표시 성공으로 부르지 않는다.

**교훈**: `startActivity`가 예외를 안 던졌다고 화면이 떴다는 뜻이 아니다.
배경 실행은 조용히 무시되는 게 기본값이다.
