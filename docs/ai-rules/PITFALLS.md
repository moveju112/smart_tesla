# Pitfalls · 기존 수동 문서 안내

BLE·빌드/테스트·런타임·스텔스 충전·문서 드리프트·백그라운드 화면 실행의 증상 → 원인 → 처방은 기존 수동 작성 [문제 해결 문서](../PITFALLS.md)가 정본이다.
이 진입점은 실차 관찰과 사용자 수정을 복제하거나 덮어쓰지 않는다.

- 연결 실패 시 [BLE 문제 해결](../PITFALLS.md#ble)과 [BLE 규칙](BLE_RULES.md)을 먼저 확인하라. `evidence: docs/PITFALLS.md:3`.
- 기본 테스트는 비이미지로 유지한다. 스냅샷은 명시적 요청 또는 레이아웃 변경 후 필요한 최종 1회 검토에만 최소 범위로 사용한다. 관측된 실패 수정·후속 관련 변경 시에만 재검토하며, 사용자 전달에는 명시적 요청이 필요하다. `evidence: docs/PITFALLS.md:45`; `evidence: app/build.gradle.kts:67`.
- 배경 화면 실행 오류는 권한뿐 아니라 실제로 보이는 창이 있었는지 진단한다. `evidence: docs/PITFALLS.md:100`.
