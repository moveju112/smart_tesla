# RELEASE_BUILD — 실기기 배포 빌드

사용자 실기기(태블릿/폰) 테스트용 APK를 뽑는 절차.
사용자가 코드 변경을 승인하면 검증 통과 후 별도 확인 없이 이 절차 전체를 자동으로 완료한다.
사용자가 릴리즈 제외를 명시했거나 검증 실패·실 VIN/비밀값·무관한 변경 혼입이 있으면 중단한다.
테스트나 빌드를 실행할 환경이 없다는 이유로 GitHub Actions 워크플로를 생성하지 않는다. 실행하지 못한 검증 항목은 사용자에게 명시하고 릴리스를 중단한다.

1. **버전 올리기** — `app/build.gradle.kts`의 versionCode +1, versionName을 다음 미사용 패치 버전으로 갱신 (예: 26/"0.4.3" → 27/"0.4.4")
   - versionCode를 안 올리면 기기에서 덮어쓰기 설치가 거부될 수 있다
2. **비이미지 테스트 + 빌드** — 한 번에:
   ```bash
   ./gradlew test :app:assembleRelease
   ```
   - `test` excludes rendering tests by default via `app/build.gradle.kts`; ordinary tests can otherwise render Paparazzi reports even without record/verify tasks ([PITFALLS.md](../PITFALLS.md)).
   - UI 문제 재현·진단·검증에 필요하면 수정 전에도 `-PallowSnapshots=true`로 대표 화면의 Paparazzi 테스트를 실행한다. 이미지 수·크기를 제한하고 관련 변경이나 미해결 문제에 대해서만 재검토한다. 비시각적 수정·빌드·릴리스만으로 촬영하지 않는다.
   - 기본 검증은 비이미지 테스트·빌드다. 선택적 시각 검증 생략 자체는 릴리스 중단 사유가 아니며, 실제로 확인하지 않은 화면을 검증 완료로 보고하지 않는다. 실행한 검증이 실패하면 수정·재검증 후 릴리스한다. 허용된 검토용 도구 이미지는 내부 확인에만 쓰고, 명시적 표시·전달 요청이 없으면 사용자에게 텍스트로만 보고한다. 세부 조건은 [CLI snapshot policy](../../../AI_RULES.md)를 따른다.
3. **산출물 확인** — `app/build/outputs/apk/release/app-arm64-v8a-release.apk`
   - universal APK는 없다 (ABI split, `app/build.gradle.kts:24`). 실기기는 arm64
   - 배포는 **release 빌드**다 (R8 축소, 39.9MB → 17.6MB). 자가 업데이트가 끊기지 않게
     debug 키로 서명한다 (`signingConfig = signingConfigs.getByName("debug")`) — 키를 바꾸면
     서명 불일치로 사용자가 앱을 지우고 다시 깔아야 한다
   - R8이 지우면 안 되는 것: protobuf 생성 클래스(`tesla-ble/consumer-rules.pro`).
     규칙을 지우면 VCSEC 응답이 통째로 빈다
4. **전달** — 빌드 산출물 디렉터리 안에만 전달용 APK를 복사한다:
   ```bash
   cp app/build/outputs/apk/release/app-arm64-v8a-release.apk app/build/outputs/apk/release/SmartTesla-<versionName>-arm64.apk
   ```
   - 사용자에게 전달할 경로: `app/build/outputs/apk/release/SmartTesla-<versionName>-arm64.apk`
   - 홈 디렉터리(`~`, `/home/ubuntu`)와 저장소 루트에는 APK를 생성·복사하지 않는다.
5. **커밋 + 푸시 + 릴리즈** — 검증을 통과한 코드 변경은 자동으로 GitHub Release까지 완료한다 (사용자 상시 허가, 2026-09-03)
   ```bash
   git add <이번 작업 관련 파일만> && git commit -m "<versionName> — <한 줄 변경 요약>"
   git push <현재 추적 브랜치>
   git tag -a v<versionName> -m "Smart Tesla <versionName>" && git push origin v<versionName>
   ```
   - 시작 전에 같은 태그·GitHub Release가 없는지, 로컬 HEAD와 원격 추적 브랜치가 같은지 확인한다
   - 원격: https://github.com/moveju112/smart_tesla.git · 실 VIN/비밀값과 무관한 파일이 diff에 없는지 커밋 전 확인
   - `git add -A` 금지 — 사용자 파일과 untracked 파일을 릴리즈에 섞지 않는다
   - APK는 저장소가 아니라 **릴리스에 첨부**한다:
     `gh release create v<versionName> app/build/outputs/apk/release/SmartTesla-<versionName>-arm64.apk --title "<versionName>" --notes "<요약>"`
   - 완료 후 로컬/원격 HEAD, 태그 커밋, 업로드 APK SHA-256이 모두 같은지 확인한다
6. **실차 검증 대기** — BLE 기능 변경이면 사용자 실차 테스트 결과(DiagLog 덤프)를 받기 전까지 "미확인"으로 취급 ([BLE_RULES.md](../BLE_RULES.md) 실차 사실 표 갱신)

## 실기기 로그 받기 — `adb`를 쓰지 않는다

실기기는 개발 PC에 물려 있지 않은 **차내 태블릿**이다. `adb logcat -s SmartTesla`는
개발 중 에뮬레이터에서만 쓸 수 있고, 사용자에게 안내하면 안 된다.

사용자에게 부탁할 절차는 이것 하나다:

> **설정 → 기기 → 진단 로그 → 공유**

- 공유는 카카오톡 메시지에서 바로 읽을 수 있도록 **텍스트 본문**으로 나간다.
  Intent 크기 제한을 피하려고 설정 덤프와 최근 로그를 합쳐 최대 32,000자만 담는다.
- 전체 로그는 앱 내부 filesDir의 diag 디렉터리에 계속 보관되고, 화면의 복사 버튼으로 가져올 수 있다.
- 로그는 **앱이 재시작해도 남는다.** 화면과 파일 모두 최근 100줄·12시간까지만 보관한다(0.9.57에서 파일 상한도 100줄로 복원).
  `──────── 앱 시작 ────────` 줄이 실행 경계를 표시한다.
- 0.9.119부터 사용자 승인된 오탐 개발 진단에 카메라 ID·카메라/주행/적용 매칭 좌표를 기록하며 공유 본문에도 포함한다. VIN·MAC·토큰을 이 진단에 추가하지 않는다.
