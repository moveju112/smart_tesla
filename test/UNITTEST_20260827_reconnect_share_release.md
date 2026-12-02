# 단위 테스트 결과 — 재연결·로그 공유·충전 상한

## 1. 요약

- Debug 291건 통과, 실패 0건, 건너뜀 0건.
- Release 291건 통과, 실패 0건, 건너뜀 0건.
- 변경부 집중 테스트 45건 통과 후 전체 테스트와 Paparazzi 스냅샷 검증까지 통과했다.

## 2. 대상

- `app/src/main/java/com/wemade/teslamacro/data/poll/StatePoller.kt:293` — 장시간 단절 뒤 탑승 기록 만료와 판정 순서.
- `app/src/main/java/com/wemade/teslamacro/ui/component/DiagLogPanel.kt:164` — 파일 공유, Binder 본문 크기 제한, URI 권한 전달.
- `app/src/main/java/com/wemade/teslamacro/data/charge/StealthChargeController.kt:88` — 차량 보고 충전 상한과 폴백.
- `app/src/main/java/com/wemade/teslamacro/data/gateway/SnapshotDecoder.kt:72` — `charge_current_request_max` 파싱.
- 기존 작업트리의 BLE 부분 성공 보존, 중복 서비스 탐색 차단, 묶음 조회 폴백 유지 변경도 전체 테스트 범위에 포함했다.

## 3. 케이스 표

| # | 관점 | 입력 | 기대 | 실제 | 판정 |
|---:|---|---|---|---|---|
| 1 | 정상 | 탑승 true, 확인 후 299999ms | 기존 탑승으로 신뢰 | true | PASS |
| 2 | 경계 | 탑승 true, 확인 후 300000ms | 오래된 기록 폐기 | null | PASS |
| 3 | null | 확인 시각 없음 | 기록 사용 안 함 | null | PASS |
| 4 | 재연결 | 직전 null, 마지막 확인 false, 현재 true | 탑승 트리거 발동 | 1건 발동 | PASS |
| 5 | 재연결 | 직전 null, 마지막 확인 true, 현재 true | 중복 발동 방지 | 0건 발동 | PASS |
| 6 | 크기 경계 | 공유 본문 50000자 | 최근 32000자만 유지 | 32000자 | PASS |
| 7 | 정상 | 차량 충전 상한 16A | 16A 사용 | 16A | PASS |
| 8 | 누락 | 차량 충전 상한 없음 | 32A 폴백 | 32A | PASS |
| 9 | 오류 경계 | 차량 충전 상한 2A | 명령 최솟값 5A | 5A | PASS |
| 10 | 파싱 | `charge_current_request_max=16` | 스냅샷 16A | 16A | PASS |

## 4. 실패 상세

실패 없음.

## 5. 미커버 위험

- Android 공유 시트가 실제 태블릿에서 열리고 선택한 메신저가 첨부 파일을 읽는지는 로컬 JVM 테스트로 검증할 수 없다.
- 장시간 차량 수면 뒤 실제 VCSEC 재연결과 탑승 트리거는 실차 확인이 필요하다.
- BLE 중복 MTU 콜백은 Android BluetoothGatt 실기기 이벤트라 단위 테스트 대신 컴파일·전체 테스트로 회귀를 확인했다.

## 6. 환경

- 일자: 2026-08-27.
- OpenJDK: 17.0.19.
- Gradle: 8.11.1.
- Kotlin: 2.0.20.
- 집중 명령: `./gradlew :app:testDebugUnitTest --offline --console=plain --tests '*PresenceTrustTest*' --tests '*MacroEngineTest*' --tests '*ChargingLimitTest*' --tests '*SnapshotDecoderTest*' --tests '*DiagLogShareTest*'`.
- 전체 명령: `./gradlew test verifyPaparazziDebug :app:assembleDebug --offline --console=plain`.
