# 오프라인 단속 안내 다각도 테스트·수정 결과

## 요약

집중 검증 46건 PASS / 0 FAIL / 0 SKIP이며, 재현된 위치·센서 판정 결함과 추가 필수 방어 로직을 수정했다.
<!-- UNIT_COUNTS PASS=46 FAIL=0 SKIP=0 -->

Kotlin 38개 테스트 메서드와 Python 8개 테스트 메서드를 센 수치다.
메서드 내부의 288개 방향·거리 조합과 센서 12종은 별도 건수로 중복 합산하지 않았다.
전체 게이트는 app 418 + BLE 30개를 debug/release 양쪽에서 통과했다(총 896개 결과, 실패·오류·건너뜀 0).
BLE 60개 결과는 코드 변경이 없는 UP-TO-DATE 캐시이며 app 836개는 이번 게이트에서 실행됐다.

## 대상

기준 커밋은 `8f0612c321f9ea1e7f7152e136176399c9086c83`, 최종 빌드는 0.9.77 / 190이다.

| 파일·심볼 | 변경·재사용 |
|---|---|
| `app/src/main/java/com/wemade/teslamacro/data/location/SpeedMeter.kt:69` `kphOf` | 기존 변환기를 재사용하되 누락·비정상 속도를 0 대신 null로 처리 |
| `app/src/main/java/com/wemade/teslamacro/data/location/SpeedMeter.kt:73` `isFreshLocation`, `freshSpeedKph` | 기존 변환기는 시각·정확도를 검증하지 않아 좁은 공통 검증 추가 |
| `app/src/main/java/com/wemade/teslamacro/data/safety/SafeDriveGuide.kt:39` `start`, `onLocation`, `stop` | 실제 측정시각 기준 만료, 센서 누락 상태, 목록 오류, 첫 경보와 간격 |
| `app/src/main/java/com/wemade/teslamacro/domain/safety/SafetyAlert.kt:74` `isOverSpeed` | 기존 공통 판정 재사용, GPS 속도 공유·충돌 제한속도 배제·설정 범위 제한 |
| `app/src/main/java/com/wemade/teslamacro/domain/safety/CameraIndex.kt:20` | 유효 데이터 존재 검사, 같은 좌표의 제한속도 충돌 표시 |
| `app/src/main/java/com/wemade/teslamacro/domain/macro/ConditionEvaluator.kt:69` `distanceMeters` | 기존 하버사인 거리 계산 그대로 재사용 |
| `app/src/main/java/com/wemade/teslamacro/service/MacroService.kt:123` `watchSpeedOverlay` | 수신 콜백 외에도 1초 주기로 HUD 만료·안내 상태 반영 |
| `app/src/main/java/com/wemade/teslamacro/feature/dashboard/DashboardViewModel.kt:135` | 안내 중 표시 속도와 경보를 같은 GPS로 통일 |
| `app/src/main/java/com/wemade/teslamacro/MainActivity.kt:379` | Android 12+ 위치 재요청 시 FINE/COARSE 함께 요청 |
| `tools/update_safety_cameras.py:23` `convert` | 무한대 예외·소수 속도 절삭 방지 |

의존성 추가·업그레이드와 실제 공공데이터 번들 변경은 없다.

## 케이스 표

아래 표의 actual은 실행한 assertion의 결과이며, 실제 기기·스피커 출력이나 도로의 진실성을 뜻하지 않는다.

| type | # | angle | input | expected | actual | verdict |
|---|---|---|---|---|---|---|
| UNIT | 1 | boundary | 제한 80, 속도 82/84, 허용 3 | false/true | false/true | PASS |
| UNIT | 2 | boundary | 제한 100, 허용 0/5/30, 경계 직전/도달 | 경계부터 경보 | 경계부터 경보 | PASS |
| UNIT | 3 | empty | 기본 SafetyState | ready=false | false | PASS |
| UNIT | 4 | missing | 제한속도 없는 보호구역 | 과속 false | false | PASS |
| UNIT | 5 | boundary | 현재/5초 직전/5초/미래/음수/Long 극값 | 유효 2, 나머지 거부 | 예상과 일치 | PASS |
| UNIT | 6 | empty | 후보 없음, 120km/h | 과속 false | false | PASS |
| UNIT | 7 | happy | 제한 80, 75/90km/h | false/true | false/true | PASS |
| UNIT | 8 | boundary | 공유 GPS 84.99/85, null, stalled, 잘못된 허용치 | 공통 경계·0~30 보정 | 예상과 일치 | PASS |
| UNIT | 9 | error | 백업의 알 수 없는 필드 | 기존 필드 복원 | 복원됨 | PASS |
| UNIT | 10 | side effects | 1회 충전 진행 상태 백업 | 진행 상태 제외 | 제외됨 | PASS |
| UNIT | 11 | ordering | 매크로·설정 JSON 왕복 | 원본 동일 | 동일 | PASS |
| UNIT | 12 | side effects | 차량 식별자 백업 | 식별자 제외 | 제외됨 | PASS |
| UNIT | 13 | happy | 전방 가까운 구간 후보와 먼 후보·후방 후보 | 가까운 구간/30 선택 | 구간/30 | PASS |
| UNIT | 14 | happy | 약 334m 전방 카메라 | 50, 330~340m | 범위 내 | PASS |
| UNIT | 15 | empty/error | 빈 목록·NaN 좌표·0 제한·국외 | 사용 가능 목록 없음 | isEmpty=true | PASS |
| UNIT | 16 | error | 미준비·stalled·무한대 속도 | 과속 false | false | PASS |
| UNIT | 17 | boundary | 반대 방향·평행 도로·31m 오차·정지·범위 밖·NaN 방향 | 후보 없음 | null | PASS |
| UNIT | 18 | ordering/boundary | 3개 위도×24방향×9/11/599/601m, 격자 경계 | 11/599m만 선택 | 288조합 일치 | PASS |
| UNIT | 19 | ordering | 동일 좌표 30/50, 배열 역순, 같은 값 중복 | 충돌 표시·임의 제한 배제, 정상 중복은 유지 | 예상과 일치 | PASS |
| UNIT | 20 | boundary | 5/4.999km/h, 정확도 30/-1/NaN, 방향 0/360 | 경계·정규화 일치 | 예상과 일치 | PASS |
| UNIT | 21 | side effects | 안내 종료 뒤 GPS 콜백 | 기본 상태 유지 | 유지됨 | PASS |
| UNIT | 22 | boundary | 정상 위치 이후 가상 5초 | stalled | true | PASS |
| UNIT | 23 | error | 1ms 미래 위치 | 거부 | stalled=true | PASS |
| UNIT | 24 | error | NaN 속도 | 안내 불가 | stalled=true | PASS |
| UNIT | 25 | missing | 정차 중 방향 없음 | 오류 아님·후보 없음 | false/null | PASS |
| UNIT | 26 | error | 정상 위치 뒤 정확도 31m | 과거 후보 삭제 | stalled/null | PASS |
| UNIT | 27 | boundary | 수신 시 이미 5.001초 된 위치 | 거부 | stalled=true | PASS |
| UNIT | 28 | missing | 주행 중 방향 없음 | 안내 불가 | stalled=true | PASS |
| UNIT | 29 | boundary | 4.9초 지연 수신 후 1초 경과 | 측정 후 5.9초 위치 만료 | stalled/null | PASS |
| UNIT | 30 | missing | 속도 필드 없음 | 정차가 아닌 안내 불가 | stalled=true | PASS |
| UNIT | 31 | side effects | 6초 단절 후 신선한 위치 | 토글 조작 없이 복구 | 후보 복구 | PASS |
| UNIT | 32 | happy | 정상 위치·속도·방향·정확도 | 제한 50 후보 | 50/stalled=false | PASS |
| UNIT | 33 | happy | Android 12 최초 권한 목록 | BLE+FINE+COARSE | 포함됨 | PASS |
| UNIT | 34 | happy | Android 11 최초 권한 목록 | 위치만 포함 | 일치 | PASS |
| UNIT | 35 | side effects/boundary | 기본 5, 저장 7, -1/31 보정, 백업 9/99 | 기본·저장·0/30·복원 | 일치 | PASS |
| UNIT | 36 | missing | 구형 백업/새 설정 JSON 왕복 | 기본 5/새 설정 유지 | 일치 | PASS |
| UNIT | 37 | boundary/side effects | 부팅 1초 첫 요청·9.999/10초·소리 끄기·종료 | 첫 요청·10초 간격·해제 | 1000/11000ms, 해제됨 | PASS |
| UNIT | 38 | error/side effects | 실제 안내기+Location, 누락/비정상 12종·지연·단절·복구·재시작 | 상태·HUD 공통 속도 만료·복구 | 모든 assertion 통과 | PASS |
| UNIT | 39 | happy/error | 수집기 유형 1/01/3/03/숫자 및 제외 유형 | 속도 단속만 수용 | 일치 | PASS |
| UNIT | 40 | error/boundary | 잘못된 행 14종, 속도 10/130/50.0 | 오류행 제외·정상 경계 수용 | 예외 없이 일치 | PASS |
| UNIT | 41 | boundary | 구간 1/2/01/02 및 기타 값 | 앞의 4개만 true | 일치 | PASS |
| UNIT | 42 | happy/side effects | 모의 정상 전체 다운로드 | 임시 파일 교체·1건 저장 | 저장, tmp 없음 | PASS |
| UNIT | 43 | error | 전체 건수 2인데 1건 수신 | 기존 파일 보존 | original 유지 | PASS |
| UNIT | 44 | error | 빈 페이지/객체/null | 오류·기존 파일 보존 | original 유지 | PASS |
| UNIT | 45 | error | 첫 10000건 이후 모의 통신 실패 | 부분 번들 배포 금지 | original 유지 | PASS |
| UNIT | 46 | empty | 건수는 맞으나 유효 카메라 0건 | 기존 파일 보존 | original 유지 | PASS |

33~34는 최초 권한 목록의 기존 단위 테스트다.
설정 화면의 재요청 수정 자체는 소스·빌드로 확인했으며 OS 권한 대화상자 실행을 테스트했다고 주장하지 않는다.
37은 소리 요청 타이밍만 검사하며 JVM에서 구현되지 않은 ToneGenerator 출력·release는 검증하지 않는다.
21~32의 임시 재현 파일은 제거했고 핵심 회귀는 기존 `SafetySettingsTest`, `SafetyStateTest`에 유지했다.
Python 임시 검사도 실행 후 제거했으며 원격 호출은 mock으로 차단했다.

### 보조 검사

| 분류 | 결과 |
|---|---|
| STATIC | `git diff --check` 통과, 관련 diff에 실제 VIN·명백한 토큰 패턴 없음 |
| STATIC | 로컬 번들 12,012건, 동일 좌표의 상충 제한속도 12그룹, 같은 좌표/속도/구간 중복 772행 |
| STATIC | 기준일 2022년 88건·2024년 44건·2025년 296건·2026년 11,584건, 범위 2022-12-15~2026-08-11 |
| STATIC | 수집 43,724건은 저장된 메타데이터이며 이번에 원격 원본 전체를 재확인한 수치가 아님 |
| BUILD | `./gradlew --offline test :app:assembleRelease` 성공, 896개 테스트 결과 모두 정상 |
| BUILD | arm64 APK 2,089,530 bytes, 번들 바이트가 소스와 동일, 버전 0.9.77/190 |
| BUILD | APK SHA-256 `13c73467547133ee1b7fdc74ec74e5db26ee640e370f9727cba2e533e8fee29e` |

## 실패 상세

최종 실패는 없다.
수정 전 시계만 주입한 판정 코드에서 27건 중 아래 5건이 실패했고 수정 후 모두 통과했다.

- `delayedFixExpiresFromMeasurement`: 수신 시각으로 수명을 다시 시작해 측정 후 5.9초인 카메라가 남았다.
- `exactFiveSecondExpiry`: `> 5000` 비교로 정확한 5초 경계에서 만료되지 않았다.
- `missingSpeedIsUnavailable`: 속도 누락을 0km/h의 정상 상태로 처리했다.
- `invalidSpeedIsUnavailable`: NaN 속도인데 정상 안내 상태로 표시했다.
- `missingBearingIsUnavailable`: 주행 방향 누락인데 후보 없음과 구분되지 않았다.

추가로 원본 수집기 `convert`는 무한대 속도에서 OverflowError, 50.9에서 잘못된 50을 반환하는 것을 재현했다.
동일 좌표 제한속도 충돌·HUD 갱신 단절·BLE/GPS 혼용·FINE 단독 재요청은 데이터/호출 경로를 확인해 수정했다.
초기 Paparazzi 기본 시계는 실제 단조시계와 달라 해당 시간 결과를 폐기하고 명시적 시계 주입 결과만 채택했다.

유지되는 회귀 검증 명령:

```bash
./gradlew --offline :app:testDebugUnitTest --tests '*CameraIndexTest' --tests '*SafetyStateTest' --tests '*SafetySettingsTest' --tests '*BackupFileTest' --tests '*RuntimePermissionsTest'
```

수집기 핵심 오류행 방어 재검증:

```bash
python3 -B - <<'PY'
import runpy
convert = runpy.run_path('tools/update_safety_cameras.py')['convert']
row = dict(LATITUDE=37.0, LONGITUDE=127.0, REGLT_SE='1', MNLSS_REGLT_CAMERA_MANAGE_NO='dummy')
assert convert(dict(row, LMTT_VE=float('inf'))) is None
assert convert(dict(row, LMTT_VE=50.9)) is None
assert convert(dict(row, LMTT_VE=50))['speedLimitKph'] == 50
print('PASS')
PY
```

## 미커버 위험

- 실주행 GPS 수신·권한 허용/거부/설정 복귀·OS 절전/서비스 재시작·오버레이 WindowManager·실제 스피커/미디어 음량은 실기기 없이 확정할 수 없다.
- HUD 콜백과 상태 흐름 연결은 정적 검토·컴파일·공통 신선도 함수 테스트까지이며 서비스 전체 계측 테스트는 하지 않았다.
- 1초 주기 감시는 5초 유효기간이 끝난 뒤 다음 tick에 상태를 지우므로 표시 제거가 약 1초 늦을 수 있다.
- 터널 출구·도시 협곡·고가/평행 도로·커브·유턴의 실제 오탐률은 합성 좌표 테스트만으로 보장하지 않는다.
- 정확한 단속 방향과 도로 매칭이 없으며 이동식 카메라·전체 도로 제한속도·구간 평균속도는 제공하지 않는다.
- 충돌 좌표는 확인 필요를 표시하고 과속 소리를 내지 않으므로 실제 제한속도는 표지와 원자료 확인이 필요하다.
- 기관별 기준일이 오래된 레코드, 신설/철거 카메라, 원본 누락은 번들 분석만으로 정정할 수 없다.
- 현행 전역 10초 경보 간격은 유지했다. 짧은 간격의 연속 카메라·GPS 흔들림을 다루는 후보별 이력/히스테리시스는 별도 설계가 필요하다.
- 데이터셋별 재배포 이용조건은 기존 문서에서도 미확정이다. 이번에 외부 약관 조회·법적 판단은 하지 않았다.
- 성능 벤치마크·외부 DB/API·실기기·이미지 검사·외부 LLM 교차검증은 하지 않았다.

## 환경

- 날짜: 2026-09-23 KST.
- Java: OpenJDK 17.0.20, Python: 3.12.3, Android minSdk 26 / targetSdk 35.
- 집중 실행: 위 Gradle 명령에 임시 `*SafetyRuntimeAuditTest`를 포함해 38건 통과.
- Python: mock 기반 unittest 8건 통과, 로그 `/tmp/tesla-safety-data-audit.log`.
- 전체 스위트 소유자: `./gradlew --offline test :app:assembleRelease` 한 번 실행, 54초.
- 전체 로그: `/tmp/tesla-safety-release-gate.log`, 집중 로그: `/tmp/tesla-safety-focused-final.log`.
- 수정 전 재현: `/tmp/tesla-safety-baseline.json`, 수정 후 집중 결과: `/tmp/tesla-safety-focused-final.json`.
- `allowSnapshots`를 사용하지 않았고 이미지 렌더링 테스트는 기본 제외했다.
- 임시 테스트 파일은 제거했으며 이 보고서는 커밋하지 않는다.
- 기존 미추적 `test/UNITTEST_20260827_reconnect_share_release.md`는 보존했다.
