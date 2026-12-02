# 오프라인 단속 후보 안내 0.9.63 검증·통합 기록

이 문서는 당시 릴리즈 이력이다. 현재 배포 절차와 검증 근거로 사용하지 않는다.

## 구현·검증 결과

- 기존 `ConditionEvaluator.distanceMeters`(거리), `NumberStepper`(설정 입력), `SafetyState.isOverSpeed`(공통 경보 판정), `SettingsStore`와 `AppSettings.toBackup`(저장·복원)를 재사용했다.
- `./gradlew test verifyPaparazziDebug :app:assembleRelease` 통과. 0.9.63 검증에서 app 442건·BLE 30건이 debug/release 각각 실패 없이 완료됐다.
- 휴대폰 낮/밤, `WideFontScaleTest`, `WideScreenshotTest` 주행 설정을 시각 확인했다. 전체 설정은 스크롤하고 단독 경보 패널에서 +5 예시·토글·음량이 잘리지 않는다.
- 무관한 화면의 스냅샷 렌더링 잡음은 원복하고 `:app:verifyPaparazziDebug --tests '*WideScreenshotTest.W5*'` 재검증 통과.
- `git diff --check` 통과. APK 내부 공공데이터 번들 포함 및 Kakao/KNSDK 명칭 파일 없음 확인.
- 로컬 검증 APK: `app/build/outputs/apk/release/app-arm64-v8a-release.apk` (2,040,346 bytes).
- 전달용 복사본: `/tmp/tesla-release-0.9.63/SmartTesla-0.9.63-arm64.apk`.
- SHA-256: `d9f86d460846a23565576161f88e95137d6978f40872f027927ed844a113d247`.
- 당시 원격 최신 릴리즈는 별도 작업의 0.9.62였다. 이번 로컬 버전은 0.9.63/176으로 올려 빌드·검증했다.
- 당시 요청: **단독 배포하지 않고 진행 중인 Fleet 작업의 다음 릴리즈에 함께 포함하도록 준비만 한다.** 당시에는 커밋·푸시·태그·GitHub Release를 수행하지 않았다.
- 실기기 GPS 주행·경고음 검증은 미실시. 단위 테스트와 스냅샷 통과를 실차 검증으로 간주하지 않는다.

## 다음 통합 릴리즈 인계 (당시 기록)

- 포함할 기능: KNSDK 의존성·키·저장소 제거, 공공데이터 오프라인 안내, 초과속도 설정과 저장·백업/복원, 설정 UI, 관련 테스트·스냅샷.
- 새 파일 누락 주의: `app/src/main/assets/safety_cameras.json`, `tools/update_safety_cameras.py`, `domain/safety/CameraIndex.kt`, `CameraIndexTest.kt`, `SafetySettingsTest.kt`, `SafetySettingsScreenshotTest.kt`, 해당 신규 스냅샷 4장과 이 문서.
- `MainActivity.kt`, `SettingsScreen.kt`, `SettingsViewModel.kt` 등 공용 파일에 당시 진행 중인 Fleet 변경이 함께 있었다. 해당 변경은 제거하거나 이전 파일 전체로 덮어쓰지 않는다.
- 위 검증은 당시 소스 기준이다. **이후 추가된 Fleet 변경을 포함한 당시 작업트리의 검증 결과가 아니다.** 통합 완료 후 `./gradlew test verifyPaparazziDebug :app:assembleRelease`를 다시 실행하고 최종 APK를 새로 만들기로 했다.
- `/tmp`의 기존 APK는 Fleet 추가 작업을 포함하지 않는 검증 산출물이었다. 통합 릴리즈에 그대로 첨부하지 않는다.
- 0.9.63/176은 이미 로컬에 준비한 버전이었다. 당시 다음 배포 시 원격 태그·릴리즈를 다시 확인하고 미사용이면 그대로 사용하며, 사용됐으면 다음 버전으로 올리기로 했다.
- 관련 파일만 명시적으로 스테이징한다. `test/UNITTEST_20260827_reconnect_share_release.md` 등 다른 미추적 파일은 이 작업의 결과가 아니므로 자동으로 포함하지 않는다.
- 재배포 금지 자체를 확인한 것은 아니다. 이용조건 확인은 아직 미완료라는 사실과 출처·오인/누락 가능성·실차 미검증 상태를 다음 담당자에게 전달한다.

## Fleet 통합 검증 후 상태

- 사용자가 두 작업을 함께 릴리스하도록 승인하여 버전 충돌/단독 배포 보류는 해소되었다.
- 0.9.63/176 당시 통합 소스로 `./gradlew test verifyPaparazziDebug :app:assembleRelease` 통과: app debug/release 각 460개, BLE debug/release 각 30개, 실패/오류/건너뜀 0.
- 통합 APK는 2,056,730 bytes이며 카메라 번들 12,012건이 소스와 동일하게 포함된다. KNSDK 명칭 파일은 없다.
- 통합 APK SHA-256: `2359472cab2fd1ea630d83df74a27091bda15a4d18abbf3f38a612d0127916d9`.
- 이전 안전운전 단독 APK 대신 이 통합 빌드를 기준으로 한다. `app/build/reports/combined-release/verification.txt`에 검증 요약을 저장했다.
- 사용자가 공식 이용조건 조회와 함께, 기존 이용조건 미확인 사실을 안내받은 상태에서 통합 배포를 명시적으로 승인했다.
- 조회 결과 데이터셋의 `license`는 포털 일반 정책으로 연결되며, 해당 정책은 제3자 권리 및 공공누리 유형별 조건을 설명한다. 이를 개별 데이터셋의 무제한 재배포 허가로 해석하지 않는다.
- 출처/제공기관/수집 시각을 번들과 이 문서에 유지하고 승인된 통합 배포를 진행한다. 데이터 재수집·변경은 하지 않았다.
